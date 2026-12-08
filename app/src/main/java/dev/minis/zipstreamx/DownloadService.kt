package dev.minis.zipstreamx

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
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

        /** Starts the queue workers (jobs are added to [DownloadQueue] beforehand). */
        fun kick(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, DownloadService::class.java).setAction(ACTION_KICK),
            )
        }

        fun cancel(context: Context, id: Long) {
            context.startService(
                Intent(context, DownloadService::class.java).setAction(ACTION_CANCEL).putExtra(EXTRA_ID, id)
            )
        }

        fun retry(context: Context, id: Long) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, DownloadService::class.java).setAction(ACTION_RETRY).putExtra(EXTRA_ID, id),
            )
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val workerLock = Any()
    private var activeWorkers = 0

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
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private suspend fun runJob(job: QueueJob) = withContext(Dispatchers.IO) {
        val id = job.id
        val options = DownloadOptions(
            headers = Prefs.parseHeaders(),
            onlyFiles = Prefs.parseOnlyFiles(),
            selection = job.selection,
            checkFreeSpace = Prefs.checkFreeSpace,
            avoidRateLimits = Prefs.avoidRateLimits,
            connections = Prefs.parallelConnections,
        )
        try {
            val engine = ArchiveEngine(
                url = job.url,
                cacheDir = cacheDir,
                sinkFactory = { name, size ->
                    if (Prefs.skipExisting && MediaStoreSink.exists(this@DownloadService, job.archiveName, name, size)) {
                        null
                    } else {
                        MediaStoreSink(this@DownloadService, job.archiveName, name)
                    }
                },
                callbacks = object : ArchiveEngine.Callbacks {
                    override fun onEntryStarted(name: String, size: Long) {
                        DownloadQueue.entryStarted(id)
                        DownloadQueue.progress(id, name, 0, size)
                    }

                    override fun onEntryProgress(name: String, written: Long, size: Long) =
                        DownloadQueue.progress(id, name, written, size)

                    override fun onEntryFinished(name: String) {
                        DownloadQueue.entryFinished(id, true)
                        DownloadQueue.message(id, "Saved $name")
                    }

                    override fun onEntrySkipped(name: String) {
                        DownloadQueue.entryFinished(id, true)
                        DownloadQueue.message(id, "Skipped (already downloaded) $name")
                    }

                    override fun onEntryFailed(name: String, reason: String) {
                        DownloadQueue.entryFailed(id, name, reason)
                    }

                    override fun onError(message: String) = DownloadQueue.message(id, message)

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
            DownloadQueue.finish(id, JobStatus.FAILED, "Failed", e.message ?: e.javaClass.simpleName)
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
        startForeground(NOTIFICATION_ID, notification())
    }

    private fun notification(): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.download_running))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
