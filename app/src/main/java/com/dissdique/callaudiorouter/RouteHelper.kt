package com.dissdique.callaudiorouter

import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/** Small shared helpers: what device is REALLY carrying call audio, plus an on-screen log. */
object RouteHelper {

    /**
     * The device Android is actually sending voice-call audio to right now.
     * (communicationDevice only says what an app asked for, which can be stale
     * when the car or phone call UI changed the route behind our back.)
     */
    fun actualDevice(am: AudioManager): AudioDeviceInfo? {
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
                val list = am.getAudioDevicesForAttributes(attrs)
                if (list.isNotEmpty()) return list.first()
            } catch (_: Exception) {
            }
        }
        return if (Build.VERSION.SDK_INT >= 31) {
            try { am.communicationDevice } catch (_: Exception) { null }
        } else null
    }

    fun typeLabel(type: Int): String = when (type) {
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_BLE_HEADSET -> "Bluetooth"
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "Phone earpiece"
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "Phone speaker"
        AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "Wired headset"
        else -> "Other"
    }

    fun nameOf(d: AudioDeviceInfo?): String =
        if (d == null) "none" else d.productName?.toString().orEmpty().ifEmpty { typeLabel(d.type) }

    // ---- tiny in-memory log shown on the main screen ----
    private val lines = ArrayDeque<String>()
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    @Synchronized
    fun log(msg: String) {
        lines.addFirst("${fmt.format(Date())}  $msg")
        while (lines.size > 14) lines.removeLast()
    }

    @Synchronized
    fun logText(): String = if (lines.isEmpty()) "(no events yet)" else lines.joinToString("\n")
}
