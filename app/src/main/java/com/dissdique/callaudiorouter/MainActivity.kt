package com.dissdique.callaudiorouter

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.ArrayAdapter
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.dissdique.callaudiorouter.databinding.ActivityMainBinding

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: SharedPreferences

    private var pairedDevices: List<BluetoothDevice> = emptyList()
    private val uiHandler = Handler(Looper.getMainLooper())
    private val deviceTicker = object : Runnable {
        override fun run() {
            updateCurrentDeviceText()
            uiHandler.postDelayed(this, 1000L)
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val allGranted = results.values.all { it }
        binding.textStatus.text =
            if (allGranted) "Status: permissions granted" else "Status: missing permissions - override won't work"
        if (allGranted && prefs.getString(KEY_DEVICE_ADDRESS, null).isNullOrEmpty()) refreshPairedDevices()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)

        binding.switchEnabled.isChecked = prefs.getBoolean(KEY_ENABLED, false)
        updateStatusText()

        binding.buttonRequestPermissions.setOnClickListener {
            requestNeededPermissions()
        }

        binding.buttonForceNow.setOnClickListener { forceToSelectedDevice() }

        binding.buttonHelper.setOnClickListener {
            if (isHelperOn()) {
                startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS))
            } else {
                // Sideloaded apps need "Allow restricted settings" first; go to the app's info page.
                startActivity(
                    Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                        .setData(android.net.Uri.parse("package:$packageName"))
                )
                binding.textStatus.text =
                    "Status: tap the 3 dots (top right) > Allow restricted settings, then come back and tap Set up again"
            }
        }

        binding.buttonChangeDevice.setOnClickListener {
            prefs.edit().remove(KEY_DEVICE_ADDRESS).remove(KEY_DEVICE_NAME).apply()
            applyLockState()
            refreshPairedDevices()
        }

        binding.buttonRefreshDevices.setOnClickListener {
            refreshPairedDevices()
        }

        binding.listPairedDevices.setOnItemClickListener { _, _, position, _ ->
            val device = pairedDevices.getOrNull(position) ?: return@setOnItemClickListener
            saveSelectedDevice(device)
        }

        binding.switchEnabled.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit().putBoolean(KEY_ENABLED, isChecked).apply()
            if (isChecked) {
                if (!hasAllPermissions()) {
                    binding.textStatus.text = "Status: grant permissions first"
                    binding.switchEnabled.isChecked = false
                    prefs.edit().putBoolean(KEY_ENABLED, false).apply()
                    return@setOnCheckedChangeListener
                }
                if (prefs.getString(KEY_DEVICE_ADDRESS, null).isNullOrEmpty()) {
                    binding.textStatus.text = "Status: pick a device from the list first"
                    binding.switchEnabled.isChecked = false
                    prefs.edit().putBoolean(KEY_ENABLED, false).apply()
                    return@setOnCheckedChangeListener
                }
                try {
                    ContextCompat.startForegroundService(
                        this,
                        Intent(this, CallAudioRouterService::class.java)
                    )
                    binding.textStatus.text = "Status: running - watching for calls"
                } catch (e: Exception) {
                    prefs.edit().putBoolean(KEY_ENABLED, false).apply()
                    binding.switchEnabled.isChecked = false
                    binding.textStatus.text = "Status: could not start (${e.javaClass.simpleName}: ${e.message})"
                }
            } else {
                try {
                    stopService(Intent(this, CallAudioRouterService::class.java))
                } catch (_: Exception) {
                }
                if (!binding.textStatus.text.startsWith("Status: could not")) {
                    binding.textStatus.text = "Status: disabled"
                }
            }
        }

        applyLockState()
        if (hasAllPermissions() && prefs.getString(KEY_DEVICE_ADDRESS, null).isNullOrEmpty()) {
            refreshPairedDevices()
        }
    }

    private fun isHelperOn(): Boolean {
        val enabled = android.provider.Settings.Secure.getString(
            contentResolver, android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ).orEmpty()
        return enabled.contains("$packageName/.CallScreenAccessibilityService") ||
            enabled.contains("$packageName/$packageName.CallScreenAccessibilityService")
    }

    private fun updateHelperText() {
        val on = isHelperOn()
        binding.textHelper.text =
            if (on) "Auto-tap helper: ON \u2705" else "Auto-tap helper: OFF (needed to pick your device on the call screen)"
        binding.buttonHelper.text = if (on) "Settings" else "Set up"
    }

    override fun onResume() {
        super.onResume()
        updateHelperText()
        uiHandler.post(deviceTicker)
    }

    override fun onPause() {
        super.onPause()
        uiHandler.removeCallbacks(deviceTicker)
    }

    private fun updateCurrentDeviceText() {
        val am = getSystemService(AudioManager::class.java)
        val dev = RouteHelper.actualDevice(am)
        val target = prefs.getString(KEY_DEVICE_ADDRESS, null)
        binding.textCurrentDevice.text = if (dev == null) {
            "Call audio is on: nothing (no call right now)"
        } else {
            val mark = when {
                !target.isNullOrEmpty() && dev.address == target -> "  \u2705 your device"
                dev.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE ||
                    dev.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "  \u26A0 phone"
                else -> "  \u26A0 NOT your device"
            }
            "Call audio is on: ${RouteHelper.nameOf(dev)} (${RouteHelper.typeLabel(dev.type)})$mark"
        }
        binding.textLog.text = RouteHelper.logText()
    }

    /** Same as manually tapping Phone, then tapping the Bluetooth device. */
    private fun forceToSelectedDevice() {
        val am = getSystemService(AudioManager::class.java)
        val address = prefs.getString(KEY_DEVICE_ADDRESS, null)
        if (address.isNullOrEmpty()) {
            binding.textStatus.text = "Status: pick a device from the list first"
            return
        }
        try {
            val devices = am.availableCommunicationDevices
            val target = devices.firstOrNull { it.address == address }
            if (target == null) {
                binding.textStatus.text = "Status: your device isn't connected right now"
                return
            }
            val phone = devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }
            if (phone != null) am.setCommunicationDevice(phone)
            uiHandler.postDelayed({
                try {
                    val ok = am.setCommunicationDevice(target)
                    binding.textStatus.text =
                        if (ok) "Status: switched to ${RouteHelper.nameOf(target)}" else "Status: switch failed - try again"
                    updateCurrentDeviceText()
                } catch (e: Exception) {
                    binding.textStatus.text = "Status: switch failed (${e.javaClass.simpleName})"
                }
            }, 400L)
        } catch (e: Exception) {
            binding.textStatus.text = "Status: switch failed (${e.javaClass.simpleName})"
        }
    }

    /** Once a device is chosen: hide the list, stop listing/scanning paired devices. */
    private fun applyLockState() {
        val locked = !prefs.getString(KEY_DEVICE_ADDRESS, null).isNullOrEmpty()
        binding.pickerRow.visibility = if (locked) android.view.View.GONE else android.view.View.VISIBLE
        binding.listPairedDevices.visibility = if (locked) android.view.View.GONE else android.view.View.VISIBLE
        binding.lockedRow.visibility = if (locked) android.view.View.VISIBLE else android.view.View.GONE
        binding.textLocked.text = "Locked to: ${prefs.getString(KEY_DEVICE_NAME, "")}"
    }

    private fun saveSelectedDevice(device: BluetoothDevice) {
        val name = deviceDisplayName(device)
        prefs.edit()
            .putString(KEY_DEVICE_ADDRESS, device.address)
            .putString(KEY_DEVICE_NAME, name)
            .apply()
        binding.textStatus.text = "Status: locked to $name - no more scanning"
        applyLockState()
    }

    @Suppress("MissingPermission")
    private fun deviceDisplayName(device: BluetoothDevice): String {
        return try {
            device.name ?: device.address
        } catch (e: SecurityException) {
            device.address
        }
    }

    @Suppress("MissingPermission")
    private fun refreshPairedDevices() {
        if (!prefs.getString(KEY_DEVICE_ADDRESS, null).isNullOrEmpty()) return
        if (!hasAllPermissions()) {
            binding.textStatus.text = "Status: grant permissions to list devices"
            return
        }
        val bluetoothManager = getSystemService(BluetoothManager::class.java)
        val adapter: BluetoothAdapter? = bluetoothManager?.adapter
        if (adapter == null || !adapter.isEnabled) {
            binding.textStatus.text = "Status: turn on Bluetooth to see paired devices"
            pairedDevices = emptyList()
            renderDeviceList()
            return
        }
        pairedDevices = try {
            adapter.bondedDevices?.toList() ?: emptyList()
        } catch (e: SecurityException) {
            emptyList()
        }
        renderDeviceList()
    }

    private fun renderDeviceList() {
        val selectedAddress = prefs.getString(KEY_DEVICE_ADDRESS, null)
        val labels = pairedDevices.map { device ->
            val name = deviceDisplayName(device)
            if (device.address == selectedAddress) "\u2713 $name" else name
        }
        binding.listPairedDevices.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_list_item_single_choice,
            labels
        )
        val selectedIndex = pairedDevices.indexOfFirst { it.address == selectedAddress }
        if (selectedIndex >= 0) {
            binding.listPairedDevices.setItemChecked(selectedIndex, true)
        }
    }

    private fun updateStatusText() {
        val selectedName = prefs.getString(KEY_DEVICE_NAME, null)
        binding.textStatus.text = when {
            prefs.getBoolean(KEY_ENABLED, false) && selectedName != null ->
                "Status: running - routing calls to $selectedName"
            selectedName != null -> "Status: idle - $selectedName selected"
            else -> "Status: idle - no device selected"
        }
    }

    private fun hasAllPermissions(): Boolean {
        val needed = mutableListOf(
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.MODIFY_AUDIO_SETTINGS
        )
        if (Build.VERSION.SDK_INT >= 31) needed.add(Manifest.permission.BLUETOOTH_CONNECT)
        if (Build.VERSION.SDK_INT >= 33) needed.add(Manifest.permission.POST_NOTIFICATIONS)
        return needed.all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun requestNeededPermissions() {
        val needed = mutableListOf(
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.MODIFY_AUDIO_SETTINGS
        )
        if (Build.VERSION.SDK_INT >= 31) needed.add(Manifest.permission.BLUETOOTH_CONNECT)
        if (Build.VERSION.SDK_INT >= 33) needed.add(Manifest.permission.POST_NOTIFICATIONS)
        permissionLauncher.launch(needed.toTypedArray())
    }

    companion object {
        const val PREFS_NAME = "call_audio_router_prefs"
        const val KEY_DEVICE_ADDRESS = "device_address"
        const val KEY_DEVICE_NAME = "device_name"
        const val KEY_ENABLED = "enabled"
    }
}
