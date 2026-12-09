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
                launch { DownloadQueue.jobs.collect { adapter.submit(DownloadQueue.snapshot()) } }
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

        intent.getStringExtra("url")?.takeIf { it.isNotBlank() }?.let { binding.linksInput.setText(it) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        intent.getStringExtra("url")?.takeIf { it.isNotBlank() }?.let { binding.linksInput.setText(it) }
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
        val urls = binding.linksInput.text?.toString().orEmpty()
            .lines().map { it.trim() }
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
        if (Prefs.chooseFiles) chooseThenEnqueue(urls) else urls.forEach { enqueue(it) }
    }

    private fun enqueue(url: String, selection: Set<String>? = null) {
        DownloadQueue.add(url, selection)
        DownloadService.kick(this)
    }

    private fun chooseThenEnqueue(urls: List<String>) {
        lifecycleScope.launch {
            for (url in urls) {
                val name = DownloadQueue.archiveName(url)
                val fileName = url.substringBefore('?').substringBefore('#').substringAfterLast('/')
                    .ifBlank { name }
                Toast.makeText(
                    this@MainActivity,
                    "Reading file list of $fileName…",
                    Toast.LENGTH_SHORT,
                ).show()
                val entries = withContext(Dispatchers.IO) {
                    ArchiveEngine.listEntries(url, cacheDir, Prefs.parseHeaders(), Prefs.parallelConnections)
                }
                if (entries.isNullOrEmpty()) {
                    // Unreadable or encrypted index: keep every file.
                    enqueue(url)
                    continue
                }
                val chosen = pickEntries(name, entries)
                if (chosen != null) enqueue(url, chosen)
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
