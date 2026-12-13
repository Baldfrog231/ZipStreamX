package dev.minis.zipstreamx

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import dev.minis.zipstreamx.databinding.ItemJobBinding

class QueueAdapter(
    private val onCancel: (Long) -> Unit,
    private val onRetry: (Long) -> Unit,
    private val onDelete: (Long) -> Unit,
    private val onOpenBrowser: (String) -> Unit = {},
    private val onDeleteFiles: (Long, String) -> Unit = { _, _ -> },
) : RecyclerView.Adapter<QueueAdapter.Holder>() {

    private var items: List<QueueJob> = emptyList()

    fun submit(list: List<QueueJob>) {
        val active = list
            .filter { it.status == JobStatus.QUEUED || it.status == JobStatus.RUNNING }
            .sortedBy { it.id }
        val finished = list
            .filterNot { it.status == JobStatus.QUEUED || it.status == JobStatus.RUNNING }
            .sortedByDescending { it.id }
        items = active + finished
        notifyDataSetChanged()
    }

    class Holder(val binding: ItemJobBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(ItemJobBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val job = items[position]
        val b = holder.binding
        b.jobName.text = job.archiveName

        b.jobStatus.text = when (job.status) {
            JobStatus.QUEUED -> "Queued"
            JobStatus.RUNNING -> "${job.filesDone}/${job.filesTotal} files · ${job.message}"
            JobStatus.DONE -> buildString {
                append("Done · ").append(job.filesDone).append(" files")
                if (job.filesFailed > 0) append(", ").append(job.filesFailed).append(" failed")
            }
            JobStatus.FAILED -> "Failed · ${job.filesDone}/${job.filesTotal} files saved"
            JobStatus.CANCELLED -> "Cancelled"
        }

        // Precise report: kind + specific detail per failed file (also for partly-failed DONE jobs).
        val showReport = job.errors.isNotEmpty() ||
            (job.status == JobStatus.FAILED && (!job.error.isNullOrBlank() || job.filesFailed > 0))
        if (showReport && job.status != JobStatus.CANCELLED) {
            b.jobReport.text = if (job.errors.isNotEmpty()) {
                val shown = job.errors.take(3)
                val totalFailed = maxOf(job.filesFailed, job.errors.size)
                buildString {
                    shown.forEachIndexed { i, e -> if (i > 0) append('\n'); append(e.display()) }
                    if (totalFailed > shown.size) append("\n+${totalFailed - shown.size} more failed")
                }
            } else {
                (job.error ?: job.message).ifBlank { "Unknown error" }
            }
            b.jobReport.visibility = View.VISIBLE
        } else {
            b.jobReport.visibility = View.GONE
        }

        // Not a direct file link (or the server refused it): offer the built-in browser,
        // where the real download link usually can be reached/copied.
        val needsBrowser = job.errors.any {
            it.kind == ErrorKind.NOT_DIRECT || it.kind == ErrorKind.FORBIDDEN
        }
        b.browserButton.visibility = if (needsBrowser && job.status == JobStatus.FAILED) View.VISIBLE else View.GONE
        b.browserButton.setOnClickListener { onOpenBrowser(job.url) }

        b.jobFile.text = job.currentFile
        b.jobFile.visibility = if (job.currentFile.isEmpty()) View.GONE else View.VISIBLE

        // Live stats for running jobs: speed · downloaded/total · ETA.
        if (job.status == JobStatus.RUNNING) {
            val remaining = when {
                job.totalSize > 0 -> (job.totalSize - job.totalWritten).coerceAtLeast(0)
                job.currentSize > 0 -> (job.currentSize - job.currentWritten).coerceAtLeast(0)
                else -> -1
            }
            val eta = ProgressFormat.etaSeconds(remaining, job.speedBps)
            val sizeText = when {
                job.totalSize > 0 -> "${ProgressFormat.formatBytes(job.totalWritten)} / ${ProgressFormat.formatBytes(job.totalSize)}"
                job.currentSize > 0 -> "${ProgressFormat.formatBytes(job.currentWritten)} / ${ProgressFormat.formatBytes(job.currentSize)}"
                job.totalWritten > 0 -> ProgressFormat.formatBytes(job.totalWritten)
                else -> ""
            }
            b.jobStats.text = buildString {
                append(ProgressFormat.formatSpeed(job.speedBps))
                if (sizeText.isNotEmpty()) append(" · ").append(sizeText)
                if (eta >= 0) append(" · ETA ").append(ProgressFormat.formatDuration(eta))
            }
            b.jobStats.visibility = View.VISIBLE
        } else {
            b.jobStats.visibility = View.GONE
        }

        val percent = when {
            job.totalSize > 0 -> ((job.totalWritten * 100) / job.totalSize).toInt()
            job.currentSize > 0 -> ((job.currentWritten * 100) / job.currentSize).toInt()
            job.status == JobStatus.DONE -> 100
            else -> 0
        }
        b.jobProgress.isIndeterminate = job.status == JobStatus.RUNNING && job.totalSize <= 0L && job.currentSize <= 0
        b.jobProgress.progress = percent.coerceIn(0, 100)
        b.jobProgress.visibility = when (job.status) {
            JobStatus.RUNNING, JobStatus.DONE -> View.VISIBLE
            else -> View.GONE
        }

        when (job.status) {
            JobStatus.QUEUED, JobStatus.RUNNING -> {
                b.actionButton.text = "✕"
                b.actionButton.setOnClickListener { onCancel(job.id) }
                b.actionButton.visibility = View.VISIBLE
            }
            JobStatus.FAILED, JobStatus.CANCELLED -> {
                b.actionButton.text = "↻"
                b.actionButton.setOnClickListener { onRetry(job.id) }
                b.actionButton.visibility = View.VISIBLE
            }
            JobStatus.DONE -> b.actionButton.visibility = View.GONE
        }

        // Finished jobs can be removed from the list/history, or also delete their files.
        val finished = job.status != JobStatus.QUEUED && job.status != JobStatus.RUNNING
        b.deleteButton.visibility = if (finished) View.VISIBLE else View.GONE
        b.deleteButton.setOnClickListener { onDelete(job.id) }
        b.deleteFilesButton.visibility = if (finished) View.VISIBLE else View.GONE
        b.deleteFilesButton.setOnClickListener { onDeleteFiles(job.id, job.archiveName) }
    }
}
