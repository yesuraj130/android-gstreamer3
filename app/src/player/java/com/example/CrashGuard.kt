package com.example

import android.app.Activity
import android.app.ActivityManager
import android.app.AlertDialog
import android.app.ApplicationExitInfo
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Looper
import android.os.Process
import android.util.Log
import android.widget.ScrollView
import android.widget.TextView
import java.io.PrintWriter
import java.io.StringWriter
import java.lang.ref.WeakReference
import kotlin.system.exitProcess

object CrashGuard {
    private const val TAG = "GStreamerPlayer"
    private const val PREFS_CRASH = "gst_player_crash"
    private const val KEY_LAST_CRASH = "last_crash_report"
    private const val KEY_PLAYER_SESSION_ACTIVE = "player_session_active"
    private const val KEY_PLAYER_SESSION_PID = "player_session_pid"
    private const val KEY_PLAYER_SESSION_SLOT = "player_session_slot"
    private const val KEY_PLAYER_SESSION_PIPELINE = "player_session_pipeline"
    private const val KEY_PLAYER_SESSION_ALT_PIPELINE = "player_session_alt_pipeline"
    private const val KEY_PLAYER_CRASH_RETRY_MS = "player_crash_retry_ms"
    private const val INITIAL_CRASH_RETRY_MS = 2_000L
    private const val MAX_CRASH_RETRY_MS = 15_000L
    const val EXTRA_CRASH_REPORT = "extra_crash_report"

    data class ActivePlayerSession(
        val slotIndex: Int,
        val pipeline: String,
        val altPipeline: String,
        val retryDelayMs: Long,
        val reason: String
    )

    @Volatile
    private var installed = false

    @Volatile
    private var activeActivityRef: WeakReference<Activity>? = null

    fun install(context: Context) {
        if (installed) return
        installed = true
        val appCtx = context.applicationContext
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()

        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            val report = formatThrowable("Uncaught exception on thread '${thread.name}'", throwable)
            Log.e(TAG, report)

            val isMainThread = Looper.getMainLooper().thread === thread
            val activity = activeActivityRef?.get()

            if (!isMainThread && activity != null && !activity.isFinishing && !activity.isDestroyed) {
                showErrorDialog(activity, "Unexpected Error", report)
                return@setDefaultUncaughtExceptionHandler
            }

            try {
                appCtx.getSharedPreferences(PREFS_CRASH, Context.MODE_PRIVATE)
                    .edit()
                    .putString(KEY_LAST_CRASH, report)
                    .commit()
            } catch (_: Throwable) {
            }

            try {
                val restartIntent = Intent(appCtx, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                    putExtra(EXTRA_CRASH_REPORT, report)
                }
                appCtx.startActivity(restartIntent)
                Process.killProcess(Process.myPid())
                exitProcess(2)
            } catch (_: Throwable) {
                previousHandler?.uncaughtException(thread, throwable)
            }
        }
    }

    fun setActiveActivity(activity: Activity?) {
        activeActivityRef = if (activity != null) WeakReference(activity) else null
    }

    fun consumePendingCrash(activity: Activity): Boolean {
        val fromIntent = activity.intent?.getStringExtra(EXTRA_CRASH_REPORT)
        if (!fromIntent.isNullOrBlank()) {
            activity.intent?.removeExtra(EXTRA_CRASH_REPORT)
        }

        val prefs = activity.getSharedPreferences(PREFS_CRASH, Context.MODE_PRIVATE)
        val fromPrefs = prefs.getString(KEY_LAST_CRASH, null)
        if (!fromPrefs.isNullOrBlank()) {
            prefs.edit().remove(KEY_LAST_CRASH).apply()
        }

        val report = fromIntent?.takeIf { it.isNotBlank() } ?: fromPrefs?.takeIf { it.isNotBlank() }
        if (report != null) {
            showErrorDialog(activity, "App Error", report)
            return true
        }
        return false
    }

    fun markPlayerSessionActive(
        context: Context,
        slotIndex: Int,
        pipeline: String,
        altPipeline: String
    ) {
        try {
            context.applicationContext
                .getSharedPreferences(PREFS_CRASH, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_PLAYER_SESSION_ACTIVE, true)
                .putInt(KEY_PLAYER_SESSION_PID, Process.myPid())
                .putInt(KEY_PLAYER_SESSION_SLOT, slotIndex)
                .putString(KEY_PLAYER_SESSION_PIPELINE, pipeline)
                .putString(KEY_PLAYER_SESSION_ALT_PIPELINE, altPipeline)
                .commit()
        } catch (_: Throwable) {
        }
    }

    fun resetPlayerCrashBackoff(context: Context) {
        try {
            context.applicationContext
                .getSharedPreferences(PREFS_CRASH, Context.MODE_PRIVATE)
                .edit()
                .putLong(KEY_PLAYER_CRASH_RETRY_MS, INITIAL_CRASH_RETRY_MS)
                .apply()
        } catch (_: Throwable) {
        }
    }

    fun clearPlayerSessionActive(context: Context) {
        try {
            context.applicationContext
                .getSharedPreferences(PREFS_CRASH, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_PLAYER_SESSION_ACTIVE, false)
                .putInt(KEY_PLAYER_SESSION_PID, 0)
                .putLong(KEY_PLAYER_CRASH_RETRY_MS, INITIAL_CRASH_RETRY_MS)
                .commit()
        } catch (_: Throwable) {
        }
    }

    fun consumeUnexpectedPlayerCrash(
        context: Context,
        savedInstanceStatePresent: Boolean
    ): ActivePlayerSession? {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_CRASH, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_PLAYER_SESSION_ACTIVE, false)) {
            return null
        }

        val savedPid = prefs.getInt(KEY_PLAYER_SESSION_PID, 0)
        val currentPid = Process.myPid()
        if (savedPid == 0 || savedPid == currentPid) {
            clearPlayerSessionActive(context)
            return null
        }

        val slotIndex = prefs.getInt(KEY_PLAYER_SESSION_SLOT, 0).coerceAtLeast(0)
        val pipeline = prefs.getString(KEY_PLAYER_SESSION_PIPELINE, null)?.trim().orEmpty()
        val altPipeline = prefs.getString(KEY_PLAYER_SESSION_ALT_PIPELINE, null)?.trim().orEmpty()
        if (pipeline.isEmpty()) {
            clearPlayerSessionActive(context)
            return null
        }

        var crashReason: String? = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                val exitInfos = am?.getHistoricalProcessExitReasons(context.packageName, savedPid, 1)
                val info = exitInfos?.firstOrNull { it.pid == savedPid } ?: exitInfos?.firstOrNull()
                if (info != null && info.pid == savedPid) {
                    when (info.reason) {
                        ApplicationExitInfo.REASON_USER_REQUESTED,
                        ApplicationExitInfo.REASON_USER_STOPPED,
                        ApplicationExitInfo.REASON_EXIT_SELF,
                        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> {
                            clearPlayerSessionActive(context)
                            return null
                        }
                        ApplicationExitInfo.REASON_CRASH_NATIVE -> {
                            val desc = info.description?.trim().takeIf { !it.isNullOrEmpty() } ?: "SIGSEGV/SIGABRT"
                            crashReason = "Native crash ($desc)"
                        }
                        ApplicationExitInfo.REASON_CRASH -> {
                            val desc = info.description?.trim().takeIf { !it.isNullOrEmpty() } ?: "unexpected error"
                            crashReason = "Player error ($desc)"
                        }
                        ApplicationExitInfo.REASON_ANR -> crashReason = "Player unresponsive (ANR)"
                        ApplicationExitInfo.REASON_SIGNALED -> {
                            val desc = info.description?.trim().takeIf { !it.isNullOrEmpty() } ?: "process killed"
                            crashReason = "Process killed ($desc)"
                        }
                        else -> {
                            if (!savedInstanceStatePresent) {
                                clearPlayerSessionActive(context)
                                return null
                            }
                            crashReason = "Player exited unexpectedly (code ${info.reason})"
                        }
                    }
                }
            } catch (_: Throwable) {
            }
        }

        if (crashReason == null) {
            if (!savedInstanceStatePresent) {
                // On Android < 11 without restored activity state, treat as cold launch rather than in-session crash
                prefs.edit().putBoolean(KEY_PLAYER_SESSION_ACTIVE, false).apply()
                return null
            }
            crashReason = "Player stopped unexpectedly"
        }

        val currentDelayMs = prefs.getLong(KEY_PLAYER_CRASH_RETRY_MS, INITIAL_CRASH_RETRY_MS)
            .coerceIn(INITIAL_CRASH_RETRY_MS, MAX_CRASH_RETRY_MS)
        val nextDelayMs = (currentDelayMs * 2L).coerceAtMost(MAX_CRASH_RETRY_MS)
        prefs.edit()
            .putBoolean(KEY_PLAYER_SESSION_ACTIVE, false)
            .putLong(KEY_PLAYER_CRASH_RETRY_MS, nextDelayMs)
            .commit()

        return ActivePlayerSession(
            slotIndex = slotIndex,
            pipeline = pipeline,
            altPipeline = altPipeline,
            retryDelayMs = currentDelayMs,
            reason = crashReason
        )
    }

    fun showErrorDialog(
        activity: Activity,
        title: String,
        throwable: Throwable,
        onDismiss: (() -> Unit)? = null
    ) {
        showErrorDialog(activity, title, formatThrowable(title, throwable), onDismiss)
    }

    fun showErrorDialog(
        activity: Activity,
        title: String,
        message: String,
        onDismiss: (() -> Unit)? = null
    ) {
        activity.runOnUiThread {
            if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
            try {
                val pad = (16 * activity.resources.displayMetrics.density).toInt()
                val textView = TextView(activity).apply {
                    text = message
                    setPadding(pad, pad, pad, pad)
                    setTextIsSelectable(true)
                }
                val scrollView = ScrollView(activity).apply {
                    addView(textView)
                }
                AlertDialog.Builder(activity)
                    .setTitle(title)
                    .setView(scrollView)
                    .setPositiveButton("OK") { dialog, _ ->
                        dialog.dismiss()
                        onDismiss?.invoke()
                    }
                    .setOnCancelListener {
                        onDismiss?.invoke()
                    }
                    .show()
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to show error dialog: ${t.message}", t)
            }
        }
    }

    fun formatThrowable(header: String, throwable: Throwable): String {
        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))
        return "$header\n\n${throwable.javaClass.name}: ${throwable.message ?: "(no message)"}\n\n$sw"
    }
}
