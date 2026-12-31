package dev.minis.zipstreamx

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

enum class JobStatus { QUEUED, RUNNING, DONE, FAILED, CANCELLED }

data class QueueJob(
    val id: Long,
    val url: String,
    val archiveName: String,
    val selection: Set<String>? = null,
    /** Extra request headers (e.g. browser cookie/UA for in-app-browser downloads). Not persisted to history. */
    val headers: Map<String, String> = emptyMap(),
    val status: JobStatus = JobStatus.QUEUED,
    val message: String = "Queued",
    val filesTotal: Int = 0,
    val filesDone: Int = 0,
    val filesFailed: Int = 0,
    val currentFile: String = "",
    val currentWritten: Long = 0,
    val currentSize: Long = 0,
    /** True during the pre-extraction scan (probe download / header scan). */
    val reading: Boolean = false,
    val readDone: Long = 0,
    val readTotal: Long = 0,
    /** Smoothed output speed while running (bytes/sec). */
    val speedBps: Long = 0,
    /** Cumulative bytes written across all entries of this job. */
    val totalWritten: Long = 0,
    /** Sum of entry sizes when known upfront (0 = unknown yet). */
    val totalSize: Long = 0,
    val error: String? = null,
    /** Per-file failures (most recent last, capped) — shown in the job card report. */
    val errors: List<EntryError> = emptyList(),
    /** All links of a multi-part set in playback order; empty = plain single [url]. */
    val urls: List<String> = emptyList(),
) {
    /** The links to actually fetch: the part set, or just [url]. */
    fun links(): List<String> = urls.ifEmpty { listOf(url) }
}

/** Shared queue state; the service drives it, the UI observes it. */
object DownloadQueue {
    private val _jobs = MutableStateFlow<List<QueueJob>>(emptyList())
    val jobs: StateFlow<List<QueueJob>> = _jobs
    private val cancelFlags = ConcurrentHashMap<Long, AtomicBoolean>()

    /** Per-job speed state: job-cumulative bytes, last written within the current entry, window tracker. */
    private class SpeedState(var cumulative: Long = 0, var lastEntryWritten: Long = 0) {
        val tracker = SpeedTracker()
    }
    private val speedStates = ConcurrentHashMap<Long, SpeedState>()
    private fun nowMs(): Long = System.nanoTime() / 1_000_000
    private fun stateFor(id: Long): SpeedState =
        speedStates.getOrPut(id) { SpeedState().also { it.tracker.add(0, nowMs()) } }
    private val lock = Any()
    private var nextId = 1L

    fun archiveName(url: String): String {
        val path = url.substringBefore('?').substringBefore('#').trimEnd('/')
        val last = path.substringAfterLast('/').ifBlank { "archive" }
        val withoutExt = last.substringBeforeLast('.', last)
        return withoutExt.ifBlank { "archive" }
    }

    /** Display/folder name for a job's link set (base name when multi-part). */
    fun archiveNameFor(urls: List<String>): String {
        if (urls.size <= 1) return archiveName(urls.firstOrNull().orEmpty())
        return MultiPart.baseNamePreservingCase(MultiPart.fileNameOf(urls.first()))
            .ifBlank { "archive" }
    }

    private fun update(id: Long, transform: (QueueJob) -> QueueJob) {
        _jobs.value = _jobs.value.map { if (it.id == id) transform(it) else it }
    }

    fun add(url: String, selection: Set<String>? = null, headers: Map<String, String> = emptyMap()): Long =
        add(listOf(url), selection, headers)

    fun add(urls: List<String>, selection: Set<String>? = null, headers: Map<String, String> = emptyMap()): Long = synchronized(lock) {
        val id = nextId++
        cancelFlags[id] = AtomicBoolean(false)
        val first = urls.first()
        _jobs.value = _jobs.value + QueueJob(
            id, first, archiveNameFor(urls), selection, headers, urls = urls,
        )
        id
    }

    fun takeNext(): QueueJob? = synchronized(lock) {
        val job = _jobs.value.firstOrNull { it.status == JobStatus.QUEUED } ?: return null
        update(job.id) { it.copy(status = JobStatus.RUNNING, message = "Starting…") }
        job.copy(status = JobStatus.RUNNING)
    }

    fun hasQueued(): Boolean = _jobs.value.any { it.status == JobStatus.QUEUED }

    fun cancel(id: Long) {
        cancelFlags[id]?.set(true)
        update(id) {
            if (it.status == JobStatus.QUEUED || it.status == JobStatus.RUNNING)
                it.copy(status = JobStatus.CANCELLED, message = "Cancelled")
            else it
        }
        persistHistory()
    }

    fun retry(id: Long) {
        cancelFlags[id]?.set(false)
        speedStates.remove(id)
        update(id) {
            if (it.status == JobStatus.FAILED || it.status == JobStatus.CANCELLED)
                it.copy(
                    status = JobStatus.QUEUED, message = "Queued", error = null, errors = emptyList(),
                    reading = false, readDone = 0, readTotal = 0,
                    speedBps = 0, totalWritten = 0, totalSize = 0,
                    currentWritten = 0, currentSize = 0, currentFile = "",
                )
            else it
        }
        persistHistory()
    }

    /** Deletes a finished (or failed) job from the list and history. */
    fun remove(id: Long) {
        synchronized(lock) {
            _jobs.value = _jobs.value.filterNot { it.id == id }
            cancelFlags.remove(id)
            speedStates.remove(id)
        }
        persistHistory()
    }

    fun isCancelled(id: Long): Boolean = cancelFlags[id]?.get() ?: true

    fun message(id: Long, text: String) = update(id) { it.copy(message = text) }

    /** Pre-extraction scan progress (probe / header scan) for the reading card. */
    fun readingProgress(id: Long, done: Long, total: Long) = update(id) {
        it.copy(reading = true, readDone = done, readTotal = total, message = "Reading archive…")
    }

    fun entryStarted(id: Long) {
        // New entry: reset only the per-entry counter; cumulative speed window continues across files.
        // First entry also ends the reading phase.
        synchronized(stateFor(id)) { stateFor(id).lastEntryWritten = 0 }
        update(id) { it.copy(filesTotal = it.filesTotal + 1, reading = false, readDone = 0, readTotal = 0) }
    }

    /** Exact total (sum of entry sizes) when the engine can compute it upfront. */
    fun totals(id: Long, totalBytes: Long) {
        if (totalBytes > 0) update(id) { it.copy(totalSize = totalBytes) }
    }

    fun progress(id: Long, file: String, written: Long, size: Long) {
        // Job-cumulative windowed speed (see SpeedTracker); totalWritten accumulates entry deltas.
        val state = stateFor(id)
        var speed = 0L
        var cumulative = 0L
        synchronized(state) {
            if (written < state.lastEntryWritten) state.lastEntryWritten = written // restart resync
            val delta = written - state.lastEntryWritten
            if (delta > 0) {
                state.cumulative += delta
                state.lastEntryWritten = written
            }
            cumulative = state.cumulative
            speed = state.tracker.add(cumulative, nowMs())
        }
        update(id) {
            it.copy(
                currentFile = file, currentWritten = written, currentSize = size,
                speedBps = speed,
                totalWritten = cumulative,
            )
        }
    }

    /** Current windowed speed for a job (decays while stalled); 0 when unknown/finished. */
    fun speedAt(id: Long): Long {
        val state = speedStates[id] ?: return 0
        return synchronized(state) { state.tracker.speedAt(state.cumulative, nowMs()) }
    }

    /** Jobs with speeds refreshed to *now* — for periodic UI/notification ticks with no new progress. */
    fun snapshot(): List<QueueJob> {
        val now = nowMs()
        return _jobs.value.map { job ->
            if (job.status != JobStatus.RUNNING) job
            else {
                val state = speedStates[job.id]
                val speed = if (state == null) 0L else synchronized(state) { state.tracker.speedAt(state.cumulative, now) }
                if (speed == job.speedBps) job else job.copy(speedBps = speed)
            }
        }
    }

    fun refreshed(id: Long): QueueJob? = get(id)?.copy(speedBps = speedAt(id))

    fun entryFinished(id: Long, ok: Boolean) = update(id) {
        if (ok) it.copy(filesDone = it.filesDone + 1)
        else it.copy(filesFailed = it.filesFailed + 1)
    }

    /** Server/landing-page failures often mean the URL isn't a direct file link — say so. */
    private fun withBrowserHint(kind: ErrorKind, reason: String): String =
        if (kind in setOf(ErrorKind.NOT_DIRECT, ErrorKind.FORBIDDEN, ErrorKind.HTTP, ErrorKind.UNSUPPORTED) &&
            "direct" !in reason.lowercase()
        ) "$reason. This link may not be a direct download — try opening it in the built-in browser."
        else reason

    fun entryFailed(id: Long, name: String, reason: String, kind: ErrorKind = ErrorKind.UNKNOWN) = update(id) {
        val detail = withBrowserHint(kind, reason)
        it.copy(
            filesFailed = it.filesFailed + 1,
            error = detail,
            errors = (it.errors + EntryError(name, kind, detail)).takeLast(20),
            message = "Failed $name: $detail",
        )
    }

    /** Job-level failure (bad archive, unreadable header…): recorded against the archive name. */
    fun jobError(id: Long, reason: String) = update(id) {
        val kind = Errors.kindFromMessage(reason) ?: ErrorKind.UNKNOWN
        val detail = withBrowserHint(kind, reason)
        it.copy(
            filesFailed = it.filesFailed + 1,
            error = detail,
            errors = (it.errors + EntryError(it.archiveName, kind, detail)).takeLast(20),
            message = detail,
        )
    }

    fun get(id: Long): QueueJob? = _jobs.value.firstOrNull { it.id == id }

    fun finish(id: Long, status: JobStatus, message: String, error: String? = null) {
        speedStates.remove(id)
        update(id) { it.copy(status = status, message = message, error = error, speedBps = 0, reading = false) }
        persistHistory()
    }

    fun clearFinished() {
        _jobs.value = _jobs.value.filter { it.status == JobStatus.QUEUED || it.status == JobStatus.RUNNING }
        persistHistory()
    }

    private var historyLoaded = false

    /** Loads recently finished downloads from disk (call once from the UI). */
    fun restoreHistory() {
        if (historyLoaded) return
        historyLoaded = true
        val arr = try {
            org.json.JSONArray(Prefs.history)
        } catch (e: Exception) {
            org.json.JSONArray()
        }
        val restored = mutableListOf<QueueJob>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val status = try {
                JobStatus.valueOf(o.optString("status"))
            } catch (e: Exception) {
                JobStatus.DONE
            }
            restored += QueueJob(
                id = o.optLong("id"),
                url = o.optString("url"),
                archiveName = o.optString("archiveName"),
                urls = buildList {
                    val arrUrls = o.optJSONArray("urls")
                    if (arrUrls != null) for (j in 0 until arrUrls.length()) {
                        arrUrls.optString(j).takeIf { it.isNotBlank() }?.let { add(it) }
                    }
                },
                status = status,
                message = o.optString("message"),
                filesTotal = o.optInt("filesTotal"),
                filesDone = o.optInt("filesDone"),
                filesFailed = o.optInt("filesFailed"),
                error = o.optString("error").ifEmpty { null },
                errors = buildList {
                    val ea = o.optJSONArray("errors") ?: org.json.JSONArray()
                    for (j in 0 until ea.length()) {
                        val eo = ea.optJSONObject(j) ?: continue
                        val kind = try {
                            ErrorKind.valueOf(eo.optString("kind"))
                        } catch (e: Exception) {
                            ErrorKind.UNKNOWN
                        }
                        add(EntryError(eo.optString("file"), kind, eo.optString("detail")))
                    }
                },
            )
        }
        synchronized(lock) {
            _jobs.value = restored + _jobs.value
            nextId = maxOf(nextId, (restored.maxOfOrNull { it.id } ?: 0L) + 1)
        }
    }

    private fun persistHistory() {
        val finished = _jobs.value
            .filter { it.status == JobStatus.DONE || it.status == JobStatus.FAILED || it.status == JobStatus.CANCELLED }
            .sortedBy { it.id }
            .takeLast(50)
        val arr = org.json.JSONArray()
        finished.forEach { job ->
            arr.put(org.json.JSONObject().apply {
                put("id", job.id)
                put("url", job.url)
                put("urls", org.json.JSONArray(job.links()))
                put("archiveName", job.archiveName)
                put("status", job.status.name)
                put("message", job.message)
                put("filesTotal", job.filesTotal)
                put("filesDone", job.filesDone)
                put("filesFailed", job.filesFailed)
                put("error", job.error ?: "")
                put("errors", org.json.JSONArray().apply {
                    job.errors.takeLast(10).forEach { e ->
                        put(org.json.JSONObject().apply {
                            put("file", e.file); put("kind", e.kind.name); put("detail", e.detail)
                        })
                    }
                })
            })
        }
        Prefs.history = arr.toString()
    }
}
