package com.simple.livetv

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent

class TvHomeGuardService : AccessibilityService() {

    companion object {
        private const val TAG = "SimpleTV.Guard"

        @Volatile
        var isMainForeground: Boolean = false

        @Volatile
        var pausedUntilReboot: Boolean = false

        private val blockedLaunchers = setOf(
            "com.ktcp.launcher",
            "com.xiaopaitech.plauncher"
        )
    }

    private var lastLaunchMs = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        try {
            serviceInfo = serviceInfo?.apply {
                eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                feedbackType = android.accessibilityservice.AccessibilityServiceInfo.FEEDBACK_GENERIC
                flags = flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
                notificationTimeout = 50
            }
        } catch (_: Throwable) {
        }
        Log.i(TAG, "HomeGuard AccessibilityService connected (flags=${serviceInfo?.flags})")
        if (!pausedUntilReboot && !isMainForeground) {
            launchSimpleTv("service_connected")
        }
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (pausedUntilReboot) return false
        if (event.keyCode == KeyEvent.KEYCODE_HOME) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                Log.i(TAG, "Intercepted KEYCODE_HOME (isMainForeground=$isMainForeground)")
                if (!isMainForeground) {
                    launchSimpleTv("home_key")
                }
            }
            // Always consume HOME key so stock Aurora Launcher never flashes
            return true
        }
        return false
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (pausedUntilReboot || event == null) return
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return

        val pkg = event.packageName?.toString() ?: return
        if (pkg in blockedLaunchers) {
            Log.i(TAG, "Stock launcher appeared ($pkg), pulling SimpleTV back to front")
            launchSimpleTv("window_guard:$pkg")
        }
    }

    override fun onInterrupt() {
        Log.i(TAG, "HomeGuard interrupted")
    }

    private fun launchSimpleTv(reason: String) {
        val now = System.currentTimeMillis()
        if (now - lastLaunchMs < 350L) return
        lastLaunchMs = now
        try {
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION
                )
            }
            startActivity(intent)
            Log.i(TAG, "Launched SimpleTV ($reason)")
        } catch (e: Throwable) {
            Log.w(TAG, "Failed to launch SimpleTV ($reason)", e)
        }
    }
}
