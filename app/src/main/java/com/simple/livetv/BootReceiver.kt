package com.simple.livetv

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log

class BootReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "SimpleTV.Boot"
        const val ACTION_HISENSE_PANEL_ON = "android.intent.action.ACTION_PANEL_ON"
        const val ACTION_HISENSE_WOW_WAKEUP = "com.hisense.wow_wakeup.start"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        Log.i(TAG, "Received boot/wake broadcast: $action")
        val appCtx = context.applicationContext
        if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_LOCKED_BOOT_COMPLETED) {
            launchMain(appCtx, "boot_immediate")

            // Stock launchers often finish loading 5-18s after BOOT_COMPLETED and steal focus.
            val pending = goAsync()
            val handler = Handler(Looper.getMainLooper())
            val delays = longArrayOf(3500L, 8500L)
            delays.forEachIndexed { idx, delayMs ->
                handler.postDelayed({
                    if (!TvHomeGuardService.isMainForeground && !TvHomeGuardService.pausedUntilReboot) {
                        launchMain(appCtx, "boot_delayed_${delayMs}ms")
                    }
                    if (idx == delays.lastIndex) {
                        try {
                            pending.finish()
                        } catch (_: Throwable) {
                        }
                    }
                }, delayMs)
            }
        } else if (action == ACTION_HISENSE_PANEL_ON || action == ACTION_HISENSE_WOW_WAKEUP) {
            // Hisense VIDAA STR standby wake: does NOT emit BOOT_COMPLETED, emits ACTION_PANEL_ON instead!
            BootWatchService.triggerStandbyWakeLaunch(appCtx, "receiver_$action")
        }
    }

    private fun launchMain(context: Context, tag: String) {
        val launchIntent = Intent(context, MainActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                    Intent.FLAG_ACTIVITY_NO_ANIMATION
            )
        }
        try {
            context.startActivity(launchIntent)
            Log.i(TAG, "Started MainActivity ($tag)")
        } catch (e: Throwable) {
            Log.w(TAG, "Failed to start MainActivity ($tag)", e)
        }
    }
}
