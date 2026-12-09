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

        // Quick report for failed jobs: what went wrong, right in the card.
        if (job.status == JobStatus.FAILED) {
            val reason = job.error ?: job.message
            b.jobReport.text = reason.ifBlank { "Unknown error" }
            b.jobReport.visibility = View.VISIBLE
        } else {
            b.jobReport.visibility = View.GONE
        }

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

        // Finished jobs can be removed from the list/history.
        b.deleteButton.visibility =
            if (job.status == JobStatus.QUEUED || job.status == JobStatus.RUNNING) View.GONE else View.VISIBLE
        b.deleteButton.setOnClickListener { onDelete(job.id) }
    }
}
