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
    }

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        Log.i(TAG, "Received boot broadcast: $action")
        if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_LOCKED_BOOT_COMPLETED) {
            val appCtx = context.applicationContext
            launchMain(appCtx, "immediate")

            // Stock Aurora Launcher often finishes loading 5-12s after BOOT_COMPLETED and steals focus.
            // Keep receiver alive briefly via goAsync() and re-bring SimpleTV to front cleanly.
            val pending = goAsync()
            val handler = Handler(Looper.getMainLooper())
            val delays = longArrayOf(3500L, 7500L)
            delays.forEachIndexed { idx, delayMs ->
                handler.postDelayed({
                    if (!TvHomeGuardService.isMainForeground) {
                        launchMain(appCtx, "delayed_${delayMs}ms")
                    }
                    if (idx == delays.lastIndex) {
                        try {
                            pending.finish()
                        } catch (_: Throwable) {
                        }
                    }
                }, delayMs)
            }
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
