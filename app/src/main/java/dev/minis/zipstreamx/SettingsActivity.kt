package dev.minis.zipstreamx

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import android.provider.Settings
import android.text.format.Formatter
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.widget.doAfterTextChanged
import dev.minis.zipstreamx.databinding.ActivitySettingsBinding

class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.toolbar.setNavigationOnClickListener { finish() }

        // Appearance
        binding.themeGroup.check(
            when (Prefs.theme) {
                "light" -> R.id.themeLight
                "dark" -> R.id.themeDark
                else -> R.id.themeSystem
            }
        )
        binding.themeGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val theme = when (checkedId) {
                R.id.themeLight -> "light"
                R.id.themeDark -> "dark"
                else -> "system"
            }
            Prefs.theme = theme
            AppCompatDelegate.setDefaultNightMode(
                when (theme) {
                    "light" -> AppCompatDelegate.MODE_NIGHT_NO
                    "dark" -> AppCompatDelegate.MODE_NIGHT_YES
                    else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
                }
            )
        }

        // Simultaneous downloads
        binding.simultaneousValue.text = Prefs.simultaneousDownloads.toString()
        binding.simultaneousSlider.value = Prefs.simultaneousDownloads.toFloat().coerceIn(1f, 4f)
        binding.simultaneousSlider.addOnChangeListener { _, value, fromUser ->
            if (fromUser) {
                Prefs.simultaneousDownloads = value.toInt()
                binding.simultaneousValue.text = value.toInt().toString()
            }
        }

        // Parallel connections
        binding.connectionsValue.text = Prefs.parallelConnections.toString()
        binding.connectionsSlider.value = Prefs.parallelConnections.toFloat().coerceIn(1f, 8f)
        binding.connectionsSlider.addOnChangeListener { _, value, fromUser ->
            if (fromUser) {
                Prefs.parallelConnections = value.toInt()
                binding.connectionsValue.text = value.toInt().toString()
            }
        }

        // Switches
        binding.avoidRateLimitsSwitch.isChecked = Prefs.avoidRateLimits
        binding.avoidRateLimitsSwitch.setOnCheckedChangeListener { _, v -> Prefs.avoidRateLimits = v }

        binding.wifiOnlySwitch.isChecked = Prefs.wifiOnly
        binding.wifiOnlySwitch.setOnCheckedChangeListener { _, v -> Prefs.wifiOnly = v }

        binding.checkSpaceSwitch.isChecked = Prefs.checkFreeSpace
        binding.checkSpaceSwitch.setOnCheckedChangeListener { _, v -> Prefs.checkFreeSpace = v }

        binding.skipExistingSwitch.isChecked = Prefs.skipExisting
        binding.skipExistingSwitch.setOnCheckedChangeListener { _, v -> Prefs.skipExisting = v }

        // Text fields
        binding.onlyFilesInput.setText(Prefs.onlyFiles)
        binding.onlyFilesInput.doAfterTextChanged { Prefs.onlyFiles = it?.toString().orEmpty() }

        binding.customHeadersInput.setText(Prefs.customHeaders)
        binding.customHeadersInput.doAfterTextChanged { Prefs.customHeaders = it?.toString().orEmpty() }

        // Destination / free space
        val available = try {
            Formatter.formatFileSize(this, StatFs(Environment.getExternalStorageDirectory().path).availableBytes)
        } catch (e: Exception) {
            "?"
        }
        binding.settingsFreeSpace.text = "$available free on your phone"

        binding.batteryButton.setOnClickListener {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                .setData(Uri.parse("package:$packageName"))
            runCatching { startActivity(intent) }.onFailure {
                runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
            }
        }
        updateBatteryButton()
    }

    override fun onResume() {
        super.onResume()
        if (::binding.isInitialized) updateBatteryButton()
    }

    private fun updateBatteryButton() {
        val ignoring = getSystemService(PowerManager::class.java)
            ?.isIgnoringBatteryOptimizations(packageName) == true
        binding.batteryButton.text =
            if (ignoring) "Battery optimization off ✓" else "Allow unrestricted battery"
        binding.batteryButton.isEnabled = !ignoring
    }
}
