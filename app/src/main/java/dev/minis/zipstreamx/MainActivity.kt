package dev.minis.zipstreamx

import android.Manifest
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.StatFs
import android.text.format.Formatter
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import dev.minis.zipstreamx.databinding.ActivityMainBinding
import dev.minis.zipstreamx.databinding.DialogChooseFilesBinding
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val adapter = QueueAdapter(
        onCancel = { DownloadService.cancel(this, it) },
        onRetry = { DownloadService.retry(this, it) },
        onDelete = { DownloadQueue.remove(it) },
        onOpenBrowser = { url ->
            startActivity(Intent(this, BrowserActivity::class.java).putExtra("url", url))
        },
        onDeleteFiles = { id, archiveName -> confirmDeleteFiles(id, archiveName) },
    )

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.queueList.layoutManager = LinearLayoutManager(this)
        binding.queueList.adapter = adapter

        binding.browserButton.setOnClickListener { startActivity(Intent(this, BrowserActivity::class.java)) }
        binding.settingsButton.setOnClickListener { startActivity(Intent(this, SettingsActivity::class.java)) }
        binding.linksLayout.setEndIconOnClickListener { pasteLinks() }
        binding.chooseFilesSwitch.isChecked = Prefs.chooseFiles
        binding.chooseFilesSwitch.setOnCheckedChangeListener { _, checked -> Prefs.chooseFiles = checked }
        binding.addButton.setOnClickListener { addToQueue() }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    DownloadQueue.jobs.collect {
                        val snap = DownloadQueue.snapshot()
                        adapter.submit(snap)
                        updateReadingCard(snap.firstOrNull { it.reading && it.status == JobStatus.RUNNING })
                    }
                }
                // 1s tick: speeds/ETAs must decay and refresh even when no bytes arrive (stalls).
                launch {
                    while (true) {
                        kotlinx.coroutines.delay(1000)
                        adapter.submit(DownloadQueue.snapshot())
                    }
                }
            }
        }
        DownloadQueue.restoreHistory()

        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        if (savedInstanceState == null) handleIncoming(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncoming(intent)
    }

    /** Browser download tap (auto_download) enqueues right away; a bare url is just pasted. */
    private fun handleIncoming(intent: Intent) {
        val url = intent.getStringExtra("url")?.takeIf { it.isNotBlank() } ?: return
        if (!intent.getBooleanExtra("auto_download", false)) {
            binding.linksInput.setText(url)
            return
        }
        if (Prefs.wifiOnly && !Net.isWifi(this)) {
            Toast.makeText(this, "Wi-Fi only is on — connect to Wi-Fi first", Toast.LENGTH_LONG).show()
            binding.linksInput.setText(url)
            return
        }
        val headers = buildMap {
            intent.getStringExtra("cookie")?.takeIf { it.isNotBlank() }?.let { put("Cookie", it) }
            intent.getStringExtra("user_agent")?.takeIf { it.isNotBlank() }?.let { put("User-Agent", it) }
        }
        if (Prefs.chooseFiles) chooseThenEnqueue(listOf(listOf(url)), headers) else enqueue(listOf(url), headers = headers)
    }

    /** Reading card (below the queue): shown only while a job scans its archive headers/probe. */
    private fun updateReadingCard(job: QueueJob?) {
        if (job == null) {
            binding.readingCard.visibility = android.view.View.GONE
            return
        }
        binding.readingCard.visibility = android.view.View.VISIBLE
        binding.readingTitle.text = job.archiveName
        val percent = if (job.readTotal > 0)
            ((job.readDone * 100) / job.readTotal).toInt().coerceIn(0, 100) else -1
        binding.readingProgress.isIndeterminate = percent < 0
        if (percent >= 0) binding.readingProgress.progress = percent
        binding.readingStats.text = if (percent >= 0) {
            "Reading archive… ${ProgressFormat.formatBytes(job.readDone)} / " +
                "${ProgressFormat.formatBytes(job.readTotal)} · $percent%"
        } else {
            "Reading archive…"
        }
    }

    /** Finished job card, second action: delete its files from Downloads, then remove the card. */
    private fun confirmDeleteFiles(id: Long, archiveName: String) {
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle("Delete downloaded files?")
            .setMessage(
                "This deletes the files of \"$archiveName\" from Downloads " +
                    "and removes this entry from the list. This can't be undone.",
            )
            .setPositiveButton("Delete files") { _, _ ->
                lifecycleScope.launch {
                    val deleted = withContext(Dispatchers.IO) {
                        MediaStoreSink.deleteArchiveFiles(this@MainActivity, archiveName)
                    }
                    DownloadQueue.remove(id)
                    Toast.makeText(
                        this@MainActivity,
                        if (deleted > 0) "Deleted $deleted file(s)" else "No downloaded files found",
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
            .setNegativeButton("Return", null)
            .show()
    }

    override fun onResume() {
        super.onResume()
        updateFreeSpace()
    }

    private fun updateFreeSpace() {
        try {
            val stat = StatFs(Environment.getExternalStorageDirectory().path)
            binding.freeSpace.text = "${Formatter.formatFileSize(this, stat.availableBytes)} free on your phone"
        } catch (e: Exception) {
            binding.freeSpace.text = ""
        }
    }

    private fun pasteLinks() {
        val clipboard = getSystemService(ClipboardManager::class.java)
        val text = clipboard?.primaryClip
            ?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)
            ?.coerceToText(this)
            ?.toString()
        if (text.isNullOrBlank()) {
            Toast.makeText(this, "Clipboard is empty", Toast.LENGTH_SHORT).show()
            return
        }
        val current = binding.linksInput.text?.toString().orEmpty()
        binding.linksInput.setText(if (current.isBlank()) text else current.trimEnd() + "\n" + text)
    }

    private fun addToQueue() {
        // ABDM-style: paste any number of links at once — one per line or
        // space-separated. Links belonging to one multi-part archive are
        // grouped into a single job; everything else stays its own job.
        val urls = binding.linksInput.text?.toString().orEmpty()
            .split(Regex("\\s+")).map { it.trim() }
            .filter { it.startsWith("http://") || it.startsWith("https://") }
            .distinct()
        if (urls.isEmpty()) {
            Toast.makeText(this, "Paste at least one http(s) link", Toast.LENGTH_SHORT).show()
            return
        }
        if (Prefs.wifiOnly && !Net.isWifi(this)) {
            Toast.makeText(this, "Wi-Fi only is on — connect to Wi-Fi first", Toast.LENGTH_LONG).show()
            return
        }
        binding.linksInput.setText("")
        val groups = MultiPart.group(urls)
        groups.filter { it.size > 1 }.forEach {
            Toast.makeText(
                this,
                "Multi-part archive detected: ${it.size} links treated as one archive",
                Toast.LENGTH_LONG,
            ).show()
        }
        if (Prefs.chooseFiles) chooseThenEnqueue(groups) else groups.forEach { enqueue(it) }
    }

    private fun enqueue(urls: List<String>, selection: Set<String>? = null, headers: Map<String, String> = emptyMap()) {
        val id = DownloadQueue.add(urls, selection, headers)
        if (!DownloadService.kick(this)) {
            // Blocked background start: fail visibly instead of stranding a QUEUED job.
            DownloadQueue.finish(id, JobStatus.FAILED, "Failed", "Couldn't start the download service — tap retry")
        }
    }

    private fun chooseThenEnqueue(groups: List<List<String>>, headers: Map<String, String> = emptyMap()) {
        lifecycleScope.launch {
            for (urls in groups) {
                val name = DownloadQueue.archiveNameFor(urls)
                val fileName = MultiPart.fileNameOf(urls.first()).ifBlank { name }
                Toast.makeText(
                    this@MainActivity,
                    "Reading file list of $fileName…",
                    Toast.LENGTH_SHORT,
                ).show()
                binding.freeSpace.text = "Reading file list of $fileName…"
                val entries = withContext(Dispatchers.IO) {
                    ArchiveEngine.listEntries(urls, cacheDir, Prefs.parseHeaders() + headers, Prefs.parallelConnections) { done, total ->
                        binding.freeSpace.post {
                            binding.freeSpace.text =
                                "Reading file list… ${Formatter.formatFileSize(this@MainActivity, done)} / ${Formatter.formatFileSize(this@MainActivity, total)}"
                        }
                    }
                }
                updateFreeSpace()
                if (entries.isNullOrEmpty()) {
                    // Unreadable or encrypted index: keep every file.
                    enqueue(urls, headers = headers)
                    continue
                }
                val chosen = pickEntries(name, entries)
                if (chosen != null) enqueue(urls, chosen, headers)
            }
        }
    }

    private suspend fun pickEntries(name: String, entries: List<Pair<String, Long>>): Set<String>? =
        suspendCancellableCoroutine { cont ->
            val sheet = com.google.android.material.bottomsheet.BottomSheetDialog(this)
            val b = DialogChooseFilesBinding.inflate(layoutInflater)
            sheet.setContentView(b.root)
            val metrics = resources.displayMetrics
            b.root.layoutParams = android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (metrics.heightPixels * 0.78).toInt(),
            )
            lateinit var adapter: ChooseFilesAdapter
            fun updateSummary() {
                b.summary.text = getString(
                    R.string.choose_files_summary,
                    adapter.selected.size,
                    adapter.entries.size,
                    Formatter.formatFileSize(this, adapter.selectedSize()),
                )
            }
            adapter = ChooseFilesAdapter(entries) { updateSummary() }
            b.filesList.layoutManager = LinearLayoutManager(this)
            b.filesList.adapter = adapter
            b.searchInput.doAfterTextChanged { adapter.filter(it?.toString().orEmpty()) }
            b.selectAll.setOnClickListener { adapter.selectAll() }
            b.selectNone.setOnClickListener { adapter.selectNone() }
            b.downloadSelected.setOnClickListener {
                val chosen = adapter.selected.toSet()
                sheet.dismiss()
                cont.resume(chosen)
            }
            sheet.setOnCancelListener { if (cont.isActive) cont.resume(null) }
            updateSummary()
            sheet.show()
        }
}
