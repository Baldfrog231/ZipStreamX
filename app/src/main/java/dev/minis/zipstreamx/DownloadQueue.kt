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
    val status: JobStatus = JobStatus.QUEUED,
    val message: String = "Queued",
    val filesTotal: Int = 0,
    val filesDone: Int = 0,
    val filesFailed: Int = 0,
    val currentFile: String = "",
    val currentWritten: Long = 0,
    val currentSize: Long = 0,
    val error: String? = null,
)

/** Shared queue state; the service drives it, the UI observes it. */
object DownloadQueue {
    private val _jobs = MutableStateFlow<List<QueueJob>>(emptyList())
    val jobs: StateFlow<List<QueueJob>> = _jobs
    private val cancelFlags = ConcurrentHashMap<Long, AtomicBoolean>()
    private val lock = Any()
    private var nextId = 1L

    fun archiveName(url: String): String {
        val path = url.substringBefore('?').substringBefore('#').trimEnd('/')
        val last = path.substringAfterLast('/').ifBlank { "archive" }
        val withoutExt = last.substringBeforeLast('.', last)
        return withoutExt.ifBlank { "archive" }
    }

    private fun update(id: Long, transform: (QueueJob) -> QueueJob) {
        _jobs.value = _jobs.value.map { if (it.id == id) transform(it) else it }
    }

    fun add(url: String, selection: Set<String>? = null): Long = synchronized(lock) {
        val id = nextId++
        cancelFlags[id] = AtomicBoolean(false)
        _jobs.value = _jobs.value + QueueJob(id, url, archiveName(url), selection)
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
        update(id) {
            if (it.status == JobStatus.FAILED || it.status == JobStatus.CANCELLED)
                it.copy(status = JobStatus.QUEUED, message = "Queued", error = null)
            else it
        }
        persistHistory()
    }

    /** Deletes a finished (or failed) job from the list and history. */
    fun remove(id: Long) {
        synchronized(lock) {
            _jobs.value = _jobs.value.filterNot { it.id == id }
            cancelFlags.remove(id)
        }
        persistHistory()
    }

    fun isCancelled(id: Long): Boolean = cancelFlags[id]?.get() ?: true

    fun message(id: Long, text: String) = update(id) { it.copy(message = text) }

    fun entryStarted(id: Long) = update(id) { it.copy(filesTotal = it.filesTotal + 1) }

    fun progress(id: Long, file: String, written: Long, size: Long) = update(id) {
        it.copy(currentFile = file, currentWritten = written, currentSize = size)
    }

    fun entryFinished(id: Long, ok: Boolean) = update(id) {
        if (ok) it.copy(filesDone = it.filesDone + 1)
        else it.copy(filesFailed = it.filesFailed + 1)
    }

    fun entryFailed(id: Long, name: String, reason: String) = update(id) {
        it.copy(
            filesFailed = it.filesFailed + 1,
            error = reason,
            message = "Failed $name: $reason",
        )
    }

    fun get(id: Long): QueueJob? = _jobs.value.firstOrNull { it.id == id }

    fun finish(id: Long, status: JobStatus, message: String, error: String? = null) {
        update(id) { it.copy(status = status, message = message, error = error) }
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
                status = status,
                message = o.optString("message"),
                filesTotal = o.optInt("filesTotal"),
                filesDone = o.optInt("filesDone"),
                filesFailed = o.optInt("filesFailed"),
                error = o.optString("error").ifEmpty { null },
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
                put("archiveName", job.archiveName)
                put("status", job.status.name)
                put("message", job.message)
                put("filesTotal", job.filesTotal)
                put("filesDone", job.filesDone)
                put("filesFailed", job.filesFailed)
                put("error", job.error ?: "")
            })
        }
        Prefs.history = arr.toString()
    }
}
