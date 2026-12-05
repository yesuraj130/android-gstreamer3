package com.example

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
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
    const val EXTRA_CRASH_REPORT = "extra_crash_report"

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
