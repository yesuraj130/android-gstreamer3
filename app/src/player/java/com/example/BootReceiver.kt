package com.example

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.atomic.AtomicLong

class BootReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "GStreamerPlayerBoot"
        const val EXTRA_FROM_BOOT = "extra_from_boot"
        private const val DUPLICATE_WINDOW_MS = 15_000L
        private val lastLaunchElapsedMs = AtomicLong(0L)
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val isBootAction = action == Intent.ACTION_BOOT_COMPLETED ||
            action == "android.intent.action.QUICKBOOT_POWERON" ||
            action == "com.htc.intent.action.QUICKBOOT_POWERON"
        if (!isBootAction) return

        try {
            val prefs = context.getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)
            if (!prefs.getBoolean(MainActivity.KEY_AUTO_START_ON_BOOT, false)) {
                return
            }

            // Guard against TVs firing both BOOT_COMPLETED and QUICKBOOT_POWERON on the same cold boot
            val now = SystemClock.elapsedRealtime()
            val prev = lastLaunchElapsedMs.get()
            if (prev > 0L && (now - prev) < DUPLICATE_WINDOW_MS) {
                return
            }
            if (!lastLaunchElapsedMs.compareAndSet(prev, now)) {
                return
            }

            Log.i(TAG, "Auto-starting Gstreamer Player on boot ($action)")
            val launchIntent = Intent(context, MainActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP
                )
                putExtra(EXTRA_FROM_BOOT, true)
            }
            context.startActivity(launchIntent)
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to auto-start on boot: ${t.message}", t)
        }
    }
}
