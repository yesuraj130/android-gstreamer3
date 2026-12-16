package com.example

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.media.ImageReader
import android.net.http.SslError
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.example.gstreamer.GStreamerBridge
import java.net.Inet4Address
import java.net.NetworkInterface
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

class PlayerActivity : Activity() {

    companion object {
        const val EXTRA_SLOT_INDEX = "extra_slot_index"
        const val EXTRA_PIPELINE = "extra_pipeline"
        const val EXTRA_ALT_PIPELINE = "extra_alt_pipeline"
        private const val INITIAL_RETRY_DELAY_MS = 2_000L
        private const val MAX_RETRY_DELAY_MS = 15_000L
        private const val STABLE_PLAYING_RESET_MS = 3_000L
        private const val OVERLAY_AUTO_HIDE_MS = 4_000L
        private const val HANDOFF_TIMEOUT_MS = 5_000L
        private const val MAX_LOG_LINES = 400
        private const val TRAY_ANIM_MS = 220L
        private const val LIVE_STATS_INTERVAL_MS = 1_000L
        private const val MAX_WEBVIEW_TEXTURE_PX = 4096f
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private val logLines = ArrayDeque<String>(MAX_LOG_LINES + 1)

    private var sessionId: Long = 0L
    private var launcherSlotIndex: Int = 0
    private var primaryPipeline: String = ""
    private var intentAltPipeline: String = ""
    private var altPipeline: String = ""
    private var usingAltPipeline = false
    private var pipeline: String = ""
    private var playerSettings: SlotSettings = SlotSettings()

    private class DummySurfaceHolder(
        private val reader: ImageReader?,
        private val surfaceTexture: SurfaceTexture?,
        val surface: Surface
    ) {
        @Volatile
        private var released = false

        fun release() {
            if (released) return
            released = true
            try {
                if (reader != null) {
                    reader.setOnImageAvailableListener(null, null)
                    reader.close()
                } else {
                    surface.release()
                    surfaceTexture?.release()
                }
            } catch (_: Throwable) {
            }
        }
    }

    private lateinit var surfaceView: SurfaceView
    private var surfaceReady = false
    private var activeSlot: Int = 0
    private var activeOpGen: Long = 0L
    private var initialLaunchStarted = false

    private var handoffSeq: Long = 0L
    private var pendingHandoffSlot: Int = -1
    private var pendingHandoffOpGen: Long = 0L
    private var pendingHandoffSeq: Long = 0L
    private var pendingHandoffPipeline: String = ""
    private var pendingHandoffUsingAlt: Boolean = false
    private var pendingHandoffStartMs: Long = 0L
    private var handoffPromoting = false
    private var pendingDummySurface: DummySurfaceHolder? = null
    private var dummyDrainThread: HandlerThread? = null
    private var dummyDrainHandler: Handler? = null

    private var isClosing = false

    private var currentState: String = "CONNECTING"
    private var statusTitle: String = "CONNECTING..."
    private var statusColor: Int = Color.parseColor("#FFFFD600")
    private var lastErrorShort: String? = null

    private var hasVideoFrame = false
    private var userTrayExpanded = false
    private var overlayVisible = true

    private var launchStartElapsedMs: Long = 0L
    private var surfaceWidth: Int = 0
    private var surfaceHeight: Int = 0
    private var sysInfoLogged = false

    private var liveStatsPolling = false
    private var prevStatsRendered: Long = -1L
    private var prevStatsSampleMs: Long = 0L

    private var reconnectScheduled = false
    private var currentRetryDelayMs = INITIAL_RETRY_DELAY_MS
    private var reconnectSecondsLeft = 0

    private lateinit var rootLayout: FrameLayout
    private lateinit var trayContainer: LinearLayout
    private lateinit var statusHeader: LinearLayout
    private lateinit var statusTitleView: TextView
    private lateinit var statusDetailView: TextView
    private lateinit var switchButton: Button
    private lateinit var ltToggleButton: Button
    private lateinit var settingsButton: Button
    private lateinit var liveStatsView: TextView
    private lateinit var logScrollView: ScrollView
    private lateinit var logTextView: TextView

    private var lowerThirdWebView: WebView? = null
    private var lowerThirdEnabled = false
    private var lowerThirdLoaded = false
    private var lowerThirdLoadedUrl: String = ""
    private var previewLtHeightPercent: Int = SlotSettings.DEFAULT_LT_HEIGHT_PERCENT
    private var previewLtScalePercent: Int = SlotSettings.DEFAULT_LT_SCALE_PERCENT
    private var settingsDialog: Dialog? = null
    private val touchHitLocation = IntArray(2)

    private var baseHeaderPadH = 0
    private var baseHeaderPadV = 0
    private var topCutoutInset = 0
    private var topPullZonePx = 0
    private var bottomPullZonePx = 0
    private var touchSlop = 24
    private var dpadScrollStepPx = 180

    private var consumedWakeKeyCode = -1
    private var consumedWakeTouch = false

    // Notification-tray layout-height slide gesture state (never uses translationY over SurfaceView)
    private enum class DragMode { NONE, PULL_DOWN, PULL_UP }
    private var dragMode = DragMode.NONE
    private var dragStartX = 0f
    private var dragStartY = 0f
    private var dragStartHeight = 0
    private var dragActive = false
    private var velocityTracker: VelocityTracker? = null
    private var trayHeightAnimator: ValueAnimator? = null
    private var wifiLock: WifiManager.WifiLock? = null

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

    private val handoffTimeoutRunnable = Runnable {
        if (isClosing || isFinishing || isDestroyed) return@Runnable
        if (pendingHandoffSlot >= 0 && !handoffPromoting) {
            fallbackHandoffToBreakBeforeMake("timed out after ${HANDOFF_TIMEOUT_MS}ms waiting for first frame")
        }
    }

    private val liveStatsRunnable = object : Runnable {
        override fun run() {
            if (!liveStatsPolling || !shouldShowLiveStats()) {
                liveStatsPolling = false
                return
            }
            GStreamerBridge.getLiveStats(sessionId, activeSlot) { raw ->
                mainHandler.post {
                    if (!liveStatsPolling || isClosing || isFinishing || isDestroyed) return@post
                    updateLiveStatsDisplay(raw)
                }
            }
            mainHandler.postDelayed(this, LIVE_STATS_INTERVAL_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        CrashGuard.install(this)

        try {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

            launcherSlotIndex = (intent?.getIntExtra(EXTRA_SLOT_INDEX, 0) ?: 0).coerceAtLeast(0)
            playerSettings = PlayerSettingsStore.loadSlot(this, launcherSlotIndex)
            previewLtHeightPercent = playerSettings.lowerThirdHeightPercent
            previewLtScalePercent = playerSettings.lowerThirdScalePercent

            primaryPipeline = intent?.getStringExtra(EXTRA_PIPELINE)
                ?.replace("\r", " ")
                ?.replace("\n", " ")
                ?.trim()
                .orEmpty()

            intentAltPipeline = intent?.getStringExtra(EXTRA_ALT_PIPELINE)
                ?.replace("\r", " ")
                ?.replace("\n", " ")
                ?.trim()
                .orEmpty()

            altPipeline = resolveAltPipeline()
            pipeline = primaryPipeline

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
            bottomPullZonePx = (56 * density).toInt()
            dpadScrollStepPx = (160 * density).toInt()
            touchSlop = ViewConfiguration.get(this).scaledTouchSlop

            sessionId = GStreamerBridge.createSession(object : GStreamerBridge.SessionListener {
                override fun onLog(slot: Int, gen: Long, message: String, isError: Boolean) {
                    mainHandler.post {
                        if (isClosing || isFinishing || isDestroyed) return@post
                        when {
                            slot == activeSlot && gen == activeOpGen -> appendLogLine(message)
                            slot == pendingHandoffSlot && gen == pendingHandoffOpGen -> appendLogLine("[PRE] $message")
                        }
                    }
                }

                override fun onError(slot: Int, gen: Long, message: String) {
                    mainHandler.post {
                        if (isClosing || isFinishing || isDestroyed) return@post
                        when {
                            slot == pendingHandoffSlot && gen == pendingHandoffOpGen -> {
                                if (!handoffPromoting) {
                                    fallbackHandoffToBreakBeforeMake(message)
                                }
                            }
                            slot == activeSlot && gen == activeOpGen -> {
                                scheduleReconnect(message)
                            }
                        }
                    }
                }

                override fun onStateChanged(slot: Int, gen: Long, stateName: String) {
                    mainHandler.post {
                        if (isClosing || isFinishing || isDestroyed) return@post
                        if (slot == activeSlot && gen == activeOpGen) {
                            handleStateChanged(stateName)
                        }
                    }
                }

                override fun onEos(slot: Int, gen: Long) {
                    mainHandler.post {
                        if (isClosing || isFinishing || isDestroyed) return@post
                        when {
                            slot == pendingHandoffSlot && gen == pendingHandoffOpGen -> {
                                if (!handoffPromoting) {
                                    fallbackHandoffToBreakBeforeMake("Stream ended (EOS)")
                                }
                            }
                            slot == activeSlot && gen == activeOpGen -> {
                                scheduleReconnect("Stream ended (EOS)")
                            }
                        }
                    }
                }

                override fun onFirstFrame(slot: Int, gen: Long) {
                    mainHandler.post {
                        if (isClosing || isFinishing || isDestroyed) return@post
                        when {
                            slot == pendingHandoffSlot && gen == pendingHandoffOpGen -> {
                                if (!handoffPromoting) {
                                    promotePendingHandoff(slot, gen)
                                }
                            }
                            slot == activeSlot && gen == activeOpGen -> {
                                handleFirstFrameRendered()
                            }
                        }
                    }
                }
            })

            rootLayout = FrameLayout(this).apply {
                setBackgroundColor(Color.BLACK)
                clipChildren = false
                clipToPadding = false
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            }

            surfaceView = createVideoSurfaceView()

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
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(baseHeaderPadH, baseHeaderPadV, baseHeaderPadH, baseHeaderPadV)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }

            val statusTextColumn = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f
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

            statusTextColumn.addView(statusTitleView)
            statusTextColumn.addView(statusDetailView)

            val switchBtnId = View.generateViewId()
            val ltBtnId = View.generateViewId()
            val settingsBtnId = View.generateViewId()

            switchButton = Button(this).apply {
                id = switchBtnId
                text = "Switch"
                isAllCaps = false
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                isFocusable = true
                minHeight = (40 * density).toInt()
                minWidth = (76 * density).toInt()
                setPadding((12 * density).toInt(), (6 * density).toInt(), (12 * density).toInt(), (6 * density).toInt())
                setTextColor(createOverlayButtonTextColors())
                background = createOverlayButtonBackground(density, active = false)
                visibility = if (altPipeline.isNotEmpty() && altPipeline != primaryPipeline) View.VISIBLE else View.GONE
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginStart = (8 * density).toInt()
                }
                setOnClickListener {
                    triggerPipelineSwitch()
                    if (!isEffectivelyExpanded() && hasVideoFrame && currentState == "PLAYING" && !reconnectScheduled) {
                        showOverlayOnUserInput()
                    }
                }
            }

            ltToggleButton = Button(this).apply {
                id = ltBtnId
                text = "LT: OFF"
                isAllCaps = false
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                isFocusable = true
                minHeight = (40 * density).toInt()
                minWidth = (76 * density).toInt()
                setPadding((12 * density).toInt(), (6 * density).toInt(), (12 * density).toInt(), (6 * density).toInt())
                setTextColor(createOverlayButtonTextColors())
                background = createOverlayButtonBackground(density, active = false)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginStart = (8 * density).toInt()
                }
                setOnClickListener {
                    toggleLowerThird()
                    if (!isEffectivelyExpanded() && hasVideoFrame && currentState == "PLAYING" && !reconnectScheduled) {
                        showOverlayOnUserInput()
                    }
                }
            }

            settingsButton = Button(this).apply {
                id = settingsBtnId
                text = "Set"
                isAllCaps = false
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                isFocusable = true
                minHeight = (40 * density).toInt()
                minWidth = (56 * density).toInt()
                setPadding((12 * density).toInt(), (6 * density).toInt(), (12 * density).toInt(), (6 * density).toInt())
                setTextColor(createOverlayButtonTextColors())
                background = createOverlayButtonBackground(density, active = false)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginStart = (8 * density).toInt()
                }
                setOnClickListener {
                    openSettingsDialog()
                }
            }

            switchButton.nextFocusRightId = ltBtnId
            ltToggleButton.nextFocusLeftId = switchBtnId
            ltToggleButton.nextFocusRightId = settingsBtnId
            settingsButton.nextFocusLeftId = ltBtnId

            statusHeader.addView(statusTextColumn)
            statusHeader.addView(switchButton)
            statusHeader.addView(ltToggleButton)
            statusHeader.addView(settingsButton)

            liveStatsView = TextView(this).apply {
                typeface = Typeface.MONOSPACE
                textSize = 12f
                setTextColor(Color.parseColor("#FF80CBC4"))
                setBackgroundColor(Color.parseColor("#CC111820"))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(baseHeaderPadH, (4 * density).toInt(), baseHeaderPadH, (4 * density).toInt())
                text = "LIVE  -- fps | drop: -- | up: --:--:--"
                visibility = View.GONE
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }

            logTextView = TextView(this).apply {
                typeface = Typeface.MONOSPACE
                textSize = 12f
                setTextColor(Color.parseColor("#FFDCE4EC"))
                setLineSpacing(2f * density, 1.0f)
                setPadding(baseHeaderPadH, (4 * density).toInt(), baseHeaderPadH, (16 * density).toInt())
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

            trayContainer.addView(statusHeader)
            trayContainer.addView(liveStatsView)
            trayContainer.addView(logScrollView)

            rootLayout.addView(surfaceView)
            rootLayout.addView(trayContainer)
            trayContainer.bringToFront()

            rootLayout.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
                if ((right - left) != (oldRight - oldLeft) || (bottom - top) != (oldBottom - oldTop)) {
                    applyLowerThirdLayout(previewLtHeightPercent, previewLtScalePercent)
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                rootLayout.setOnApplyWindowInsetsListener { _, insets ->
                    topCutoutInset = insets.displayCutout?.safeInsetTop ?: 0
                    statusHeader.setPadding(
                        baseHeaderPadH,
                        baseHeaderPadV + topCutoutInset,
                        baseHeaderPadH,
                        baseHeaderPadV
                    )
                    insets
                }
            }

            setContentView(rootLayout)
            enableFullScreenOverNotch()
            refreshTrayUi(autoHideIfPlaying = false)
            if (PlayerSettingsStore.isLowerThirdEnabled(this, launcherSlotIndex)) {
                setLowerThirdVisible(visible = true, persist = false)
            }
        } catch (t: Throwable) {
            CrashGuard.showErrorDialog(this, "Player Startup Error", t) {
                finish()
            }
        }
    }

    private fun isEffectivelyExpanded(): Boolean {
        return userTrayExpanded || !hasVideoFrame
    }

    private fun cancelTrayAnimator() {
        trayHeightAnimator?.cancel()
        trayHeightAnimator = null
    }

    private fun measureCollapsedHeaderHeight(): Int {
        val existing = statusHeader.height
        if (existing > 0) return existing
        val widthSpec = View.MeasureSpec.makeMeasureSpec(
            rootLayout.width.coerceAtLeast(resources.displayMetrics.widthPixels),
            View.MeasureSpec.EXACTLY
        )
        val heightSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        statusHeader.measure(widthSpec, heightSpec)
        return statusHeader.measuredHeight.coerceAtLeast(1)
    }

    private fun applyTrayLayoutHeight(heightPx: Int) {
        val lp = trayContainer.layoutParams as FrameLayout.LayoutParams
        if (lp.height != heightPx) {
            lp.height = heightPx
            trayContainer.layoutParams = lp
        }
        trayContainer.bringToFront()
        rootLayout.requestLayout()
        rootLayout.invalidate()
    }

    private fun animateTrayHeight(fromPx: Int, toPx: Int, onEnd: () -> Unit) {
        cancelTrayAnimator()
        val animator = ValueAnimator.ofInt(fromPx, toPx).apply {
            duration = TRAY_ANIM_MS
            addUpdateListener { anim ->
                if (!isClosing && !isDestroyed) {
                    applyTrayLayoutHeight(anim.animatedValue as Int)
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (trayHeightAnimator === animation) {
                        trayHeightAnimator = null
                    }
                    if (!cancelled && !isClosing && !isDestroyed) {
                        onEnd()
                    }
                }
            })
        }
        trayHeightAnimator = animator
        animator.start()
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

    private fun getLocalIpv4Address(): String {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return "none"
            var fallback: String? = null
            while (interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (addr.isSiteLocalAddress) {
                            return ip
                        }
                        if (fallback == null) {
                            fallback = ip
                        }
                    }
                }
            }
            fallback ?: "none"
        } catch (_: Throwable) {
            "unknown"
        }
    }

    private fun formatUptime(ms: Long): String {
        val totalSec = (ms / 1_000L).coerceAtLeast(0L)
        val hours = totalSec / 3_600L
        val minutes = (totalSec % 3_600L) / 60L
        val seconds = totalSec % 60L
        return String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
    }

    private fun shouldShowLiveStats(): Boolean {
        return hasVideoFrame && isEffectivelyExpanded() && !isClosing && !isFinishing && !isDestroyed
    }

    private fun stopLiveStatsPolling() {
        liveStatsPolling = false
        mainHandler.removeCallbacks(liveStatsRunnable)
    }

    private fun syncLiveStatsVisibilityAndPolling() {
        if (!::liveStatsView.isInitialized) return
        if (shouldShowLiveStats()) {
            liveStatsView.visibility = View.VISIBLE
            if (!liveStatsPolling) {
                liveStatsPolling = true
                prevStatsRendered = -1L
                prevStatsSampleMs = 0L
                mainHandler.removeCallbacks(liveStatsRunnable)
                mainHandler.post(liveStatsRunnable)
            }
        } else {
            liveStatsView.visibility = View.GONE
            stopLiveStatsPolling()
        }
    }

    private fun updateLiveStatsDisplay(raw: String?) {
        if (!::liveStatsView.isInitialized) return
        if (raw.isNullOrBlank()) {
            prevStatsRendered = -1L
            prevStatsSampleMs = 0L
            liveStatsView.text = "LIVE  -- | state: $currentState"
            return
        }
        val parts = raw.split('|')
        if (parts.size < 6) return

        val hasStats = parts[0] == "1"
        val rendered = parts[1].toLongOrNull() ?: 0L
        val dropped = parts[2].toLongOrNull() ?: 0L
        val posMs = parts[3].toLongOrNull() ?: -1L
        val width = parts[4].toIntOrNull() ?: 0
        val height = parts[5].toIntOrNull() ?: 0

        val nowMs = SystemClock.elapsedRealtime()
        val uptimeMs = when {
            posMs >= 0L -> posMs
            launchStartElapsedMs > 0L -> (nowMs - launchStartElapsedMs).coerceAtLeast(0L)
            else -> 0L
        }
        val uptimeStr = formatUptime(uptimeMs)
        val resPart = if (width > 0 && height > 0) " | ${width}x${height}" else ""

        if (hasStats) {
            val fpsStr = if (prevStatsRendered >= 0L && rendered >= prevStatsRendered && nowMs > prevStatsSampleMs) {
                val dtSec = (nowMs - prevStatsSampleMs) / 1_000.0
                val fps = (rendered - prevStatsRendered) / dtSec
                String.format(Locale.US, "%.1f fps", fps)
            } else {
                "-- fps"
            }
            prevStatsRendered = rendered
            prevStatsSampleMs = nowMs
            liveStatsView.text = "LIVE  $fpsStr | drop: $dropped | up: $uptimeStr$resPart"
        } else {
            prevStatsRendered = -1L
            prevStatsSampleMs = 0L
            liveStatsView.text = "LIVE  up: $uptimeStr$resPart"
        }
    }

    private fun createVideoSurfaceView(): SurfaceView {
        return SurfaceView(this).apply {
            setZOrderOnTop(false)
            setZOrderMediaOverlay(false)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) {
                    try {
                        surfaceReady = true
                        val frame = holder.surfaceFrame
                        if (frame != null && frame.width() > 0 && frame.height() > 0) {
                            surfaceWidth = frame.width()
                            surfaceHeight = frame.height()
                        }
                        GStreamerBridge.setSurface(sessionId, activeSlot, holder.surface)
                        if (!initialLaunchStarted && !reconnectScheduled) {
                            initialLaunchStarted = true
                            launchPipeline(isRetry = false)
                        }
                    } catch (t: Throwable) {
                        CrashGuard.showErrorDialog(this@PlayerActivity, "Surface Error", t)
                    }
                }

                override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                    try {
                        if (width > 0 && height > 0 && (width != surfaceWidth || height != surfaceHeight)) {
                            val hadPrev = surfaceWidth > 0 && surfaceHeight > 0
                            surfaceWidth = width
                            surfaceHeight = height
                            if (sysInfoLogged) {
                                appendLogLine(
                                    if (hadPrev) "[SYS] Surface resized: ${width}x${height}"
                                    else "[SYS] Surface: ${width}x${height}"
                                )
                            }
                        }
                        if (!handoffPromoting) {
                            GStreamerBridge.setSurface(sessionId, activeSlot, holder.surface)
                        }
                    } catch (t: Throwable) {
                        CrashGuard.showErrorDialog(this@PlayerActivity, "Surface Update Error", t)
                    }
                }

                override fun surfaceDestroyed(holder: SurfaceHolder) {
                    surfaceReady = false
                    cancelPendingHandoff(stopStandby = true)
                    cancelPendingTimers()
                    try {
                        GStreamerBridge.clearSurface(sessionId, activeSlot)
                    } catch (_: Throwable) {
                    }
                }
            })
        }
    }

    private fun ensureDummyDrainHandler(): Handler {
        dummyDrainHandler?.let { return it }
        val thread = HandlerThread("GstDummySurfaceDrain").apply { start() }
        val handler = Handler(thread.looper)
        dummyDrainThread = thread
        dummyDrainHandler = handler
        return handler
    }

    private fun createDummyPreRollSurface(): DummySurfaceHolder? {
        return try {
            val drainHandler = ensureDummyDrainHandler()
            val reader = ImageReader.newInstance(64, 64, PixelFormat.RGBA_8888, 3)
            reader.setOnImageAvailableListener({ r ->
                try {
                    r.acquireLatestImage()?.close()
                } catch (_: Throwable) {
                }
            }, drainHandler)
            DummySurfaceHolder(reader = reader, surfaceTexture = null, surface = reader.surface)
        } catch (_: Throwable) {
            try {
                val st = SurfaceTexture(0)
                st.setDefaultBufferSize(64, 64)
                DummySurfaceHolder(reader = null, surfaceTexture = st, surface = Surface(st))
            } catch (_: Throwable) {
                null
            }
        }
    }

    private fun launchPipeline(isRetry: Boolean) {
        if (isClosing || isFinishing || isDestroyed) return
        cancelPendingHandoff(stopStandby = true)
        launchStartElapsedMs = SystemClock.elapsedRealtime()
        prevStatsRendered = -1L
        prevStatsSampleMs = 0L
        currentState = if (isRetry) "RECONNECTING" else "CONNECTING"
        statusTitle = if (isRetry) "RECONNECTING..." else "CONNECTING..."
        statusColor = Color.parseColor("#FFFFD600")
        overlayVisible = true

        if (!sysInfoLogged) {
            sysInfoLogged = true
            val ip = getLocalIpv4Address()
            val surfText = if (surfaceWidth > 0 && surfaceHeight > 0) "${surfaceWidth}x${surfaceHeight}" else "pending"
            appendLogLine("[SYS] LAN IP: $ip | Surface: $surfText")
        }

        appendLogLine(if (isRetry) "> retry gst-launch-1.0 $pipeline" else "> gst-launch-1.0 $pipeline")
        refreshTrayUi(autoHideIfPlaying = false)

        val slot = activeSlot
        val liveSurface = if (surfaceReady && ::surfaceView.isInitialized && surfaceView.holder.surface.isValid) {
            surfaceView.holder.surface
        } else {
            null
        }
        val opGen = GStreamerBridge.startPipeline(sessionId, slot, this, pipeline, surfaceOverride = liveSurface) { gen, err ->
            if (err != null) {
                mainHandler.post {
                    if (slot == activeSlot && gen == activeOpGen) {
                        appendLogLine(err)
                        scheduleReconnect(err)
                    }
                }
            }
        }
        activeOpGen = opGen
    }

    private fun triggerPipelineSwitch() {
        if (isClosing || isFinishing || isDestroyed) return
        if (handoffPromoting) return
        if (altPipeline.isEmpty() || altPipeline == primaryPipeline) return

        val currentTargetAlt = if (pendingHandoffSlot >= 0) pendingHandoffUsingAlt else usingAltPipeline
        val nextAlt = !currentTargetAlt
        val nextPipeline = if (nextAlt) altPipeline else primaryPipeline
        switchToPipeline(nextPipeline, nextAlt)
    }

    private fun switchToPipeline(targetPipeline: String, targetIsAlt: Boolean) {
        if (isClosing || isFinishing || isDestroyed) return
        if (handoffPromoting || targetPipeline.isEmpty()) return

        mainHandler.removeCallbacks(handoffTimeoutRunnable)
        mainHandler.removeCallbacks(reconnectTickRunnable)
        reconnectScheduled = false

        cancelPendingHandoff(stopStandby = true)

        val seq = ++handoffSeq
        val standbySlot = 1 - activeSlot

        // If no video is currently rendered or the live surface isn't ready, use Break-Before-Make directly
        if (!hasVideoFrame || !surfaceReady) {
            usingAltPipeline = targetIsAlt
            pipeline = targetPipeline
            updateSwitchButtonUi()
            appendLogLine("[SWITCH] Direct switch on slot $activeSlot (Break-Before-Make)")
            launchPipeline(isRetry = false)
            return
        }

        val dummyHolder = createDummyPreRollSurface()
        if (dummyHolder == null || !dummyHolder.surface.isValid) {
            dummyHolder?.release()
            usingAltPipeline = targetIsAlt
            pipeline = targetPipeline
            updateSwitchButtonUi()
            appendLogLine("[SWITCH] Dummy pre-roll surface unavailable -> Break-Before-Make")
            launchPipeline(isRetry = false)
            return
        }

        pendingDummySurface = dummyHolder
        pendingHandoffSlot = standbySlot
        pendingHandoffSeq = seq
        pendingHandoffPipeline = targetPipeline
        pendingHandoffUsingAlt = targetIsAlt
        pendingHandoffStartMs = SystemClock.elapsedRealtime()
        updateSwitchButtonUi()

        appendLogLine("[SWITCH] Pre-rolling slot $standbySlot off-screen until 1st frame: $targetPipeline")

        val opGen = GStreamerBridge.startPipeline(
            sessionId,
            standbySlot,
            this,
            targetPipeline,
            surfaceOverride = dummyHolder.surface
        ) { gen, err ->
            if (err != null) {
                mainHandler.post {
                    if (!handoffPromoting &&
                        pendingHandoffSlot == standbySlot &&
                        pendingHandoffOpGen == gen &&
                        pendingHandoffSeq == seq
                    ) {
                        fallbackHandoffToBreakBeforeMake(err)
                    }
                }
            }
        }
        pendingHandoffOpGen = opGen
        mainHandler.postDelayed(handoffTimeoutRunnable, HANDOFF_TIMEOUT_MS)
    }

    private fun promotePendingHandoff(newSlot: Int, newOpGen: Long) {
        if (isClosing || isFinishing || isDestroyed) return
        if (handoffPromoting || newSlot != pendingHandoffSlot || newOpGen != pendingHandoffOpGen) return

        mainHandler.removeCallbacks(handoffTimeoutRunnable)
        val realSurface = if (surfaceReady && ::surfaceView.isInitialized) surfaceView.holder.surface else null
        if (realSurface == null || !realSurface.isValid) {
            fallbackHandoffToBreakBeforeMake("live SurfaceView not ready")
            return
        }

        handoffPromoting = true
        val oldSlot = activeSlot
        val seq = pendingHandoffSeq
        val targetPipeline = pendingHandoffPipeline
        val targetIsAlt = pendingHandoffUsingAlt
        val startMs = pendingHandoffStartMs
        val dummyToRelease = pendingDummySurface
        pendingDummySurface = null

        GStreamerBridge.completeHandoff(sessionId, oldSlot, newSlot, newOpGen, realSurface) { ok ->
            mainHandler.post {
                dummyToRelease?.release()
                handoffPromoting = false
                if (isClosing || isFinishing || isDestroyed) return@post
                if (pendingHandoffSlot != newSlot || pendingHandoffOpGen != newOpGen || pendingHandoffSeq != seq) {
                    return@post
                }

                if (ok) {
                    val elapsedMs = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(0L)
                    activeSlot = newSlot
                    activeOpGen = newOpGen
                    pipeline = targetPipeline
                    usingAltPipeline = targetIsAlt
                    launchStartElapsedMs = startMs
                    prevStatsRendered = -1L
                    prevStatsSampleMs = 0L

                    pendingHandoffSlot = -1
                    pendingHandoffOpGen = 0L
                    pendingHandoffSeq = 0L
                    pendingHandoffPipeline = ""

                    hasVideoFrame = true
                    currentState = "PLAYING"
                    statusTitle = "PLAYING"
                    statusColor = Color.parseColor("#FF69F0AE")
                    lastErrorShort = null

                    appendLogLine("[SWITCH] Swapped slot $oldSlot -> $newSlot onto SurfaceView in ${elapsedMs}ms")
                    updateSwitchButtonUi()
                    refreshTrayUi(autoHideIfPlaying = true)
                } else {
                    fallbackHandoffToBreakBeforeMake("surface rebind failed")
                }
            }
        }
    }

    private fun fallbackHandoffToBreakBeforeMake(reason: String) {
        if (isClosing || isFinishing || isDestroyed) return
        val targetPipeline = pendingHandoffPipeline
        val targetIsAlt = pendingHandoffUsingAlt
        val failedSlot = pendingHandoffSlot
        if (failedSlot < 0 || targetPipeline.isEmpty()) return

        cancelPendingHandoff(stopStandby = true)
        appendLogLine("[SWITCH] Pre-roll handoff failed ($reason) -> Break-Before-Make")

        usingAltPipeline = targetIsAlt
        pipeline = targetPipeline
        hasVideoFrame = false
        updateSwitchButtonUi()

        // startPipeline tears down the previous pipeline on activeSlot synchronously before launching
        launchPipeline(isRetry = false)
    }

    private fun cancelPendingHandoff(stopStandby: Boolean) {
        mainHandler.removeCallbacks(handoffTimeoutRunnable)
        val slotToStop = pendingHandoffSlot
        val dummyToRelease = pendingDummySurface
        pendingDummySurface = null
        pendingHandoffSlot = -1
        pendingHandoffOpGen = 0L
        pendingHandoffSeq = 0L
        pendingHandoffPipeline = ""
        handoffPromoting = false
        if (stopStandby && slotToStop >= 0) {
            try {
                GStreamerBridge.stopPipeline(sessionId, slotToStop, clearSurface = true) {
                    dummyToRelease?.release()
                }
            } catch (_: Throwable) {
                dummyToRelease?.release()
            }
        } else {
            dummyToRelease?.release()
        }
        updateSwitchButtonUi()
    }

    private fun updateSwitchButtonUi() {
        if (!::switchButton.isInitialized) return
        val isSwitching = pendingHandoffSlot >= 0
        switchButton.text = if (isSwitching) "Switching..." else "Switch"
        switchButton.background = createOverlayButtonBackground(resources.displayMetrics.density, isSwitching)
    }

    private fun handleFirstFrameRendered() {
        if (isClosing || isFinishing || isDestroyed) return
        val elapsedMs = if (launchStartElapsedMs > 0L) {
            (SystemClock.elapsedRealtime() - launchStartElapsedMs).coerceAtLeast(0L)
        } else {
            0L
        }
        appendLogLine("[VIDEO] First video frame rendered in ${elapsedMs}ms")
        if (!hasVideoFrame) {
            hasVideoFrame = true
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

        cancelPendingHandoff(stopStandby = true)
        reconnectScheduled = true
        currentState = "RECONNECTING"
        lastErrorShort = reason.replace("\r", " ").replace("\n", " ").trim()

        mainHandler.removeCallbacks(hideOverlayRunnable)
        mainHandler.removeCallbacks(stablePlayingRunnable)
        mainHandler.removeCallbacks(reconnectTickRunnable)

        try {
            GStreamerBridge.stopPipeline(sessionId, activeSlot)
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
        cancelTrayAnimator()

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

        if (expanded) {
            trayContainer.setBackgroundColor(Color.parseColor("#E60A0E12"))
            logScrollView.visibility = View.VISIBLE
            trayContainer.visibility = View.VISIBLE
            applyTrayLayoutHeight(FrameLayout.LayoutParams.MATCH_PARENT)
            overlayVisible = true
            mainHandler.removeCallbacks(hideOverlayRunnable)
            logScrollView.post {
                if (!logScrollView.canScrollVertically(1)) {
                    logScrollView.fullScroll(View.FOCUS_DOWN)
                }
            }
        } else {
            trayContainer.setBackgroundColor(Color.parseColor("#B3000000"))
            logScrollView.visibility = View.GONE
            trayContainer.visibility = if (overlayVisible) View.VISIBLE else View.GONE
            applyTrayLayoutHeight(FrameLayout.LayoutParams.WRAP_CONTENT)

            mainHandler.removeCallbacks(hideOverlayRunnable)
            if (autoHideIfPlaying && overlayVisible && currentState == "PLAYING" && !reconnectScheduled) {
                mainHandler.postDelayed(hideOverlayRunnable, OVERLAY_AUTO_HIDE_MS)
            }
        }
        syncLiveStatsVisibilityAndPolling()
        if (trayContainer.visibility == View.VISIBLE && ::ltToggleButton.isInitialized) {
            val switchHasFocus = ::switchButton.isInitialized && switchButton.hasFocus()
            val settingsHasFocus = ::settingsButton.isInitialized && settingsButton.hasFocus()
            if (!switchHasFocus && !ltToggleButton.hasFocus() && !settingsHasFocus) {
                if (::switchButton.isInitialized && switchButton.visibility == View.VISIBLE) {
                    switchButton.requestFocus()
                } else {
                    ltToggleButton.requestFocus()
                }
            }
        }
    }

    private fun resolveAltPipeline(): String {
        val configuredObs = playerSettings.obsPipeline
        return if (configuredObs.isNotEmpty() && configuredObs != primaryPipeline) {
            configuredObs
        } else {
            intentAltPipeline
        }
    }

    private fun openSettingsDialog() {
        if (isClosing || isFinishing || isDestroyed) return
        settingsDialog?.dismiss()
        mainHandler.removeCallbacks(hideOverlayRunnable)

        settingsDialog = PlayerSettingsDialog.showSlotDialog(
            activity = this,
            slotIndex = launcherSlotIndex,
            isLivePlayerOverlay = true,
            onLiveLowerThirdPreview = { heightPct, scalePct ->
                previewLtHeightPercent = heightPct
                previewLtScalePercent = scalePct
                applyLowerThirdLayout(heightPct, scalePct)
            },
            onSaved = { updated ->
                playerSettings = updated
                previewLtHeightPercent = updated.lowerThirdHeightPercent
                previewLtScalePercent = updated.lowerThirdScalePercent
                altPipeline = resolveAltPipeline()
                if (::switchButton.isInitialized) {
                    switchButton.visibility =
                        if (altPipeline.isNotEmpty() && altPipeline != primaryPipeline) View.VISIBLE else View.GONE
                }
                applyLowerThirdLayout(updated.lowerThirdHeightPercent, updated.lowerThirdScalePercent)
                val wv = lowerThirdWebView
                if (wv != null && lowerThirdLoaded && updated.lowerThirdUrl != lowerThirdLoadedUrl) {
                    lowerThirdLoadedUrl = updated.lowerThirdUrl
                    appendLogLine("[LT] Reloading URL: ${updated.lowerThirdUrl}")
                    wv.loadUrl(updated.lowerThirdUrl)
                }
                appendLogLine(
                    "[SETTINGS] Slot ${launcherSlotIndex + 1}: LT height=${updated.lowerThirdHeightPercent}% scale=${updated.lowerThirdScalePercent}%"
                )
            },
            onDismissed = {
                settingsDialog = null
                if (!isClosing && !isFinishing && !isDestroyed &&
                    !isEffectivelyExpanded() && hasVideoFrame && currentState == "PLAYING" && !reconnectScheduled
                ) {
                    showOverlayOnUserInput()
                }
            }
        )
    }

    private fun toggleLowerThird() {
        setLowerThirdVisible(!lowerThirdEnabled)
    }

    private fun setLowerThirdVisible(visible: Boolean, persist: Boolean = true) {
        if (isClosing || isFinishing || isDestroyed) return
        if (visible) {
            val webView = ensureLowerThirdWebView() ?: return
            lowerThirdEnabled = true
            applyLowerThirdLayout(previewLtHeightPercent, previewLtScalePercent)
            val targetUrl = playerSettings.lowerThirdUrl
            if (!lowerThirdLoaded || lowerThirdLoadedUrl != targetUrl) {
                lowerThirdLoaded = true
                lowerThirdLoadedUrl = targetUrl
                appendLogLine("[LT] Loading: $targetUrl")
                webView.loadUrl(targetUrl)
            } else {
                appendLogLine("[LT] Shown")
            }
            webView.visibility = View.VISIBLE
            trayContainer.bringToFront()
        } else {
            lowerThirdEnabled = false
            lowerThirdWebView?.visibility = View.GONE
            appendLogLine("[LT] Hidden")
        }
        if (persist) {
            playerSettings = playerSettings.copy(lowerThirdEnabled = lowerThirdEnabled)
            PlayerSettingsStore.setLowerThirdEnabled(this, launcherSlotIndex, lowerThirdEnabled)
        }
        updateLowerThirdButtonUi()
    }

    private fun applyLowerThirdLayout(heightPercent: Int, scalePercent: Int) {
        val webView = lowerThirdWebView ?: return
        if (!::rootLayout.isInitialized) return

        val rootW = rootLayout.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels.coerceAtLeast(1)
        val rootH = rootLayout.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels.coerceAtLeast(1)

        val clampedHeight = heightPercent.coerceIn(
            SlotSettings.MIN_LT_HEIGHT_PERCENT,
            SlotSettings.MAX_LT_HEIGHT_PERCENT
        )
        val targetVisualH = (rootH * clampedHeight / 100f).roundToInt().coerceIn(1, rootH)

        val requestedScale = (scalePercent.coerceIn(
            SlotSettings.MIN_LT_SCALE_PERCENT,
            SlotSettings.MAX_LT_SCALE_PERCENT
        ) / 100f)

        // Cap virtual backing size to 4096px for older 32-bit Android 6 GPUs while keeping full visual width
        val minSafeScale = maxOf(
            rootW / MAX_WEBVIEW_TEXTURE_PX,
            targetVisualH / MAX_WEBVIEW_TEXTURE_PX
        ).coerceAtMost(1f)
        val effScale = requestedScale.coerceAtLeast(minSafeScale)

        val virtualW = (rootW / effScale).roundToInt().coerceAtLeast(1)
        val virtualH = (targetVisualH / effScale).roundToInt().coerceAtLeast(1)

        val lp = (webView.layoutParams as? FrameLayout.LayoutParams)
            ?: FrameLayout.LayoutParams(virtualW, virtualH, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
        val sizeChanged = lp.width != virtualW ||
            lp.height != virtualH ||
            lp.gravity != (Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
        if (sizeChanged) {
            lp.width = virtualW
            lp.height = virtualH
            lp.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            webView.layoutParams = lp
        }
        webView.pivotX = virtualW / 2f
        webView.pivotY = virtualH.toFloat()
        webView.scaleX = effScale
        webView.scaleY = effScale
    }

    private fun ensureLowerThirdWebView(): WebView? {
        lowerThirdWebView?.let { return it }
        return try {
            val webView = WebView(this).apply {
                setBackgroundColor(Color.TRANSPARENT)
                isFocusable = false
                isFocusableInTouchMode = false
                isClickable = false
                isLongClickable = false
                isVerticalScrollBarEnabled = false
                isHorizontalScrollBarEnabled = false
                visibility = View.GONE
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                )
                addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                    if (v.width > 0 && v.height > 0) {
                        v.pivotX = v.width / 2f
                        v.pivotY = v.height.toFloat()
                    }
                }
                settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    cacheMode = WebSettings.LOAD_DEFAULT
                    useWideViewPort = true
                    loadWithOverviewMode = true
                    mediaPlaybackRequiresUserGesture = false
                    mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                }
                webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        if (!isClosing && !isFinishing && !isDestroyed) {
                            appendLogLine("[LT] Loaded: ${url ?: playerSettings.lowerThirdUrl}")
                        }
                    }

                    override fun onReceivedError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        error: WebResourceError?
                    ) {
                        super.onReceivedError(view, request, error)
                        if (request?.isForMainFrame == true && !isClosing && !isFinishing && !isDestroyed) {
                            val desc = error?.description?.toString() ?: "unknown error"
                            appendLogLine("[LT] Load error: $desc")
                        }
                    }

                    override fun onReceivedHttpError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        errorResponse: WebResourceResponse?
                    ) {
                        super.onReceivedHttpError(view, request, errorResponse)
                        if (request?.isForMainFrame == true && !isClosing && !isFinishing && !isDestroyed) {
                            val code = errorResponse?.statusCode ?: -1
                            appendLogLine("[LT] HTTP error: $code")
                        }
                    }

                    override fun onReceivedSslError(
                        view: WebView?,
                        handler: SslErrorHandler?,
                        error: SslError?
                    ) {
                        if (!isClosing && !isFinishing && !isDestroyed) {
                            appendLogLine("[LT] SSL error (${error?.primaryError ?: -1}): ${error?.url ?: playerSettings.lowerThirdUrl}")
                        }
                        super.onReceivedSslError(view, handler, error)
                    }
                }
            }
            val trayIndex = rootLayout.indexOfChild(trayContainer)
            if (trayIndex >= 0) {
                rootLayout.addView(webView, trayIndex)
            } else {
                rootLayout.addView(webView)
                trayContainer.bringToFront()
            }
            lowerThirdWebView = webView
            applyLowerThirdLayout(previewLtHeightPercent, previewLtScalePercent)
            webView
        } catch (t: Throwable) {
            appendLogLine("[LT] WebView unavailable: ${t.javaClass.simpleName}: ${t.message}")
            null
        }
    }

    private fun updateLowerThirdButtonUi() {
        if (!::ltToggleButton.isInitialized) return
        ltToggleButton.text = if (lowerThirdEnabled) "LT: ON" else "LT: OFF"
        ltToggleButton.background = createOverlayButtonBackground(resources.displayMetrics.density, lowerThirdEnabled)
    }

    private fun createOverlayButtonBackground(density: Float, active: Boolean): StateListDrawable {
        val radius = 6 * density
        val strokeFocused = (2 * density).toInt()
        val strokeNormal = (1 * density).toInt()

        val pressed = GradientDrawable().apply {
            setColor(Color.parseColor("#FFFF9100"))
            setStroke(strokeFocused, Color.WHITE)
            cornerRadius = radius
        }
        val focused = GradientDrawable().apply {
            setColor(if (active) Color.parseColor("#FF00E676") else Color.parseColor("#FFFFD600"))
            setStroke(strokeFocused, Color.WHITE)
            cornerRadius = radius
        }
        val normal = GradientDrawable().apply {
            setColor(if (active) Color.parseColor("#FF00A152") else Color.parseColor("#CC3A3A3A"))
            setStroke(strokeNormal, Color.parseColor(if (active) "#FF69F0AE" else "#FF888888"))
            cornerRadius = radius
        }

        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), pressed)
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(), normal)
        }
    }

    private fun createOverlayButtonTextColors(): ColorStateList {
        val states = arrayOf(
            intArrayOf(android.R.attr.state_pressed),
            intArrayOf(android.R.attr.state_focused),
            intArrayOf()
        )
        val colors = intArrayOf(
            Color.BLACK,
            Color.BLACK,
            Color.WHITE
        )
        return ColorStateList(states, colors)
    }

    private fun isTouchInsideView(view: View, rawX: Float, rawY: Float): Boolean {
        if (view.visibility != View.VISIBLE || view.width <= 0 || view.height <= 0) return false
        view.getLocationOnScreen(touchHitLocation)
        val left = touchHitLocation[0].toFloat()
        val top = touchHitLocation[1].toFloat()
        return rawX >= left && rawX <= left + view.width && rawY >= top && rawY <= top + view.height
    }

    private fun destroyLowerThirdWebView() {
        val wv = lowerThirdWebView ?: return
        lowerThirdWebView = null
        lowerThirdEnabled = false
        lowerThirdLoaded = false
        try {
            wv.stopLoading()
            wv.loadUrl("about:blank")
            (wv.parent as? ViewGroup)?.removeView(wv)
            wv.removeAllViews()
            wv.destroy()
        } catch (_: Throwable) {
        }
    }

    private fun expandTrayAnimated() {
        if (userTrayExpanded) return
        val screenH = rootLayout.height.coerceAtLeast(1)
        val startH = if (isOverlayVisible()) trayContainer.height.coerceAtLeast(measureCollapsedHeaderHeight()) else measureCollapsedHeaderHeight()

        userTrayExpanded = true
        overlayVisible = true
        mainHandler.removeCallbacks(hideOverlayRunnable)
        trayContainer.setBackgroundColor(Color.parseColor("#E60A0E12"))
        logScrollView.visibility = View.VISIBLE
        trayContainer.visibility = View.VISIBLE
        syncLiveStatsVisibilityAndPolling()
        applyTrayLayoutHeight(startH)

        animateTrayHeight(startH, screenH) {
            applyTrayLayoutHeight(FrameLayout.LayoutParams.MATCH_PARENT)
            logScrollView.fullScroll(View.FOCUS_DOWN)
        }
    }

    private fun collapseTrayAnimated() {
        if (!userTrayExpanded) return
        if (!hasVideoFrame) {
            userTrayExpanded = false
            refreshTrayUi(autoHideIfPlaying = false)
            return
        }
        val currentH = trayContainer.height.coerceAtLeast(measureCollapsedHeaderHeight())
        val targetH = measureCollapsedHeaderHeight()

        stopLiveStatsPolling()
        animateTrayHeight(currentH, targetH) {
            userTrayExpanded = false
            overlayVisible = true
            refreshTrayUi(autoHideIfPlaying = true)
        }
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
        val screenH = rootLayout.height.coerceAtLeast(1)

        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragStartX = ev.rawX
                dragStartY = ev.rawY
                dragActive = false
                dragMode = DragMode.NONE
                velocityTracker?.recycle()
                velocityTracker = VelocityTracker.obtain().apply { addMovement(ev) }

                if (isOverlayVisible() && (
                        (::switchButton.isInitialized && isTouchInsideView(switchButton, ev.rawX, ev.rawY)) ||
                            (::ltToggleButton.isInitialized && isTouchInsideView(ltToggleButton, ev.rawX, ev.rawY)) ||
                            (::settingsButton.isInitialized && isTouchInsideView(settingsButton, ev.rawX, ev.rawY))
                    )
                ) {
                    return super.dispatchTouchEvent(ev)
                }

                val expanded = isEffectivelyExpanded()
                if (!expanded) {
                    val pullLimit = maxOf(topPullZonePx + topCutoutInset, if (isOverlayVisible()) trayContainer.height else 0)
                    if (ev.rawY <= pullLimit) {
                        dragMode = DragMode.PULL_DOWN
                        dragStartHeight = if (isOverlayVisible()) trayContainer.height else measureCollapsedHeaderHeight()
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
                    val inBottomZone = ev.rawY >= screenH - bottomPullZonePx
                    val atLogBottom = !logScrollView.canScrollVertically(1)
                    if (inHeader || inBottomZone || atLogBottom) {
                        dragMode = DragMode.PULL_UP
                        dragStartHeight = trayContainer.height.coerceAtLeast(screenH)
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
                        cancelTrayAnimator()
                        mainHandler.removeCallbacks(hideOverlayRunnable)
                        trayContainer.setBackgroundColor(Color.parseColor("#E60A0E12"))
                        liveStatsView.visibility = if (hasVideoFrame) View.VISIBLE else View.GONE
                        logScrollView.visibility = View.VISIBLE
                        trayContainer.visibility = View.VISIBLE
                    }
                    if (dragActive) {
                        val minH = measureCollapsedHeaderHeight()
                        val newH = (dragStartHeight + dy.toInt()).coerceIn(minH, screenH)
                        applyTrayLayoutHeight(newH)
                        return true
                    }
                    return true
                }

                if (dragMode == DragMode.PULL_UP) {
                    if (!dragActive && dy < -touchSlop && abs(dy) > abs(dx)) {
                        dragActive = true
                        cancelTrayAnimator()
                    }
                    if (dragActive) {
                        val minH = measureCollapsedHeaderHeight()
                        val newH = (dragStartHeight + dy.toInt()).coerceIn(minH, screenH)
                        applyTrayLayoutHeight(newH)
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
                        if (!isOverlayVisible()) {
                            showOverlayOnUserInput()
                        } else if (hasVideoFrame && currentState == "PLAYING" && !reconnectScheduled) {
                            showOverlayOnUserInput()
                        }
                        return true
                    }

                    val currentH = trayContainer.height.coerceAtLeast(measureCollapsedHeaderHeight())
                    val pulledFraction = currentH.toFloat() / screenH.toFloat()
                    if (pulledFraction > 0.22f || vy > 700f) {
                        userTrayExpanded = true
                        overlayVisible = true
                        syncLiveStatsVisibilityAndPolling()
                        animateTrayHeight(currentH, screenH) {
                            applyTrayLayoutHeight(FrameLayout.LayoutParams.MATCH_PARENT)
                            logScrollView.fullScroll(View.FOCUS_DOWN)
                        }
                    } else {
                        val targetH = measureCollapsedHeaderHeight()
                        animateTrayHeight(currentH, targetH) {
                            userTrayExpanded = false
                            refreshTrayUi(autoHideIfPlaying = true)
                        }
                    }
                    return true
                }

                if (dragMode == DragMode.PULL_UP) {
                    val wasDragging = dragActive
                    dragMode = DragMode.NONE
                    dragActive = false

                    if (wasDragging) {
                        val currentH = trayContainer.height.coerceAtLeast(measureCollapsedHeaderHeight())
                        val collapsedFraction = (screenH - currentH).toFloat() / screenH.toFloat()
                        if (collapsedFraction > 0.15f || vy < -700f) {
                            collapseTrayAnimated()
                        } else {
                            animateTrayHeight(currentH, screenH) {
                                applyTrayLayoutHeight(FrameLayout.LayoutParams.MATCH_PARENT)
                            }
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
        cancelTrayAnimator()
        stopLiveStatsPolling()
        mainHandler.removeCallbacks(hideOverlayRunnable)
        mainHandler.removeCallbacks(stablePlayingRunnable)
        mainHandler.removeCallbacks(reconnectTickRunnable)
        mainHandler.removeCallbacks(handoffTimeoutRunnable)
    }

    @Suppress("DEPRECATION")
    private fun acquireWifiLock() {
        try {
            if (wifiLock?.isHeld == true) return
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            val lock = wifiLock ?: wm.createWifiLock(mode, "GStreamerPlayer:LowLatency").apply {
                setReferenceCounted(false)
                wifiLock = this
            }
            if (!lock.isHeld) {
                lock.acquire()
            }
        } catch (_: Throwable) {
        }
    }

    private fun releaseWifiLock() {
        try {
            wifiLock?.let { lock ->
                if (lock.isHeld) {
                    lock.release()
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun closeSessionOnce() {
        if (isClosing) return
        isClosing = true
        cancelPendingTimers()
        releaseWifiLock()
        velocityTracker?.recycle()
        velocityTracker = null
        val dummyToRelease = pendingDummySurface
        pendingDummySurface = null
        val drainThread = dummyDrainThread
        dummyDrainThread = null
        dummyDrainHandler = null
        pendingHandoffSlot = -1
        pendingHandoffOpGen = 0L
        pendingHandoffSeq = 0L
        pendingHandoffPipeline = ""
        handoffPromoting = false
        try {
            GStreamerBridge.stopAndDetachSession(sessionId) {
                dummyToRelease?.release()
                try {
                    drainThread?.quitSafely()
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {
            dummyToRelease?.release()
            try {
                drainThread?.quitSafely()
            } catch (_: Throwable) {
            }
        }
    }

    override fun onResume() {
        super.onResume()
        CrashGuard.setActiveActivity(this)
        acquireWifiLock()
        lowerThirdWebView?.onResume()
        syncLiveStatsVisibilityAndPolling()
    }

    override fun onPause() {
        CrashGuard.setActiveActivity(null)
        releaseWifiLock()
        stopLiveStatsPolling()
        lowerThirdWebView?.onPause()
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
        try {
            settingsDialog?.dismiss()
        } catch (_: Throwable) {
        }
        settingsDialog = null
        closeSessionOnce()
        destroyLowerThirdWebView()
        super.onDestroy()
    }
}
