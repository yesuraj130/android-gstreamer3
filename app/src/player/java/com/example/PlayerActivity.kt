package com.example

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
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
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.example.gstreamer.GStreamerBridge
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import kotlin.math.abs

class PlayerActivity : Activity() {

    companion object {
        const val EXTRA_PIPELINE = "extra_pipeline"
        private const val INITIAL_RETRY_DELAY_MS = 2_000L
        private const val MAX_RETRY_DELAY_MS = 15_000L
        private const val STABLE_PLAYING_RESET_MS = 3_000L
        private const val OVERLAY_AUTO_HIDE_MS = 4_000L
        private const val MAX_LOG_LINES = 400
        private const val TRAY_ANIM_MS = 220L
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private val logLines = ArrayDeque<String>(MAX_LOG_LINES + 1)

    private var sessionId: Long = 0L
    private var pipeline: String = ""
    private var surfaceReady = false
    private var isClosing = false

    private var currentState: String = "CONNECTING"
    private var statusTitle: String = "CONNECTING..."
    private var statusColor: Int = Color.parseColor("#FFFFD600")
    private var lastErrorShort: String? = null

    private var hasVideoFrame = false
    private var userTrayExpanded = false
    private var overlayVisible = true

    private var reconnectScheduled = false
    private var currentRetryDelayMs = INITIAL_RETRY_DELAY_MS
    private var reconnectSecondsLeft = 0

    private lateinit var rootLayout: FrameLayout
    private lateinit var trayContainer: LinearLayout
    private lateinit var statusHeader: LinearLayout
    private lateinit var statusTitleView: TextView
    private lateinit var statusDetailView: TextView
    private lateinit var logScrollView: ScrollView
    private lateinit var logTextView: TextView
    private lateinit var dragHandleContainer: FrameLayout

    private var baseHeaderPadH = 0
    private var baseHeaderPadV = 0
    private var topCutoutInset = 0
    private var topPullZonePx = 0
    private var touchSlop = 24
    private var dpadScrollStepPx = 180

    private var consumedWakeKeyCode = -1
    private var consumedWakeTouch = false

    // Notification-tray slide gesture state
    private enum class DragMode { NONE, PULL_DOWN, PULL_UP }
    private var dragMode = DragMode.NONE
    private var dragStartX = 0f
    private var dragStartY = 0f
    private var dragActive = false
    private var velocityTracker: VelocityTracker? = null

    private val hideOverlayRunnable = Runnable {
        if (!isClosing && hasVideoFrame && currentState == "PLAYING" && !reconnectScheduled && !userTrayExpanded) {
            overlayVisible = false
            trayContainer.visibility = View.GONE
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
                statusTitle = "RECONNECTING in ${reconnectSecondsLeft}s..."
                statusColor = Color.parseColor("#FFFFAB00")
                overlayVisible = true
                refreshTrayUi(autoHideIfPlaying = false)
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
            baseHeaderPadH = (16 * density).toInt()
            baseHeaderPadV = (10 * density).toInt()
            topPullZonePx = (96 * density).toInt()
            dpadScrollStepPx = (160 * density).toInt()
            touchSlop = ViewConfiguration.get(this).scaledTouchSlop

            sessionId = GStreamerBridge.createSession(object : GStreamerBridge.SessionListener {
                override fun onLog(message: String, isError: Boolean) {
                    mainHandler.post {
                        if (!isClosing && !isFinishing && !isDestroyed) {
                            appendLogLine(message)
                        }
                    }
                }

                override fun onError(message: String) {
                    mainHandler.post {
                        scheduleReconnect(message)
                    }
                }

                override fun onStateChanged(stateName: String) {
                    mainHandler.post {
                        handleStateChanged(stateName)
                    }
                }

                override fun onEos() {
                    mainHandler.post {
                        scheduleReconnect("Stream ended (EOS)")
                    }
                }

                override fun onFirstFrame() {
                    mainHandler.post {
                        handleFirstFrameRendered()
                    }
                }
            })

            rootLayout = FrameLayout(this).apply {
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
                            GStreamerBridge.setSurface(sessionId, holder.surface)
                            if (!reconnectScheduled) {
                                launchPipeline(isRetry = false)
                            }
                        } catch (t: Throwable) {
                            CrashGuard.showErrorDialog(this@PlayerActivity, "Surface Error", t)
                        }
                    }

                    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                        try {
                            GStreamerBridge.setSurface(sessionId, holder.surface)
                        } catch (t: Throwable) {
                            CrashGuard.showErrorDialog(this@PlayerActivity, "Surface Update Error", t)
                        }
                    }

                    override fun surfaceDestroyed(holder: SurfaceHolder) {
                        surfaceReady = false
                        cancelPendingTimers()
                        try {
                            GStreamerBridge.clearSurface(sessionId)
                        } catch (_: Throwable) {
                        }
                    }
                })
            }

            // Build top status bar + full-height CMD log notification-style tray
            trayContainer = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.parseColor("#E60A0E12"))
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    Gravity.TOP
                )
            }

            statusHeader = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(baseHeaderPadH, baseHeaderPadV, baseHeaderPadH, (6 * density).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }

            statusTitleView = TextView(this).apply {
                setTextColor(statusColor)
                textSize = 16f
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                text = statusTitle
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }

            statusDetailView = TextView(this).apply {
                setTextColor(Color.parseColor("#FFFFCDD2"))
                textSize = 13f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                visibility = View.GONE
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = (2 * density).toInt()
                }
            }

            statusHeader.addView(statusTitleView)
            statusHeader.addView(statusDetailView)

            logTextView = TextView(this).apply {
                typeface = Typeface.MONOSPACE
                textSize = 12f
                setTextColor(Color.parseColor("#FFDCE4EC"))
                setLineSpacing(2f * density, 1.0f)
                setPadding(baseHeaderPadH, (6 * density).toInt(), baseHeaderPadH, (12 * density).toInt())
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }

            logScrollView = ScrollView(this).apply {
                isVerticalScrollBarEnabled = true
                isFillViewport = true
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    0,
                    1f
                )
                addView(logTextView)
            }

            val handlePill = View(this).apply {
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#88FFFFFF"))
                    cornerRadius = 3f * density
                }
                layoutParams = FrameLayout.LayoutParams(
                    (44 * density).toInt(),
                    (4 * density).toInt(),
                    Gravity.CENTER
                )
            }

            dragHandleContainer = FrameLayout(this).apply {
                val hPad = (6 * density).toInt()
                setPadding(0, hPad, 0, hPad)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                addView(handlePill)
            }

            trayContainer.addView(statusHeader)
            trayContainer.addView(logScrollView)
            trayContainer.addView(dragHandleContainer)

            rootLayout.addView(surfaceView)
            rootLayout.addView(trayContainer)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                rootLayout.setOnApplyWindowInsetsListener { _, insets ->
                    topCutoutInset = insets.displayCutout?.safeInsetTop ?: 0
                    statusHeader.setPadding(
                        baseHeaderPadH,
                        baseHeaderPadV + topCutoutInset,
                        baseHeaderPadH,
                        (6 * density).toInt()
                    )
                    insets
                }
            }

            setContentView(rootLayout)
            enableFullScreenOverNotch()
            refreshTrayUi(autoHideIfPlaying = false)
        } catch (t: Throwable) {
            CrashGuard.showErrorDialog(this, "Player Startup Error", t) {
                finish()
            }
        }
    }

    private fun isEffectivelyExpanded(): Boolean {
        return userTrayExpanded || !hasVideoFrame
    }

    private fun appendLogLine(line: String) {
        val clean = line.replace("\r", " ").replace("\n", " ").trim()
        if (clean.isEmpty()) return

        val wasAtBottom = !logScrollView.canScrollVertically(1)
        val stamped = "[${timeFormat.format(Date())}] $clean"
        if (logLines.size >= MAX_LOG_LINES) {
            logLines.removeFirst()
        }
        logLines.addLast(stamped)
        logTextView.text = logLines.joinToString("\n")

        if (wasAtBottom && logScrollView.visibility == View.VISIBLE) {
            logScrollView.post {
                logScrollView.fullScroll(View.FOCUS_DOWN)
            }
        }
    }

    private fun launchPipeline(isRetry: Boolean) {
        if (isClosing || isFinishing || isDestroyed) return
        currentState = if (isRetry) "RECONNECTING" else "CONNECTING"
        statusTitle = if (isRetry) "RECONNECTING..." else "CONNECTING..."
        statusColor = Color.parseColor("#FFFFD600")
        overlayVisible = true

        appendLogLine(if (isRetry) "> retry gst-launch-1.0 $pipeline" else "> gst-launch-1.0 $pipeline")
        refreshTrayUi(autoHideIfPlaying = false)

        GStreamerBridge.startPipeline(sessionId, this, pipeline) { err ->
            if (err != null) {
                mainHandler.post {
                    appendLogLine(err)
                    scheduleReconnect(err)
                }
            }
        }
    }

    private fun handleFirstFrameRendered() {
        if (isClosing || isFinishing || isDestroyed) return
        if (!hasVideoFrame) {
            hasVideoFrame = true
            appendLogLine("[VIDEO] First video frame rendered")
            refreshTrayUi(autoHideIfPlaying = true)
        }
    }

    private fun handleStateChanged(stateName: String) {
        if (isClosing || isFinishing || isDestroyed) return
        if (reconnectScheduled) return

        currentState = stateName
        statusTitle = stateName

        when (stateName) {
            "PLAYING" -> {
                statusColor = Color.parseColor("#FF69F0AE")
                mainHandler.removeCallbacks(stablePlayingRunnable)
                mainHandler.postDelayed(stablePlayingRunnable, STABLE_PLAYING_RESET_MS)
                overlayVisible = true
                refreshTrayUi(autoHideIfPlaying = true)
            }
            "PAUSED" -> {
                statusColor = Color.parseColor("#FFFFD600")
                mainHandler.removeCallbacks(stablePlayingRunnable)
                overlayVisible = true
                refreshTrayUi(autoHideIfPlaying = false)
            }
            "READY" -> {
                statusColor = Color.WHITE
                mainHandler.removeCallbacks(stablePlayingRunnable)
                overlayVisible = true
                refreshTrayUi(autoHideIfPlaying = false)
            }
            else -> {
                statusColor = Color.LTGRAY
                mainHandler.removeCallbacks(stablePlayingRunnable)
                overlayVisible = true
                refreshTrayUi(autoHideIfPlaying = false)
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
            GStreamerBridge.stopPipeline(sessionId)
        } catch (_: Throwable) {
        }

        val delayMs = currentRetryDelayMs
        currentRetryDelayMs = (currentRetryDelayMs * 2L).coerceAtMost(MAX_RETRY_DELAY_MS)
        reconnectSecondsLeft = ((delayMs + 999L) / 1_000L).toInt().coerceAtLeast(1)

        appendLogLine("[RETRY] Reconnecting in ${reconnectSecondsLeft}s...")
        mainHandler.post(reconnectTickRunnable)
    }

    private fun refreshTrayUi(autoHideIfPlaying: Boolean) {
        if (!::trayContainer.isInitialized) return

        val expanded = isEffectivelyExpanded()
        statusTitleView.setTextColor(statusColor)
        statusTitleView.text = statusTitle

        val showDetail = currentState != "PLAYING" && !lastErrorShort.isNullOrBlank()
        if (showDetail) {
            statusDetailView.text = lastErrorShort
            statusDetailView.visibility = View.VISIBLE
        } else {
            statusDetailView.visibility = View.GONE
        }

        val lp = trayContainer.layoutParams as FrameLayout.LayoutParams
        if (expanded) {
            lp.height = FrameLayout.LayoutParams.MATCH_PARENT
            trayContainer.layoutParams = lp
            trayContainer.setBackgroundColor(Color.parseColor("#E60A0E12"))
            logScrollView.visibility = View.VISIBLE
            dragHandleContainer.visibility = View.VISIBLE
            trayContainer.translationY = 0f
            trayContainer.visibility = View.VISIBLE
            overlayVisible = true
            mainHandler.removeCallbacks(hideOverlayRunnable)
            logScrollView.post {
                if (!logScrollView.canScrollVertically(1)) {
                    logScrollView.fullScroll(View.FOCUS_DOWN)
                }
            }
        } else {
            lp.height = FrameLayout.LayoutParams.WRAP_CONTENT
            trayContainer.layoutParams = lp
            trayContainer.setBackgroundColor(Color.parseColor("#B3000000"))
            logScrollView.visibility = View.GONE
            dragHandleContainer.visibility = View.VISIBLE
            trayContainer.translationY = 0f
            trayContainer.visibility = if (overlayVisible) View.VISIBLE else View.GONE

            mainHandler.removeCallbacks(hideOverlayRunnable)
            if (autoHideIfPlaying && overlayVisible && currentState == "PLAYING" && !reconnectScheduled) {
                mainHandler.postDelayed(hideOverlayRunnable, OVERLAY_AUTO_HIDE_MS)
            }
        }
    }

    private fun expandTrayAnimated() {
        if (userTrayExpanded) return
        userTrayExpanded = true
        overlayVisible = true
        mainHandler.removeCallbacks(hideOverlayRunnable)

        val screenH = rootLayout.height.coerceAtLeast(1).toFloat()
        val lp = trayContainer.layoutParams as FrameLayout.LayoutParams
        lp.height = FrameLayout.LayoutParams.MATCH_PARENT
        trayContainer.layoutParams = lp
        trayContainer.setBackgroundColor(Color.parseColor("#E60A0E12"))
        logScrollView.visibility = View.VISIBLE
        dragHandleContainer.visibility = View.VISIBLE
        trayContainer.visibility = View.VISIBLE
        trayContainer.translationY = -screenH * 0.75f
        trayContainer.animate()
            .translationY(0f)
            .setDuration(TRAY_ANIM_MS)
            .withEndAction {
                logScrollView.fullScroll(View.FOCUS_DOWN)
            }
            .start()
    }

    private fun collapseTrayAnimated() {
        if (!userTrayExpanded) return
        if (!hasVideoFrame) {
            userTrayExpanded = false
            refreshTrayUi(autoHideIfPlaying = false)
            return
        }
        val screenH = rootLayout.height.coerceAtLeast(1).toFloat()
        trayContainer.animate()
            .translationY(-screenH)
            .setDuration(TRAY_ANIM_MS)
            .withEndAction {
                userTrayExpanded = false
                overlayVisible = true
                trayContainer.translationY = 0f
                refreshTrayUi(autoHideIfPlaying = true)
            }
            .start()
    }

    private fun isOverlayVisible(): Boolean {
        return ::trayContainer.isInitialized && trayContainer.visibility == View.VISIBLE
    }

    private fun showOverlayOnUserInput() {
        if (!::trayContainer.isInitialized) return
        overlayVisible = true
        refreshTrayUi(autoHideIfPlaying = true)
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

            val expanded = isEffectivelyExpanded()
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (!expanded) {
                        expandTrayAnimated()
                    } else {
                        logScrollView.smoothScrollBy(0, dpadScrollStepPx)
                    }
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP -> {
                    if (expanded) {
                        if (userTrayExpanded && hasVideoFrame && logScrollView.scrollY <= 0) {
                            collapseTrayAnimated()
                        } else {
                            logScrollView.smoothScrollBy(0, -dpadScrollStepPx)
                        }
                        return true
                    }
                }
            }

            if (!expanded && hasVideoFrame && currentState == "PLAYING" && !reconnectScheduled) {
                showOverlayOnUserInput()
            }
        } else if (event.action == KeyEvent.ACTION_UP && event.keyCode == consumedWakeKeyCode) {
            consumedWakeKeyCode = -1
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        val screenH = rootLayout.height.coerceAtLeast(1).toFloat()

        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragStartX = ev.rawX
                dragStartY = ev.rawY
                dragActive = false
                dragMode = DragMode.NONE
                velocityTracker?.recycle()
                velocityTracker = VelocityTracker.obtain().apply { addMovement(ev) }

                val expanded = isEffectivelyExpanded()
                if (!expanded) {
                    val pullLimit = maxOf(topPullZonePx + topCutoutInset, if (isOverlayVisible()) trayContainer.height else 0)
                    if (ev.rawY <= pullLimit) {
                        dragMode = DragMode.PULL_DOWN
                        return true
                    }
                    if (!isOverlayVisible()) {
                        consumedWakeTouch = true
                        showOverlayOnUserInput()
                        return true
                    }
                    if (hasVideoFrame && currentState == "PLAYING" && !reconnectScheduled) {
                        showOverlayOnUserInput()
                    }
                } else if (userTrayExpanded && hasVideoFrame) {
                    val inHeader = ev.rawY <= statusHeader.bottom
                    val inHandle = ev.rawY >= trayContainer.height - dragHandleContainer.height - (24 * resources.displayMetrics.density)
                    val atLogBottom = !logScrollView.canScrollVertically(1)
                    if (inHeader || inHandle || atLogBottom) {
                        dragMode = DragMode.PULL_UP
                    }
                }
            }

            MotionEvent.ACTION_MOVE -> {
                velocityTracker?.addMovement(ev)
                val dy = ev.rawY - dragStartY
                val dx = ev.rawX - dragStartX

                if (dragMode == DragMode.PULL_DOWN) {
                    if (!dragActive && dy > touchSlop && dy > abs(dx)) {
                        dragActive = true
                        mainHandler.removeCallbacks(hideOverlayRunnable)
                        val lp = trayContainer.layoutParams as FrameLayout.LayoutParams
                        lp.height = FrameLayout.LayoutParams.MATCH_PARENT
                        trayContainer.layoutParams = lp
                        trayContainer.setBackgroundColor(Color.parseColor("#E60A0E12"))
                        logScrollView.visibility = View.VISIBLE
                        dragHandleContainer.visibility = View.VISIBLE
                        trayContainer.visibility = View.VISIBLE
                    }
                    if (dragActive) {
                        val ty = (ev.rawY - screenH).coerceIn(-screenH, 0f)
                        trayContainer.translationY = ty
                        return true
                    }
                    return true
                }

                if (dragMode == DragMode.PULL_UP) {
                    if (!dragActive && dy < -touchSlop && abs(dy) > abs(dx)) {
                        dragActive = true
                    }
                    if (dragActive) {
                        val ty = dy.coerceIn(-screenH, 0f)
                        trayContainer.translationY = ty
                        return true
                    }
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                velocityTracker?.addMovement(ev)
                velocityTracker?.computeCurrentVelocity(1000)
                val vy = velocityTracker?.yVelocity ?: 0f
                velocityTracker?.recycle()
                velocityTracker = null

                if (dragMode == DragMode.PULL_DOWN) {
                    val wasDragging = dragActive
                    dragMode = DragMode.NONE
                    dragActive = false

                    if (!wasDragging) {
                        // Simple tap on top status bar wakes/keeps overlay visible
                        if (!isOverlayVisible()) {
                            showOverlayOnUserInput()
                        } else if (hasVideoFrame && currentState == "PLAYING" && !reconnectScheduled) {
                            showOverlayOnUserInput()
                        }
                        return true
                    }

                    val pulledFraction = (ev.rawY / screenH).coerceIn(0f, 1f)
                    if (pulledFraction > 0.18f || vy > 700f) {
                        userTrayExpanded = true
                        overlayVisible = true
                        trayContainer.animate()
                            .translationY(0f)
                            .setDuration(TRAY_ANIM_MS)
                            .withEndAction {
                                logScrollView.fullScroll(View.FOCUS_DOWN)
                            }
                            .start()
                    } else {
                        trayContainer.animate()
                            .translationY(-screenH)
                            .setDuration(TRAY_ANIM_MS)
                            .withEndAction {
                                userTrayExpanded = false
                                trayContainer.translationY = 0f
                                refreshTrayUi(autoHideIfPlaying = true)
                            }
                            .start()
                    }
                    return true
                }

                if (dragMode == DragMode.PULL_UP) {
                    val wasDragging = dragActive
                    dragMode = DragMode.NONE
                    dragActive = false

                    if (wasDragging) {
                        val pushedFraction = (-trayContainer.translationY / screenH).coerceIn(0f, 1f)
                        if (pushedFraction > 0.15f || vy < -700f) {
                            collapseTrayAnimated()
                        } else {
                            trayContainer.animate()
                                .translationY(0f)
                                .setDuration(TRAY_ANIM_MS)
                                .start()
                        }
                        return true
                    }
                }

                if (consumedWakeTouch) {
                    consumedWakeTouch = false
                    return true
                }
            }

            else -> {
                if (consumedWakeTouch || dragActive) {
                    return true
                }
            }
        }

        return super.dispatchTouchEvent(ev)
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (userTrayExpanded && hasVideoFrame) {
            collapseTrayAnimated()
            return
        }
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

    private fun closeSessionOnce() {
        if (isClosing) return
        isClosing = true
        cancelPendingTimers()
        velocityTracker?.recycle()
        velocityTracker = null
        try {
            GStreamerBridge.stopAndDetachSession(sessionId)
        } catch (_: Throwable) {
        }
    }

    override fun onResume() {
        super.onResume()
        CrashGuard.setActiveActivity(this)
    }

    override fun onPause() {
        CrashGuard.setActiveActivity(null)
        if (isFinishing) {
            closeSessionOnce()
        }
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
        closeSessionOnce()
        super.onDestroy()
    }
}
