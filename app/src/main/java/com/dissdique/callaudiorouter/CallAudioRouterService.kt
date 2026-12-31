package com.dissdique.callaudiorouter

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import androidx.core.app.NotificationCompat

/**
 * Holds call audio on the user-selected Bluetooth device for the whole call.
 *
 * Strategy:
 *  1. Event-driven: Android tells us the instant the communication device
 *     changes (car or phone grabbing the route) and we pull it back.
 *  2. Device-driven: when any audio device connects/disconnects mid-call
 *     (USB blip, car BT reconnect) we re-assert after a short settle delay.
 *  3. Backstop poll every 2s, only acting if we are NOT on the target.
 *  4. Rate-limited so we never fight the car in a tight loop (which itself
 *     causes audible bouncing).
 */
class CallAudioRouterService : Service() {

    private lateinit var audioManager: AudioManager
    private lateinit var telephonyManager: TelephonyManager
    private val handler = Handler(Looper.getMainLooper())

    private var telephonyCallback: TelephonyCallback? = null
    private var audioDeviceCallback: AudioDeviceCallback? = null
    private var commDeviceListener: AudioManager.OnCommunicationDeviceChangedListener? = null

    private var callActive = false
    private var lastAssertTime = 0L
    private var pendingAssert: Runnable? = null
    private var pollRunnable: Runnable? = null
    private var failCount = 0
    private var lastMissingLog = 0L
    private var modeListener: AudioManager.OnModeChangedListener? = null

    override fun onCreate() {
        super.onCreate()
        audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
        telephonyManager = getSystemService(TELEPHONY_SERVICE) as TelephonyManager

        try {
            val notification = buildNotification("Watching for calls")
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            // Don't crash the app if Android refuses the foreground start.
            getSharedPreferences(MainActivity.PREFS_NAME, MODE_PRIVATE)
                .edit().putBoolean(MainActivity.KEY_ENABLED, false).apply()
            stopSelf()
            return
        }

        RouterLog("service started; phone-state permission=" +
            (checkSelfPermission(android.Manifest.permission.READ_PHONE_STATE) == android.content.pm.PackageManager.PERMISSION_GRANTED))
        registerCallStateListener()
        registerAudioListeners()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        super.onDestroy()
        callActive = false
        cancelScheduled()
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                telephonyCallback?.let { telephonyManager.unregisterTelephonyCallback(it) }
                commDeviceListener?.let { audioManager.removeOnCommunicationDeviceChangedListener(it) }
                modeListener?.let { audioManager.removeOnModeChangedListener(it) }
            }
            audioDeviceCallback?.let { audioManager.unregisterAudioDeviceCallback(it) }
            if (Build.VERSION.SDK_INT >= 31) audioManager.clearCommunicationDevice()
        } catch (_: Exception) {
        }
    }

    // ---- listeners ---------------------------------------------------------

    private fun registerCallStateListener() {
        if (Build.VERSION.SDK_INT < 31) return
        val callback = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
            override fun onCallStateChanged(state: Int) = handleCallState(state)
        }
        telephonyCallback = callback
        try {
            telephonyManager.registerTelephonyCallback(mainExecutor, callback)
            RouterLog("call-state listener registered")
        } catch (e: Exception) {
            RouterLog("call-state listener FAILED: ${e.javaClass.simpleName}")
            updateNotification("Missing phone permission - open app to grant")
        }
    }

    private fun registerAudioListeners() {
        if (Build.VERSION.SDK_INT >= 31) {
            val listener = AudioManager.OnCommunicationDeviceChangedListener { device ->
                if (callActive) {
                    RouterLog("route changed by system -> ${RouteHelper.nameOf(device)}")
                    scheduleAssert(300L)
                }
            }
            commDeviceListener = listener
            audioManager.addOnCommunicationDeviceChangedListener(mainExecutor, listener)

            val ml = AudioManager.OnModeChangedListener { mode ->
                if (callActive) {
                    RouterLog("audio mode now $mode")
                    scheduleAssert(500L)
                }
            }
            modeListener = ml
            audioManager.addOnModeChangedListener(mainExecutor, ml)
        }

        val cb = object : AudioDeviceCallback() {
            // Only the chosen device matters; ignore every other device coming and going.
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                if (callActive && addedDevices.any { isTarget(it) }) scheduleAssert(600L)
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                if (callActive && removedDevices.any { isTarget(it) }) scheduleAssert(600L)
            }
        }
        audioDeviceCallback = cb
        audioManager.registerAudioDeviceCallback(cb, handler)
    }

    // ---- call lifecycle ----------------------------------------------------

    private fun handleCallState(state: Int) {
        RouterLog("call state = ${when (state) { 0 -> "IDLE"; 1 -> "RINGING"; 2 -> "ACTIVE"; else -> state }}")
        when (state) {
            TelephonyManager.CALL_STATE_RINGING,
            TelephonyManager.CALL_STATE_OFFHOOK -> {
                if (!callActive) {
                    callActive = true
                    updateNotification("Call active - holding your device")
                    scheduleAssert(0L)
                    startPoll()
                }
            }
            TelephonyManager.CALL_STATE_IDLE -> {
                callActive = false
                cancelScheduled()
                if (Build.VERSION.SDK_INT >= 31) {
                    try { audioManager.clearCommunicationDevice() } catch (_: Exception) {}
                }
                updateNotification("Watching for calls")
            }
        }
    }

    // ---- assertion logic ---------------------------------------------------

    /** Debounced: many triggers in a row collapse into one assertion. */
    private fun scheduleAssert(delayMs: Long) {
        pendingAssert?.let { handler.removeCallbacks(it) }
        val r = Runnable { assertTarget() }
        pendingAssert = r
        handler.postDelayed(r, delayMs)
    }

    private fun startPoll() {
        pollRunnable?.let { handler.removeCallbacks(it) }
        val r = object : Runnable {
            override fun run() {
                if (!callActive) return
                if (Build.VERSION.SDK_INT >= 31 && !isTarget(RouteHelper.actualDevice(audioManager))) {
                    scheduleAssert(0L)
                }
                handler.postDelayed(this, 2000L)
            }
        }
        pollRunnable = r
        handler.postDelayed(r, 2000L)
    }

    private fun cancelScheduled() {
        pendingAssert?.let { handler.removeCallbacks(it) }
        pollRunnable?.let { handler.removeCallbacks(it) }
        pendingAssert = null
        pollRunnable = null
    }

    private fun assertTarget() {
        if (!callActive || Build.VERSION.SDK_INT < 31) return

        val actual = RouteHelper.actualDevice(audioManager)
        if (isTarget(actual)) {
            failCount = 0
            updateNotification("Holding ${RouteHelper.nameOf(actual)}")
            return
        }

        // Rate limit. After 3 failed tries back off to 10s so we never fight Android
        // in a loop (which makes the audio bounce).
        val minGap = if (failCount >= 3) 10_000L else 400L
        val now = System.currentTimeMillis()
        if (now - lastAssertTime < minGap) {
            scheduleAssert(minGap - (now - lastAssertTime) + 50L)
            return
        }

        val target = findTargetDevice()
        if (target == null) {
            val avail = audioManager.availableCommunicationDevices
                .joinToString { "${RouteHelper.nameOf(it)}[${it.address}]" }
            if (now - lastMissingLog > 20_000L) {
                lastMissingLog = now
                RouterLog("your device not offered to apps by Android (auto-tap helper handles this). available: $avail")
            }
            updateNotification("Device not connected - waiting")
            scheduleAssert(3000L)
            return
        }

        lastAssertTime = now
        RouterLog("audio on ${RouteHelper.nameOf(actual)} -> taking it back")
        val ok = audioManager.setCommunicationDevice(target)
        updateNotification("Call audio on: ${RouteHelper.nameOf(actual)} - switching")

        // Verify. If the system ignored us, do the same thing you do by hand:
        // phone first, then the Bluetooth device.
        handler.postDelayed({
            if (!callActive) return@postDelayed
            val now2 = RouteHelper.actualDevice(audioManager)
            if (isTarget(now2)) {
                failCount = 0
                RouterLog("OK - holding ${RouteHelper.nameOf(now2)}")
                updateNotification("Holding ${RouteHelper.nameOf(now2)}")
            } else {
                RouterLog("first try ignored (ok=$ok) - doing phone-then-device")
                twoStepSwitch(target)
            }
        }, 800L)
    }

    private fun twoStepSwitch(target: AudioDeviceInfo) {
        try {
            val phone = audioManager.availableCommunicationDevices
                .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }
            if (phone != null) audioManager.setCommunicationDevice(phone)
            handler.postDelayed({
                if (!callActive) return@postDelayed
                audioManager.setCommunicationDevice(target)
                handler.postDelayed({
                    val after = RouteHelper.actualDevice(audioManager)
                    if (isTarget(after)) {
                        failCount = 0
                        RouterLog("OK after two-step")
                    } else {
                        failCount++
                        RouterLog("still on ${RouteHelper.nameOf(after)} (fail #$failCount)")
                    }
                }, 800L)
            }, 500L)
        } catch (e: Exception) {
            failCount++
            RouterLog("switch error ${e.javaClass.simpleName}")
        }
    }

    private fun RouterLog(msg: String) = RouteHelper.log(msg)

    private fun targetAddress(): String =
        getSharedPreferences(MainActivity.PREFS_NAME, MODE_PRIVATE)
            .getString(MainActivity.KEY_DEVICE_ADDRESS, "").orEmpty().trim()

    private fun targetName(): String =
        getSharedPreferences(MainActivity.PREFS_NAME, MODE_PRIVATE)
            .getString(MainActivity.KEY_DEVICE_NAME, "").orEmpty().trim()

    private fun isTarget(device: AudioDeviceInfo?): Boolean {
        if (device == null) return false
        val addr = targetAddress()
        if (addr.isNotEmpty() && device.address == addr) return true
        val name = targetName()
        return name.isNotEmpty() &&
            device.productName?.toString()?.equals(name, ignoreCase = true) == true
    }

    private fun findTargetDevice(): AudioDeviceInfo? {
        if (Build.VERSION.SDK_INT < 31) return null
        return audioManager.availableCommunicationDevices.firstOrNull {
            isBluetoothType(it.type) && isTarget(it)
        }
    }

    private fun isBluetoothType(type: Int): Boolean =
        type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
            (Build.VERSION.SDK_INT >= 33 && type == AudioDeviceInfo.TYPE_BLE_HEADSET)

    // ---- notification ------------------------------------------------------

    private fun buildNotification(text: String): Notification {
        val channelId = "call_audio_router_channel"
        if (Build.VERSION.SDK_INT >= 26) {
            val manager = getSystemService(NotificationManager::class.java)
            if (manager.getNotificationChannel(channelId) == null) {
                manager.createNotificationChannel(
                    NotificationChannel(channelId, "Call Audio Router", NotificationManager.IMPORTANCE_LOW)
                )
            }
        }
        return NotificationCompat.Builder(this, channelId)
            .setContentTitle("Call Audio Router")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_call)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildNotification(text))
    }

    companion object {
        private const val NOTIFICATION_ID = 42
    }
}
