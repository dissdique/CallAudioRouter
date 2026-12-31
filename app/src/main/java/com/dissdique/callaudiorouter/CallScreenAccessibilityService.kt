package com.dissdique.callaudiorouter

import android.accessibilityservice.AccessibilityService
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Does by itself what you do by hand: on the phone's call screen, when the audio
 * button says the wrong device (e.g. "Elantra"), tap it and pick your chosen device.
 * Only active during a call and only watches the dialer app.
 */
class CallScreenAccessibilityService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    private var lastStep = 0L
    private var pickerOpenedAt = 0L
    private var attempts = 0
    private var lastIdleLog = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        RouteHelper.log("auto-tap helper is on")
    }

    override fun onInterrupt() {}

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val prefs = getSharedPreferences(MainActivity.PREFS_NAME, MODE_PRIVATE)
        if (!prefs.getBoolean(MainActivity.KEY_ENABLED, false)) return
        val targetName = prefs.getString(MainActivity.KEY_DEVICE_NAME, "").orEmpty().trim()
        val targetAddr = prefs.getString(MainActivity.KEY_DEVICE_ADDRESS, "").orEmpty().trim()
        if (targetName.isEmpty()) return

        val am = getSystemService(AudioManager::class.java)
        val inCall = am.mode == AudioManager.MODE_IN_CALL || am.mode == AudioManager.MODE_IN_COMMUNICATION
        if (!inCall) {
            attempts = 0
            pickerOpenedAt = 0L
            return
        }

        val actual = RouteHelper.actualDevice(am)
        val onTarget = actual != null &&
            ((targetAddr.isNotEmpty() && actual.address == targetAddr) ||
                RouteHelper.nameOf(actual).equals(targetName, ignoreCase = true))
        if (onTarget) {
            attempts = 0
            pickerOpenedAt = 0L
            return
        }

        val now = SystemClock.uptimeMillis()
        if (now - lastStep < 700L) return
        val root = rootInActiveWindow ?: return

        // Step 2: the device picker is open -> tap your device.
        val targetNode = findClickable(root, targetName) ?: findClickable(root, shortName(targetName))
        if (targetNode != null && pickerOpenedAt > 0L) {
            lastStep = now
            pickerOpenedAt = 0L
            val ok = targetNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            RouteHelper.log("auto-tap: picked $targetName (click=$ok)")
            handler.postDelayed({
                RouteHelper.log("auto-tap result: audio now on ${RouteHelper.nameOf(RouteHelper.actualDevice(am))}")
            }, 1500L)
            return
        }

        // Step 1: open the audio picker by tapping the audio button (it shows the wrong device's name).
        if (attempts >= 4) {
            if (now - lastIdleLog > 15_000L) {
                lastIdleLog = now
                RouteHelper.log("auto-tap: gave up after $attempts tries this call")
            }
            return
        }
        if (now - pickerOpenedAt < 3000L && pickerOpenedAt > 0L) return

        // Only act on the real in-call screen.
        if (findNode(root, "Mute") == null && findNode(root, "Keypad") == null) return

        val wrongName = RouteHelper.nameOf(actual)
        val button = findClickable(root, wrongName) ?: findClickable(root, "Bluetooth")
        if (button == null) {
            if (now - lastIdleLog > 15_000L) {
                lastIdleLog = now
                RouteHelper.log("auto-tap: can't find the audio button (looked for \"$wrongName\")")
            }
            return
        }
        lastStep = now
        pickerOpenedAt = now
        attempts++
        val ok = button.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        RouteHelper.log("auto-tap: opened audio picker (try $attempts, click=$ok)")
    }

    private fun shortName(name: String): String =
        name.split(" ").filter { it.isNotBlank() }.take(2).joinToString(" ")

    private fun matches(n: AccessibilityNodeInfo, q: String): Boolean {
        if (q.isBlank()) return false
        return n.text?.toString()?.contains(q, ignoreCase = true) == true ||
            n.contentDescription?.toString()?.contains(q, ignoreCase = true) == true
    }

    private fun findNode(n: AccessibilityNodeInfo?, q: String, depth: Int = 0): AccessibilityNodeInfo? {
        if (n == null || depth > 40) return null
        if (matches(n, q)) return n
        for (i in 0 until n.childCount) {
            findNode(n.getChild(i), q, depth + 1)?.let { return it }
        }
        return null
    }

    private fun findClickable(root: AccessibilityNodeInfo, q: String): AccessibilityNodeInfo? {
        var n: AccessibilityNodeInfo? = findNode(root, q) ?: return null
        var hops = 0
        while (n != null && !n.isClickable && hops < 6) {
            n = n.parent
            hops++
        }
        return if (n != null && n.isClickable) n else null
    }
}
