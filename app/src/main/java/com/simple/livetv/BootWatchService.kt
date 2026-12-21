package com.simple.livetv

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.util.Log

/**
 * Official Android NotificationListenerService used to ensure reliable:
 * 1) Cold-boot auto-launch on Skyworth/Aurora & Hisense VIDAA firmware.
 * 2) STR (Suspend-To-RAM) standby power-on auto-launch on Hisense VIDAA TVs,
 *    which emit ACTION_PANEL_ON / ACTION_SCREEN_ON rather than BOOT_COMPLETED on remote power-on.
 */
class BootWatchService : NotificationListenerService() {

    companion object {
        private const val TAG = "SimpleTV.BootWatch"
        private const val ACTION_HISENSE_PANEL_ON = "android.intent.action.ACTION_PANEL_ON"
        private const val ACTION_HISENSE_WOW_WAKEUP = "com.hisense.wow_wakeup.start"
        private const val ACTION_HISENSE_PREPARE_SHUTDOWN = "android.intent.action.ACTION_PREPARE_SHUTDOWN"
        private const val ACTION_HISENSE_SCREEN_SHUTDOWN = "com.jamdeo.intent.SCREEN_SHUTDOWN"

        @Volatile
        var autoLaunchTriggeredThisBoot: Boolean = false

        @Volatile
        private var lastStandbyWakeMs: Long = 0L

        @Volatile
        private var sawStandbyOff: Boolean = false

        fun triggerBootLaunchIfNeeded(context: Context, source: String) {
            // Only auto-launch during the initial 3 minutes after cold boot
            val uptimeMs = SystemClock.elapsedRealtime()
            if (uptimeMs > 180_000L) {
                Log.i(TAG, "Skip boot auto-launch ($source): uptime=${uptimeMs}ms (>180s)")
                return
            }
            if (autoLaunchTriggeredThisBoot) {
                Log.i(TAG, "Skip boot auto-launch ($source): already triggered this boot")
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

        fun triggerStandbyWakeLaunch(context: Context, source: String) {
            val now = SystemClock.elapsedRealtime()
            // Debounce duplicate SCREEN_ON + ACTION_PANEL_ON bursts within 8 seconds
            if (now - lastStandbyWakeMs < 8000L) {
                Log.i(TAG, "Skip duplicate standby wake ($source): delta=${now - lastStandbyWakeMs}ms")
                return
            }
            lastStandbyWakeMs = now
            sawStandbyOff = false
            // Reset temporary stock-home pause on every fresh TV power-on
            TvHomeGuardService.pausedUntilReboot = false

            val appCtx = context.applicationContext
            val handler = Handler(Looper.getMainLooper())
            Log.i(TAG, "STR/Standby wake detected ($source); launching SimpleTV")
            // Launch shortly after panel wakes and re-assert if Hisense launcher grabs focus
            for (delayMs in longArrayOf(600L, 3500L, 8500L, 14500L)) {
                handler.postDelayed({
                    if (!TvHomeGuardService.isMainForeground && !TvHomeGuardService.pausedUntilReboot) {
                        launchMain(appCtx, "${source}_${delayMs}ms")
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

    private var wakeReceiverRegistered = false

    private val wakeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val action = intent.action ?: return
            Log.i(TAG, "Received power/panel broadcast: $action (sawStandbyOff=$sawStandbyOff)")
            when (action) {
                Intent.ACTION_SCREEN_OFF,
                ACTION_HISENSE_PREPARE_SHUTDOWN,
                ACTION_HISENSE_SCREEN_SHUTDOWN -> {
                    sawStandbyOff = true
                }
                ACTION_HISENSE_PANEL_ON,
                ACTION_HISENSE_WOW_WAKEUP -> {
                    triggerStandbyWakeLaunch(applicationContext, "panel_on")
                }
                Intent.ACTION_SCREEN_ON -> {
                    // Only trigger on SCREEN_ON if TV actually went to standby/off first
                    if (sawStandbyOff) {
                        triggerStandbyWakeLaunch(applicationContext, "screen_on")
                    }
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        registerWakeReceiver()
    }

    override fun onDestroy() {
        unregisterWakeReceiver()
        super.onDestroy()
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        registerWakeReceiver()
        Log.i(TAG, "NotificationListener connected (uptime=${SystemClock.elapsedRealtime()}ms)")
        triggerBootLaunchIfNeeded(applicationContext, "notif_listener")
    }

    private fun registerWakeReceiver() {
        if (wakeReceiverRegistered) return
        try {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(ACTION_HISENSE_PANEL_ON)
                addAction(ACTION_HISENSE_WOW_WAKEUP)
                addAction(ACTION_HISENSE_PREPARE_SHUTDOWN)
                addAction(ACTION_HISENSE_SCREEN_SHUTDOWN)
            }
            registerReceiver(wakeReceiver, filter)
            wakeReceiverRegistered = true
            Log.i(TAG, "Registered STR/standby wake receiver")
        } catch (e: Throwable) {
            Log.w(TAG, "Failed to register wake receiver", e)
        }
    }

    private fun unregisterWakeReceiver() {
        if (!wakeReceiverRegistered) return
        try {
            unregisterReceiver(wakeReceiver)
        } catch (_: Throwable) {
        }
        wakeReceiverRegistered = false
    }
}
