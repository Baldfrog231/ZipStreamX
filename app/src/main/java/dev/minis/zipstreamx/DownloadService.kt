package dev.minis.zipstreamx

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Foreground service that runs the download queue. */
class DownloadService : Service() {

    companion object {
        const val ACTION_KICK = "dev.minis.zipstreamx.KICK"
        const val ACTION_CANCEL = "dev.minis.zipstreamx.CANCEL"
        const val ACTION_RETRY = "dev.minis.zipstreamx.RETRY"
        const val EXTRA_ID = "id"
        private const val CHANNEL_ID = "downloads"
        private const val NOTIFICATION_ID = 42

        /** Starts the queue workers (jobs are added to [DownloadQueue] beforehand). False = start blocked. */
        fun kick(context: Context): Boolean = runCatching {
            ContextCompat.startForegroundService(
                context,
                Intent(context, DownloadService::class.java).setAction(ACTION_KICK),
            )
        }.isSuccess

        fun cancel(context: Context, id: Long) {
            context.startService(
                Intent(context, DownloadService::class.java).setAction(ACTION_CANCEL).putExtra(EXTRA_ID, id)
            )
        }

        fun retry(context: Context, id: Long) {
            runCatching {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, DownloadService::class.java).setAction(ACTION_RETRY).putExtra(EXTRA_ID, id),
                )
            }.onFailure {
                android.widget.Toast.makeText(context, "Couldn't restart download — open the app and tap retry again", android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val workerLock = Any()
    private var activeWorkers = 0

    // Held only while workers run: without them the CPU/Wi-Fi can sleep between
    // packets (screen off / app backgrounded) and throughput collapses even
    // though the foreground service keeps the process alive.
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private fun acquireLocks() {
        synchronized(workerLock) {
            if (wakeLock?.isHeld == true) return
            val pm = getSystemService(PowerManager::class.java)
            wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ZipStreamX:download")
                ?.apply { setReferenceCounted(false); acquire() }
            val wm = getSystemService(WifiManager::class.java)
            @Suppress("DEPRECATION")
            val type = if (android.os.Build.VERSION.SDK_INT >= 29)
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL
            @Suppress("DEPRECATION")
            wifiLock = wm?.createWifiLock(type, "ZipStreamX:download")
                ?.apply { setReferenceCounted(false); acquire() }
        }
    }

    private fun releaseLocks() {
        synchronized(workerLock) {
            runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
            runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
            wakeLock = null
            wifiLock = null
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> DownloadQueue.cancel(intent.getLongExtra(EXTRA_ID, -1))
            ACTION_RETRY -> {
                DownloadQueue.retry(intent.getLongExtra(EXTRA_ID, -1))
                startWorkers()
            }
            ACTION_KICK -> startWorkers()
        }
        return START_NOT_STICKY
    }

    private fun startWorkers() {
        if (!DownloadQueue.hasQueued()) return
        ensureForeground()
        acquireLocks()
        val want = Prefs.simultaneousDownloads.coerceIn(1, 4)
        synchronized(workerLock) {
            while (activeWorkers < want && DownloadQueue.hasQueued()) {
                activeWorkers++
                scope.launch { workerLoop() }
            }
        }
    }

    private suspend fun workerLoop() {
        try {
            while (true) {
                val job = DownloadQueue.takeNext() ?: break
                runJob(job)
            }
        } finally {
            val idle = synchronized(workerLock) {
                activeWorkers--
                activeWorkers == 0 && !DownloadQueue.hasQueued()
            }
            if (idle) withContext(Dispatchers.Main) {
                releaseLocks()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private suspend fun runJob(job: QueueJob) = withContext(Dispatchers.IO) {
        val id = job.id
        val options = DownloadOptions(
            headers = Prefs.parseHeaders() + job.headers,
            onlyFiles = Prefs.parseOnlyFiles(),
            selection = job.selection,
            checkFreeSpace = Prefs.checkFreeSpace,
            avoidRateLimits = Prefs.avoidRateLimits,
            connections = Prefs.parallelConnections,
        )
        try {
            val engine = ArchiveEngine(
                urls = job.links(),
                cacheDir = cacheDir,
                sinkFactory = { name, size ->
                    if (Prefs.skipExisting && MediaStoreSink.exists(this@DownloadService, job.archiveName, name, size)) {
                        null
                    } else {
                        MediaStoreSink(this@DownloadService, job.archiveName, name)
                    }
                },
                callbacks = object : ArchiveEngine.Callbacks {
                    override fun onTotals(totalBytes: Long) {
                        DownloadQueue.totals(id, totalBytes)
                    }

                    override fun onReadingProgress(done: Long, total: Long) {
                        DownloadQueue.readingProgress(id, done, total)
                        refreshNotification(id)
                    }

                    override fun onEntryStarted(name: String, size: Long) {
                        DownloadQueue.entryStarted(id)
                        DownloadQueue.progress(id, name, 0, size)
                    }

                    override fun onEntryProgress(name: String, written: Long, size: Long) {
                        DownloadQueue.progress(id, name, written, size)
                        refreshNotification(id)
                    }

                    override fun onEntryFinished(name: String) {
                        DownloadQueue.entryFinished(id, true)
                        DownloadQueue.message(id, "Saved $name")
                    }

                    override fun onEntrySkipped(name: String) {
                        DownloadQueue.entryFinished(id, true)
                        DownloadQueue.message(id, "Skipped (already downloaded) $name")
                    }

                    override fun onEntryFailed(name: String, reason: String, kind: ErrorKind) {
                        DownloadQueue.entryFailed(id, name, reason, kind)
                    }

                    override fun onError(message: String) = DownloadQueue.jobError(id, message)

                    override fun isCancelled(): Boolean =
                        DownloadQueue.isCancelled(id) || Thread.currentThread().isInterrupted
                },
                options = options,
            )
            engine.run()
            val state = DownloadQueue.get(id)
            when {
                DownloadQueue.isCancelled(id) ->
                    DownloadQueue.finish(id, JobStatus.CANCELLED, "Cancelled")
                state != null && state.filesFailed > 0 && state.filesDone == 0 ->
                    DownloadQueue.finish(
                        id, JobStatus.FAILED,
                        "Failed", state.error ?: "All files failed",
                    )
                else -> DownloadQueue.finish(id, JobStatus.DONE, "Done")
            }
        } catch (e: CancellationException) {
            DownloadQueue.finish(id, JobStatus.CANCELLED, "Cancelled")
        } catch (e: Exception) {
            val detail = e.message ?: e.javaClass.simpleName
            DownloadQueue.jobError(id, detail)
            DownloadQueue.finish(id, JobStatus.FAILED, "Failed", detail)
        }
    }

    private fun ensureForeground() {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, getString(R.string.download_channel), NotificationManager.IMPORTANCE_LOW)
                    .apply { description = getString(R.string.download_channel_desc) }
            )
        }
        startForeground(
            NOTIFICATION_ID, notification(),
            android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
    }

    private val lastNotifyMs = java.util.concurrent.atomic.AtomicLong(0)

    /** Throttled (1/s) shade update with live speed/size/ETA of the given job. */
    private fun refreshNotification(id: Long) {
        val now = System.currentTimeMillis()
        if (now - lastNotifyMs.get() < 1000) return
        lastNotifyMs.set(now)
        val job = DownloadQueue.refreshed(id) ?: return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.notify(NOTIFICATION_ID, notification(job))
    }

    private fun notification(job: QueueJob? = null): Notification {
        val percent = if (job != null && job.totalSize > 0)
            ((job.totalWritten * 100) / job.totalSize).toInt().coerceIn(0, 100) else -1
        val eta = if (job != null && job.totalSize > 0)
            ProgressFormat.etaSeconds(job.totalSize - job.totalWritten, job.speedBps) else -1
        val text = if (job == null) getString(R.string.download_running) else buildString {
            append(job.archiveName)
            if (job.reading) {
                append(" · Reading archive")
                if (job.readTotal > 0) append(" · ").append(ProgressFormat.formatBytes(job.readDone))
                    .append("/").append(ProgressFormat.formatBytes(job.readTotal))
                return@buildString
            }
            append(" · ").append(ProgressFormat.formatSpeed(job.speedBps))
            if (job.totalSize > 0) {
                append(" · ").append(ProgressFormat.formatBytes(job.totalWritten))
                    .append("/").append(ProgressFormat.formatBytes(job.totalSize))
            }
            if (eta >= 0) append(" · ETA ").append(ProgressFormat.formatDuration(eta))
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setProgress(100, if (percent >= 0) percent else 0, percent < 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    override fun onDestroy() {
        releaseLocks()
        scope.cancel()
        super.onDestroy()
    }
}
