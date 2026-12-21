package com.simple.livetv

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.util.Log

/**
 * Official Android NotificationListenerService used solely to ensure reliable
 * cold-boot auto-launch on Skyworth/Aurora firmware (which filters 3rd-party BOOT_COMPLETED
 * broadcasts and resets Accessibility services on reboot).
 */
class BootWatchService : NotificationListenerService() {

    companion object {
        private const val TAG = "SimpleTV.BootWatch"

        @Volatile
        var autoLaunchTriggeredThisBoot: Boolean = false

        fun triggerBootLaunchIfNeeded(context: Context, source: String) {
            // Only auto-launch during the initial 3 minutes after cold boot
            val uptimeMs = SystemClock.elapsedRealtime()
            if (uptimeMs > 180_000L) {
                Log.i(TAG, "Skip auto-launch ($source): uptime=${uptimeMs}ms (>180s)")
                return
            }
            if (autoLaunchTriggeredThisBoot) {
                Log.i(TAG, "Skip auto-launch ($source): already triggered this boot")
                return
            }
            autoLaunchTriggeredThisBoot = true
            val appCtx = context.applicationContext
            val handler = Handler(Looper.getMainLooper())

            // Launch immediately and re-assert at +5s, +11s, +18s, +25s so heavy stock TV launchers
            // (Aurora / Hisense JUUI) finishing late after cold boot cannot steal focus away from live TV.
            launchMain(appCtx, "${source}_0s")
            for (delayMs in longArrayOf(5000L, 11000L, 18000L, 25000L)) {
                handler.postDelayed({
                    if (!TvHomeGuardService.isMainForeground && !TvHomeGuardService.pausedUntilReboot) {
                        launchMain(appCtx, "${source}_${delayMs / 1000}s")
                    }
                }, delayMs)
            }
        }

        private fun launchMain(context: Context, tag: String) {
            try {
                val intent = Intent(context, MainActivity::class.java).apply {
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP or
                            Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                            Intent.FLAG_ACTIVITY_NO_ANIMATION
                    )
                }
                context.startActivity(intent)
                Log.i(TAG, "Auto-launched MainActivity ($tag)")
            } catch (e: Throwable) {
                Log.w(TAG, "Failed to auto-launch MainActivity ($tag)", e)
            }
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        Log.i(TAG, "NotificationListener connected (uptime=${SystemClock.elapsedRealtime()}ms)")
        triggerBootLaunchIfNeeded(applicationContext, "notif_listener")
    }
}
