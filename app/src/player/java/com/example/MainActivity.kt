package com.example

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.example.gstreamer.GStreamerBridge

class MainActivity : Activity() {

    companion object {
        internal const val PREFS_NAME = "gst_player_pipelines"
        private const val KEY_PREFIX = "pipeline_"
        private const val KEY_LAST_PLAYED = "last_played_pipeline"
        private const val KEY_LAST_PLAYED_SLOT = "last_played_slot"
        internal const val KEY_AUTO_START_ON_BOOT = "auto_start_on_boot"
        internal const val KEY_LAST_BOOT_STATUS = "last_boot_status"
        private const val ROW_COUNT = 5

        internal val DEFAULT_PIPELINES = arrayOf(
            "rtspsrc location=rtsp://admin:cctv1234@192.168.0.104:554/1 latency=0 buffer-mode=none drop-on-latency=true do-retransmission=false ! rtph265depay ! h265parse ! decodebin3 ! glimagesink sync=false qos=false force-aspect-ratio=false",
            "rtspsrc location=\"rtsp://192.168.0.107:8552/live\" latency=0 buffer-mode=none drop-on-latency=true do-retransmission=false ! rtph265depay ! h265parse ! decodebin3 ! glimagesink sync=false qos=false force-aspect-ratio=false",
            "tcpclientsrc host=192.168.0.107 port=5002 ! gdpdepay ! rtph265depay ! h265parse ! decodebin3 ! glimagesink sync=false qos=false force-aspect-ratio=false",
            "videotestsrc is-live=true ! video/x-raw,format=RGBA,width=1280,height=720,framerate=30/1 ! videoconvert ! autovideosink sync=false",
            "rtspsrc location=rtsp://stream.strba.sk:1935/strba/VYHLAD_JAZERO.stream protocols=tcp latency=0 buffer-mode=none drop-on-latency=true do-retransmission=false ! rtph264depay ! h264parse ! decodebin ! glimagesink sync=false qos=false"
        )
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var autoStartCheckBox: CheckBox? = null
    private var crashReconnectBanner: LinearLayout? = null
    private var crashStatusTitleView: TextView? = null
    private var crashStatusDetailView: TextView? = null
    private var pendingCrashSession: CrashGuard.ActivePlayerSession? = null
    private var crashReconnectSecondsLeft: Int = 0

    private val crashReconnectTickRunnable = object : Runnable {
        override fun run() {
            val session = pendingCrashSession ?: return
            if (isFinishing || isDestroyed) return
            if (crashReconnectSecondsLeft > 0) {
                crashStatusTitleView?.text = "RECONNECTING in ${crashReconnectSecondsLeft}s..."
                crashReconnectSecondsLeft--
                mainHandler.postDelayed(this, 1_000L)
            } else {
                pendingCrashSession = null
                crashReconnectBanner?.visibility = View.GONE
                try {
                    launchPlayer(session.slotIndex, session.pipeline, session.altPipeline)
                } catch (t: Throwable) {
                    CrashGuard.showErrorDialog(this@MainActivity, "Reconnect Error", t)
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        CrashGuard.install(this)
        GStreamerBridge.initAsync(this)

        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val density = resources.displayMetrics.density
        val pad = (6 * density).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setPadding(pad, pad, pad, pad)
        }

        val slotsScrollView = ScrollView(this).apply {
            isVerticalScrollBarEnabled = true
            isFillViewport = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        val slotsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        slotsScrollView.addView(slotsContainer)

        val startButtons = arrayOfNulls<Button>(ROW_COUNT)
        val editTexts = arrayOfNulls<EditText>(ROW_COUNT)
        val slotSettingsButtons = arrayOfNulls<ImageButton>(ROW_COUNT)

        for (index in 0 until ROW_COUNT) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = (68 * density).toInt()
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f
                ).apply {
                    topMargin = pad / 2
                    bottomMargin = pad / 2
                }
            }

            val editTextId = View.generateViewId()
            val buttonId = View.generateViewId()

            val editText = EditText(this).apply {
                id = editTextId
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                isSingleLine = false
                minLines = 2
                setHorizontallyScrolling(false)
                gravity = Gravity.TOP or Gravity.START
                hint = "Pipeline ${index + 1}"
                val saved = prefs.getString("$KEY_PREFIX$index", null)
                setText(if (saved.isNullOrBlank()) DEFAULT_PIPELINES[index] else saved)
                background = createInputBackground(density)
                setPadding(pad * 2, pad, pad * 2, pad)
                isFocusable = true
                isFocusableInTouchMode = true
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    1f
                ).apply {
                    marginStart = pad
                }
            }

            val startButton = Button(this).apply {
                id = buttonId
                text = "Start"
                isAllCaps = false
                typeface = Typeface.DEFAULT_BOLD
                background = createStartButtonBackground(density)
                setTextColor(createStartButtonTextColors())
                setPadding(pad * 3, pad, pad * 3, pad)
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.MATCH_PARENT
                )
                setOnClickListener {
                    try {
                        val pipeline = editText.text.toString()
                            .replace("\r", " ")
                            .replace("\n", " ")
                            .trim()
                        prefs.edit().putString("$KEY_PREFIX$index", pipeline).apply()

                        if (pipeline.isEmpty()) {
                            CrashGuard.showErrorDialog(
                                this@MainActivity,
                                "Empty Pipeline",
                                "Please enter a GStreamer pipeline before pressing Start."
                            )
                        } else {
                            val altPipeline = PlayerSettingsStore.loadSlot(this@MainActivity, index).obsPipeline
                                .takeIf { it.isNotEmpty() && it != pipeline }
                                .orEmpty()
                            prefs.edit()
                                .putString(KEY_LAST_PLAYED, pipeline)
                                .putInt(KEY_LAST_PLAYED_SLOT, index)
                                .apply()
                            launchPlayer(index, pipeline, altPipeline)
                        }
                    } catch (t: Throwable) {
                        CrashGuard.showErrorDialog(this@MainActivity, "Start Error", t)
                    }
                }
            }

            val rowSettingsBtn = PlayerSettingsDialog.createRowSettingsWheelButton(
                context = this,
                density = density,
                backgroundDrawable = createStartButtonBackground(density),
                contentDesc = "Slot ${index + 1} Settings"
            ) {
                PlayerSettingsDialog.showSlotDialog(
                    activity = this@MainActivity,
                    slotIndex = index,
                    isLivePlayerOverlay = false,
                    onSaved = { }
                )
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.MATCH_PARENT
                ).apply {
                    marginStart = pad
                }
            }

            startButtons[index] = startButton
            editTexts[index] = editText
            slotSettingsButtons[index] = rowSettingsBtn

            row.addView(startButton)
            row.addView(editText)
            row.addView(rowSettingsBtn)
            slotsContainer.addView(row)
        }
        root.addView(slotsScrollView)

        val bottomRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = pad / 2
            }
        }

        val bootCheckBox = CheckBox(this).apply {
            id = View.generateViewId()
            isChecked = prefs.getBoolean(KEY_AUTO_START_ON_BOOT, false)
            isFocusable = true
            background = createInputBackground(density)
            setPadding(pad * 2, pad, pad * 2, pad)
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f
            )
            setOnCheckedChangeListener { _, isChecked ->
                prefs.edit().putBoolean(KEY_AUTO_START_ON_BOOT, isChecked).commit()
                updateAutoStartLabel(this, isChecked)
                if (isChecked) {
                    if (!ensureOverlayPermissionIfNeeded()) {
                        ensureBatteryOptimizationIfNeeded()
                    }
                }
            }
        }
        autoStartCheckBox = bootCheckBox
        updateAutoStartLabel(bootCheckBox, bootCheckBox.isChecked)

        val settingsButton = Button(this).apply {
            id = View.generateViewId()
            text = "Settings"
            isAllCaps = false
            typeface = Typeface.DEFAULT_BOLD
            background = createStartButtonBackground(density)
            setTextColor(createStartButtonTextColors())
            setPadding(pad * 3, pad, pad * 3, pad)
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = pad
            }
            setOnClickListener {
                PlayerSettingsDialog.showCommonObsDialog(
                    activity = this@MainActivity
                )
            }
        }

        bottomRow.addView(bootCheckBox)
        bottomRow.addView(settingsButton)
        root.addView(bottomRow)

        // Explicit D-pad focus wiring so Android TV remote navigation moves cleanly across all 5 rows, slot settings, boot toggle, and OBS settings
        for (i in 0 until ROW_COUNT) {
            val btn = startButtons[i] ?: continue
            val edt = editTexts[i] ?: continue
            val gear = slotSettingsButtons[i] ?: continue

            btn.nextFocusRightId = edt.id
            edt.nextFocusLeftId = btn.id
            edt.nextFocusRightId = gear.id
            gear.nextFocusLeftId = edt.id

            if (i > 0) {
                btn.nextFocusUpId = startButtons[i - 1]!!.id
                edt.nextFocusUpId = editTexts[i - 1]!!.id
                gear.nextFocusUpId = slotSettingsButtons[i - 1]!!.id
            }
            if (i < ROW_COUNT - 1) {
                btn.nextFocusDownId = startButtons[i + 1]!!.id
                edt.nextFocusDownId = editTexts[i + 1]!!.id
                gear.nextFocusDownId = slotSettingsButtons[i + 1]!!.id
            } else {
                btn.nextFocusDownId = bootCheckBox.id
                edt.nextFocusDownId = bootCheckBox.id
                gear.nextFocusDownId = settingsButton.id
            }
        }
        bootCheckBox.nextFocusUpId = startButtons[ROW_COUNT - 1]!!.id
        bootCheckBox.nextFocusRightId = settingsButton.id
        settingsButton.nextFocusLeftId = bootCheckBox.id
        settingsButton.nextFocusUpId = slotSettingsButtons[ROW_COUNT - 1]!!.id

        val outerRoot = FrameLayout(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        outerRoot.addView(root)

        val bannerPadH = (16 * density).toInt()
        val bannerPadV = (10 * density).toInt()
        val reconnectBanner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#E60A0E12"))
            setPadding(bannerPadH, bannerPadV, bannerPadH, bannerPadV)
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            )
        }
        val bannerTextCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f
            )
        }
        val statusTitleView = TextView(this).apply {
            setTextColor(Color.parseColor("#FFFFAB00"))
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            text = "RECONNECTING..."
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val statusDetailView = TextView(this).apply {
            setTextColor(Color.parseColor("#FFFFCDD2"))
            textSize = 13f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (2 * density).toInt()
            }
        }
        bannerTextCol.addView(statusTitleView)
        bannerTextCol.addView(statusDetailView)

        val cancelReconnectBtn = Button(this).apply {
            id = View.generateViewId()
            text = "Cancel"
            isAllCaps = false
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            isFocusable = true
            minHeight = (40 * density).toInt()
            background = createStartButtonBackground(density)
            setTextColor(createStartButtonTextColors())
            setPadding((12 * density).toInt(), (6 * density).toInt(), (12 * density).toInt(), (6 * density).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = (8 * density).toInt()
            }
            nextFocusDownId = startButtons[0]!!.id
            setOnClickListener {
                cancelCrashReconnect()
                CrashGuard.clearPlayerSessionActive(this@MainActivity)
                startButtons[0]?.requestFocus()
            }
        }
        startButtons[0]?.nextFocusUpId = cancelReconnectBtn.id
        editTexts[0]?.nextFocusUpId = cancelReconnectBtn.id
        slotSettingsButtons[0]?.nextFocusUpId = cancelReconnectBtn.id

        reconnectBanner.addView(bannerTextCol)
        reconnectBanner.addView(cancelReconnectBtn)
        outerRoot.addView(reconnectBanner)

        crashReconnectBanner = reconnectBanner
        crashStatusTitleView = statusTitleView
        crashStatusDetailView = statusDetailView

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            outerRoot.setOnApplyWindowInsetsListener { _, insets ->
                val topCutout = insets.displayCutout?.safeInsetTop ?: 0
                reconnectBanner.setPadding(bannerPadH, bannerPadV + topCutout, bannerPadH, bannerPadV)
                insets
            }
        }

        setContentView(outerRoot)
        enableExtendOverNotch()
        startButtons[0]?.requestFocus()
        val hasPendingCrash = CrashGuard.consumePendingCrash(this)
        val crashedSession = if (!hasPendingCrash) {
            CrashGuard.consumeUnexpectedPlayerCrash(this, savedInstanceState != null)
        } else {
            null
        }

        if (crashedSession != null) {
            startCrashReconnectCountdown(crashedSession)
        } else if (!hasPendingCrash && savedInstanceState == null) {
            val lastPlayed = prefs.getString(KEY_LAST_PLAYED, null)?.trim()
            val lastSlot = prefs.getInt(KEY_LAST_PLAYED_SLOT, 0).coerceIn(0, ROW_COUNT - 1)
            val lastPlayedAlt = PlayerSettingsStore.loadSlot(this, lastSlot).obsPipeline
                .takeIf { it.isNotEmpty() && it != lastPlayed }
                .orEmpty()
            if (!lastPlayed.isNullOrEmpty()) {
                try {
                    launchPlayer(lastSlot, lastPlayed, lastPlayedAlt)
                } catch (t: Throwable) {
                    CrashGuard.showErrorDialog(this, "Auto-Start Error", t)
                }
            }
        }
    }

    private fun startCrashReconnectCountdown(session: CrashGuard.ActivePlayerSession) {
        cancelCrashReconnect()
        pendingCrashSession = session
        crashReconnectSecondsLeft = ((session.retryDelayMs + 999L) / 1_000L).toInt().coerceAtLeast(1)
        crashStatusDetailView?.text = "Slot ${session.slotIndex + 1} (${session.reason})"
        crashReconnectBanner?.visibility = View.VISIBLE
        crashReconnectBanner?.bringToFront()
        mainHandler.post(crashReconnectTickRunnable)
    }

    private fun cancelCrashReconnect() {
        mainHandler.removeCallbacks(crashReconnectTickRunnable)
        pendingCrashSession = null
        crashReconnectBanner?.visibility = View.GONE
    }

    private fun launchPlayer(slotIndex: Int, pipeline: String, altPipeline: String = "") {
        cancelCrashReconnect()
        val intent = Intent(this, PlayerActivity::class.java).apply {
            putExtra(PlayerActivity.EXTRA_SLOT_INDEX, slotIndex)
            putExtra(PlayerActivity.EXTRA_PIPELINE, pipeline)
            if (altPipeline.isNotEmpty() && altPipeline != pipeline) {
                putExtra(PlayerActivity.EXTRA_ALT_PIPELINE, altPipeline)
            }
        }
        startActivity(intent)
    }

    private fun updateAutoStartLabel(checkBox: CheckBox, enabled: Boolean) {
        if (!enabled) {
            checkBox.text = "Auto-start on TV boot"
            return
        }
        val needsOverlay = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !Settings.canDrawOverlays(this)
        val needsBatteryOptOff = !isIgnoringBatteryOptimizations()
        val base = when {
            needsOverlay && needsBatteryOptOff ->
                "Auto-start on TV boot (Needs overlay & Energy/Battery optimization OFF)"
            needsOverlay ->
                "Auto-start on TV boot (Needs 'Display over other apps' permission)"
            needsBatteryOptOff ->
                "Auto-start on TV boot (Turn OFF Energy/Battery optimization)"
            else ->
                "Auto-start on TV boot (Ready)"
        }
        val lastBoot = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LAST_BOOT_STATUS, null)
            ?.trim()
        checkBox.text = if (!lastBoot.isNullOrEmpty()) "$base | $lastBoot" else base
    }

    private fun isIgnoringBatteryOptimizations(): Boolean {
        return try {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
            pm.isIgnoringBatteryOptimizations(packageName)
        } catch (_: Throwable) {
            true
        }
    }

    private fun ensureOverlayPermissionIfNeeded(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        if (Settings.canDrawOverlays(this)) return false

        try {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            if (intent.resolveActivity(packageManager) != null) {
                startActivity(intent)
                return true
            }
        } catch (_: Throwable) {
        }

        CrashGuard.showErrorDialog(
            this,
            "Enable Display Over Other Apps",
            "Android 10+ requires 'Display over other apps' permission to auto-start on TV boot.\n\n" +
                "Open TV Settings -> Apps -> Special app access -> Display over other apps -> enable Gstreamer Player.\n\n" +
                "If your TV hides that menu, grant it once via ADB:\n" +
                "adb shell appops set $packageName SYSTEM_ALERT_WINDOW allow"
        )
        return true
    }

    private fun ensureBatteryOptimizationIfNeeded() {
        if (isIgnoringBatteryOptimizations()) return

        try {
            val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            startActivity(intent)
            return
        } catch (_: Throwable) {
        }

        CrashGuard.showErrorDialog(
            this,
            "Disable Energy/Battery Optimization",
            "Turn OFF Energy/Battery optimization so the TV allows auto-start on boot.\n\n" +
                "Open TV Settings -> Apps -> Special app access -> Energy/Battery optimization -> set Gstreamer Player to Don't optimize."
        )
    }

    override fun onResume() {
        super.onResume()
        CrashGuard.setActiveActivity(this)
        autoStartCheckBox?.let { updateAutoStartLabel(it, it.isChecked) }
    }

    override fun onPause() {
        CrashGuard.setActiveActivity(null)
        super.onPause()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(crashReconnectTickRunnable)
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun enableExtendOverNotch() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                window.attributes = window.attributes.apply {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                window.setDecorFitsSystemWindows(false)
            } else {
                window.decorView.systemUiVisibility = (
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    )
            }
        } catch (_: Throwable) {
        }
    }

    private fun createStartButtonBackground(density: Float): StateListDrawable {
        val radius = 6 * density
        val strokeFocused = (3 * density).toInt()
        val strokeNormal = (1 * density).toInt()

        val pressed = GradientDrawable().apply {
            setColor(Color.parseColor("#FFFF9100"))
            setStroke(strokeFocused, Color.WHITE)
            cornerRadius = radius
        }
        val focused = GradientDrawable().apply {
            setColor(Color.parseColor("#FFFFD600"))
            setStroke(strokeFocused, Color.WHITE)
            cornerRadius = radius
        }
        val normal = GradientDrawable().apply {
            setColor(Color.parseColor("#FF3A3A3A"))
            setStroke(strokeNormal, Color.parseColor("#FF777777"))
            cornerRadius = radius
        }

        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), pressed)
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(), normal)
        }
    }

    private fun createStartButtonTextColors(): ColorStateList {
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

    private fun createInputBackground(density: Float): StateListDrawable {
        val radius = 4 * density
        val strokeFocused = (2 * density).toInt()
        val strokeNormal = (1 * density).toInt()

        val focused = GradientDrawable().apply {
            setColor(Color.TRANSPARENT)
            setStroke(strokeFocused, Color.parseColor("#FF00E5FF"))
            cornerRadius = radius
        }
        val normal = GradientDrawable().apply {
            setColor(Color.TRANSPARENT)
            setStroke(strokeNormal, Color.parseColor("#FF666666"))
            cornerRadius = radius
        }

        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(), normal)
        }
    }
}
