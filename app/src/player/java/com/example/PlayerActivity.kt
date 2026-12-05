package com.example

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import com.example.gstreamer.GStreamerBridge

class PlayerActivity : Activity() {

    companion object {
        const val EXTRA_PIPELINE = "extra_pipeline"
        private const val INITIAL_RETRY_DELAY_MS = 2_000L
        private const val MAX_RETRY_DELAY_MS = 15_000L
        private const val STABLE_PLAYING_RESET_MS = 3_000L
        private const val OVERLAY_AUTO_HIDE_MS = 4_000L
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    private var pipeline: String = ""
    private var surfaceReady = false
    private var isClosing = false

    private var currentState: String = "CONNECTING"
    private var reconnectScheduled = false
    private var currentRetryDelayMs = INITIAL_RETRY_DELAY_MS
    private var reconnectSecondsLeft = 0
    private var lastErrorShort: String? = null

    private lateinit var statusView: TextView
    private var baseStatusPadH = 0
    private var baseStatusPadV = 0

    private var consumedWakeKeyCode = -1
    private var consumedWakeTouch = false

    private val hideOverlayRunnable = Runnable {
        if (!isClosing && currentState == "PLAYING" && !reconnectScheduled) {
            statusView.visibility = View.GONE
        }
    }

    private val stablePlayingRunnable = Runnable {
        if (!isClosing && currentState == "PLAYING" && !reconnectScheduled) {
            currentRetryDelayMs = INITIAL_RETRY_DELAY_MS
            lastErrorShort = null
        }
    }

    private val reconnectTickRunnable = object : Runnable {
        override fun run() {
            if (isClosing || isFinishing || isDestroyed || !reconnectScheduled) return
            if (reconnectSecondsLeft > 0) {
                updateStatusBanner(
                    title = "RECONNECTING in ${reconnectSecondsLeft}s...",
                    detail = lastErrorShort,
                    color = Color.parseColor("#FFFFAB00"),
                    autoHide = false
                )
                reconnectSecondsLeft--
                mainHandler.postDelayed(this, 1_000L)
            } else {
                reconnectScheduled = false
                if (surfaceReady) {
                    launchPipeline(isRetry = true)
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        CrashGuard.install(this)

        try {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

            pipeline = intent?.getStringExtra(EXTRA_PIPELINE)
                ?.replace("\r", " ")
                ?.replace("\n", " ")
                ?.trim()
                .orEmpty()

            if (pipeline.isEmpty()) {
                CrashGuard.showErrorDialog(this, "Playback Error", "Pipeline is empty.") {
                    finish()
                }
                return
            }

            val density = resources.displayMetrics.density
            baseStatusPadH = (16 * density).toInt()
            baseStatusPadV = (10 * density).toInt()

            val root = FrameLayout(this).apply {
                setBackgroundColor(Color.BLACK)
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            }

            val surfaceView = SurfaceView(this).apply {
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
                holder.addCallback(object : SurfaceHolder.Callback {
                    override fun surfaceCreated(holder: SurfaceHolder) {
                        try {
                            surfaceReady = true
                            GStreamerBridge.setSurface(holder.surface)
                            if (!reconnectScheduled) {
                                launchPipeline(isRetry = false)
                            }
                        } catch (t: Throwable) {
                            CrashGuard.showErrorDialog(this@PlayerActivity, "Surface Error", t)
                        }
                    }

                    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                        try {
                            GStreamerBridge.setSurface(holder.surface)
                        } catch (t: Throwable) {
                            CrashGuard.showErrorDialog(this@PlayerActivity, "Surface Update Error", t)
                        }
                    }

                    override fun surfaceDestroyed(holder: SurfaceHolder) {
                        surfaceReady = false
                        cancelPendingTimers()
                        try {
                            GStreamerBridge.clearSurface()
                        } catch (_: Throwable) {
                        }
                    }
                })
            }

            statusView = TextView(this).apply {
                setBackgroundColor(Color.parseColor("#B3000000"))
                setTextColor(Color.WHITE)
                textSize = 16f
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                gravity = Gravity.CENTER_VERTICAL or Gravity.START
                setPadding(baseStatusPadH, baseStatusPadV, baseStatusPadH, baseStatusPadV)
                text = "CONNECTING..."
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP
                )
            }

            root.addView(surfaceView)
            root.addView(statusView)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                root.setOnApplyWindowInsetsListener { _, insets ->
                    val topCutout = insets.displayCutout?.safeInsetTop ?: 0
                    statusView.setPadding(
                        baseStatusPadH,
                        baseStatusPadV + topCutout,
                        baseStatusPadH,
                        baseStatusPadV
                    )
                    insets
                }
            }

            GStreamerBridge.onError = { errMsg ->
                mainHandler.post {
                    scheduleReconnect(errMsg)
                }
            }

            GStreamerBridge.onEos = {
                mainHandler.post {
                    scheduleReconnect("Stream ended (EOS)")
                }
            }

            GStreamerBridge.onStateChanged = { stateName ->
                mainHandler.post {
                    handleStateChanged(stateName)
                }
            }

            setContentView(root)
            enableFullScreenOverNotch()
        } catch (t: Throwable) {
            CrashGuard.showErrorDialog(this, "Player Startup Error", t) {
                finish()
            }
        }
    }

    private fun launchPipeline(isRetry: Boolean) {
        if (isClosing || isFinishing || isDestroyed) return
        currentState = if (isRetry) "RECONNECTING" else "CONNECTING"
        updateStatusBanner(
            title = if (isRetry) "RECONNECTING..." else "CONNECTING...",
            detail = null,
            color = Color.parseColor("#FFFFD600"),
            autoHide = false
        )

        GStreamerBridge.startPipeline(this, pipeline) { err ->
            if (err != null) {
                mainHandler.post {
                    scheduleReconnect(err)
                }
            }
        }
    }

    private fun handleStateChanged(stateName: String) {
        if (isClosing || isFinishing || isDestroyed) return
        if (reconnectScheduled) return

        currentState = stateName
        when (stateName) {
            "PLAYING" -> {
                mainHandler.removeCallbacks(stablePlayingRunnable)
                mainHandler.postDelayed(stablePlayingRunnable, STABLE_PLAYING_RESET_MS)
                updateStatusBanner(
                    title = "PLAYING",
                    detail = null,
                    color = Color.parseColor("#FF69F0AE"),
                    autoHide = true
                )
            }
            "PAUSED" -> {
                mainHandler.removeCallbacks(stablePlayingRunnable)
                updateStatusBanner(
                    title = "PAUSED",
                    detail = null,
                    color = Color.parseColor("#FFFFD600"),
                    autoHide = false
                )
            }
            "READY" -> {
                mainHandler.removeCallbacks(stablePlayingRunnable)
                updateStatusBanner(
                    title = "READY",
                    detail = null,
                    color = Color.WHITE,
                    autoHide = false
                )
            }
            else -> {
                mainHandler.removeCallbacks(stablePlayingRunnable)
                updateStatusBanner(
                    title = stateName,
                    detail = null,
                    color = Color.LTGRAY,
                    autoHide = false
                )
            }
        }
    }

    private fun scheduleReconnect(reason: String) {
        if (isClosing || isFinishing || isDestroyed) return
        if (reconnectScheduled) return

        reconnectScheduled = true
        currentState = "RECONNECTING"
        lastErrorShort = reason.replace("\r", " ").replace("\n", " ").trim()

        mainHandler.removeCallbacks(hideOverlayRunnable)
        mainHandler.removeCallbacks(stablePlayingRunnable)
        mainHandler.removeCallbacks(reconnectTickRunnable)

        try {
            GStreamerBridge.stopPipeline()
        } catch (_: Throwable) {
        }

        val delayMs = currentRetryDelayMs
        currentRetryDelayMs = (currentRetryDelayMs * 2L).coerceAtMost(MAX_RETRY_DELAY_MS)
        reconnectSecondsLeft = ((delayMs + 999L) / 1_000L).toInt().coerceAtLeast(1)

        mainHandler.post(reconnectTickRunnable)
    }

    private fun updateStatusBanner(
        title: String,
        detail: String?,
        color: Int,
        autoHide: Boolean
    ) {
        if (!::statusView.isInitialized) return
        statusView.setTextColor(color)
        statusView.text = if (detail.isNullOrBlank()) title else "$title\n$detail"
        statusView.visibility = View.VISIBLE

        mainHandler.removeCallbacks(hideOverlayRunnable)
        if (autoHide) {
            mainHandler.postDelayed(hideOverlayRunnable, OVERLAY_AUTO_HIDE_MS)
        }
    }

    private fun isOverlayVisible(): Boolean {
        return ::statusView.isInitialized && statusView.visibility == View.VISIBLE
    }

    private fun showOverlayOnUserInput() {
        if (!::statusView.isInitialized) return
        statusView.visibility = View.VISIBLE
        mainHandler.removeCallbacks(hideOverlayRunnable)
        if (currentState == "PLAYING" && !reconnectScheduled) {
            mainHandler.postDelayed(hideOverlayRunnable, OVERLAY_AUTO_HIDE_MS)
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            if (!isOverlayVisible()) {
                consumedWakeKeyCode = event.keyCode
                showOverlayOnUserInput()
                return true
            }
            if (event.keyCode == consumedWakeKeyCode && event.repeatCount > 0) {
                return true
            }
            if (currentState == "PLAYING" && !reconnectScheduled) {
                showOverlayOnUserInput()
            }
        } else if (event.action == KeyEvent.ACTION_UP && event.keyCode == consumedWakeKeyCode) {
            consumedWakeKeyCode = -1
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!isOverlayVisible()) {
                    consumedWakeTouch = true
                    showOverlayOnUserInput()
                    return true
                }
                if (currentState == "PLAYING" && !reconnectScheduled) {
                    showOverlayOnUserInput()
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (consumedWakeTouch) {
                    consumedWakeTouch = false
                    return true
                }
            }
            else -> {
                if (consumedWakeTouch) {
                    return true
                }
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (!isOverlayVisible()) {
            showOverlayOnUserInput()
            return
        }
        super.onBackPressed()
    }

    private fun cancelPendingTimers() {
        reconnectScheduled = false
        mainHandler.removeCallbacks(hideOverlayRunnable)
        mainHandler.removeCallbacks(stablePlayingRunnable)
        mainHandler.removeCallbacks(reconnectTickRunnable)
    }

    override fun onResume() {
        super.onResume()
        CrashGuard.setActiveActivity(this)
    }

    override fun onPause() {
        CrashGuard.setActiveActivity(null)
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            enableFullScreenOverNotch()
        }
    }

    @Suppress("DEPRECATION")
    private fun enableFullScreenOverNotch() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                window.attributes = window.attributes.apply {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                window.setDecorFitsSystemWindows(false)
                window.decorView.post {
                    try {
                        window.insetsController?.let { controller ->
                            controller.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                            controller.systemBarsBehavior =
                                WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                        }
                    } catch (_: Throwable) {
                    }
                }
            } else {
                window.decorView.systemUiVisibility = (
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        or View.SYSTEM_UI_FLAG_FULLSCREEN
                    )
            }
        } catch (_: Throwable) {
        }
    }

    override fun onDestroy() {
        isClosing = true
        cancelPendingTimers()
        GStreamerBridge.onError = null
        GStreamerBridge.onEos = null
        GStreamerBridge.onStateChanged = null
        try {
            GStreamerBridge.stopPipeline()
        } catch (_: Throwable) {
        }
        super.onDestroy()
    }
}
