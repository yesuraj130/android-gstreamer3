package com.example

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

class BootReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "GStreamerPlayerBoot"
        const val EXTRA_FROM_BOOT = "extra_from_boot"
        private const val DUPLICATE_WINDOW_MS = 15_000L
        private const val OVERLAY_LAUNCH_DELAY_MS = 150L
        private const val OVERLAY_REMOVE_DELAY_MS = 450L
        private val lastLaunchElapsedMs = AtomicLong(0L)
    }

    private fun saveBootStatus(context: Context, status: String) {
        try {
            val stamp = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
            context.getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(MainActivity.KEY_LAST_BOOT_STATUS, "Last boot $stamp: $status")
                .commit()
        } catch (_: Throwable) {
        }
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val isBootAction = action == Intent.ACTION_BOOT_COMPLETED ||
            action == "android.intent.action.QUICKBOOT_POWERON" ||
            action == "com.htc.intent.action.QUICKBOOT_POWERON"
        if (!isBootAction) return

        val appCtx = context.applicationContext
        try {
            val prefs = appCtx.getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)
            if (!prefs.getBoolean(MainActivity.KEY_AUTO_START_ON_BOOT, false)) {
                Log.i(TAG, "Auto-start skipped: disabled ($action)")
                saveBootStatus(appCtx, "skipped (toggle off)")
                return
            }

            // Guard against TVs firing both BOOT_COMPLETED and QUICKBOOT_POWERON on the same cold boot
            val now = SystemClock.elapsedRealtime()
            val prev = lastLaunchElapsedMs.get()
            if (prev > 0L && (now - prev) < DUPLICATE_WINDOW_MS) {
                Log.i(TAG, "Auto-start skipped: duplicate ($action)")
                return
            }
            if (!lastLaunchElapsedMs.compareAndSet(prev, now)) {
                return
            }

            val launchIntent = Intent(appCtx, MainActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP
                )
                putExtra(EXTRA_FROM_BOOT, true)
            }

            Log.i(TAG, "Auto-starting Gstreamer Player on boot ($action)")

            // On Android 10+, briefly attaching a visible 1x1 TYPE_APPLICATION_OVERLAY window satisfies
            // visible-window BAL checks (needed on Android 14/15+ and helpful on stricter OEM Android 10-13 ROMs).
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && Settings.canDrawOverlays(appCtx)) {
                launchWithBriefOverlay(appCtx, launchIntent)
            } else {
                appCtx.startActivity(launchIntent)
                val note = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !Settings.canDrawOverlays(appCtx)) {
                    "sent (no overlay perm)"
                } else {
                    "launched"
                }
                saveBootStatus(appCtx, note)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to auto-start on boot: ${t.message}", t)
            saveBootStatus(appCtx, "error (${t.javaClass.simpleName})")
        }
    }

    private fun launchWithBriefOverlay(appCtx: Context, launchIntent: Intent) {
        val pendingResult = goAsync()
        val mainHandler = Handler(Looper.getMainLooper())
        mainHandler.post {
            var wm: WindowManager? = null
            var overlayView: View? = null
            try {
                wm = appCtx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
                if (wm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    val view = View(appCtx).apply {
                        setBackgroundColor(Color.TRANSPARENT)
                    }
                    val params = WindowManager.LayoutParams(
                        1,
                        1,
                        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                        PixelFormat.TRANSLUCENT
                    ).apply {
                        gravity = Gravity.TOP or Gravity.START
                    }
                    wm.addView(view, params)
                    overlayView = view
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Brief overlay addView failed, falling back to direct startActivity: ${t.message}")
                overlayView = null
            }

            val finishAndCleanup = Runnable {
                try {
                    if (wm != null && overlayView != null) {
                        wm.removeViewImmediate(overlayView)
                    }
                } catch (_: Throwable) {
                } finally {
                    try {
                        pendingResult.finish()
                    } catch (_: Throwable) {
                    }
                }
            }

            val doLaunch = Runnable {
                try {
                    appCtx.startActivity(launchIntent)
                    saveBootStatus(appCtx, if (overlayView != null) "launched (overlay)" else "launched")
                } catch (t: Throwable) {
                    Log.e(TAG, "Overlay boot startActivity failed: ${t.message}", t)
                    saveBootStatus(appCtx, "error (${t.javaClass.simpleName})")
                }
                mainHandler.postDelayed(finishAndCleanup, OVERLAY_REMOVE_DELAY_MS)
            }

            if (overlayView != null) {
                mainHandler.postDelayed(doLaunch, OVERLAY_LAUNCH_DELAY_MS)
            } else {
                doLaunch.run()
            }
        }
    }
}
