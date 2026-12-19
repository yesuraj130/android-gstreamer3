package com.example

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import kotlin.math.cos
import kotlin.math.sin

data class CommonObsSettings(
    val obsWsHost: String = DEFAULT_OBS_WS_HOST,
    val obsWsPort: Int = DEFAULT_OBS_WS_PORT,
    val obsWsPassword: String = DEFAULT_OBS_WS_PASSWORD,
    val showTimer: Boolean = false
) {
    companion object {
        const val DEFAULT_OBS_WS_HOST = "192.168.0.107"
        const val DEFAULT_OBS_WS_PORT = 4455
        const val DEFAULT_OBS_WS_PASSWORD = ""
    }
}

data class SlotSettings(
    val lowerThirdUrl: String = "",
    val lowerThirdHeightPercent: Int = DEFAULT_LT_HEIGHT_PERCENT,
    val lowerThirdScalePercent: Int = DEFAULT_LT_SCALE_PERCENT,
    val lowerThirdEnabled: Boolean = false,
    val obsPipeline: String = "",
    val obsWsEnabled: Boolean = false,
    val obsMonitorMode: String = MONITOR_MODE_PROGRAM,
    val obsMonitorScene: String = "",
    val keepBothPipelinesLive: Boolean = false
) {
    companion object {
        const val DEFAULT_LOWER_THIRD_URL = "https://verseviewserver.onrender.com/obs/2"
        const val SLOT1_LOWER_THIRD_URL = "http://192.168.0.107:50050/obs/2"
        const val DEFAULT_LT_HEIGHT_PERCENT = 35
        const val MIN_LT_HEIGHT_PERCENT = 15
        const val MAX_LT_HEIGHT_PERCENT = 100
        const val LT_HEIGHT_STEP = 1

        const val DEFAULT_LT_SCALE_PERCENT = 100
        const val MIN_LT_SCALE_PERCENT = 25
        const val MAX_LT_SCALE_PERCENT = 200
        const val LT_SCALE_STEP = 5

        const val MONITOR_MODE_PROGRAM = "program"
        const val MONITOR_MODE_SCENE = "scene"
    }
}

object PlayerSettingsStore {
    private const val KEY_OBS_WS_HOST = "settings_obs_ws_host"
    private const val KEY_OBS_WS_PORT = "settings_obs_ws_port"
    private const val KEY_OBS_WS_PASSWORD = "settings_obs_ws_password"
    private const val KEY_SHOW_TIMER = "settings_show_timer"
    private const val KEY_MIGRATED_LT_SLOT4_ONLY = "settings_migrated_lt_slot4_only_v1"
    private const val KEY_MIGRATED_SLOT1_OBS_TIMER_V1 = "settings_migrated_slot1_obs_timer_v1"
    private const val KEY_MIGRATED_REGULAR_DISPLAY_V1 = "settings_migrated_regular_display_v1"

    private fun slotKey(slotIndex: Int, suffix: String): String {
        val safeSlot = slotIndex.coerceAtLeast(0)
        return "settings_slot_${safeSlot}_$suffix"
    }

    private fun slot2DefaultPipeline(prefs: android.content.SharedPreferences): String {
        val savedSlot2 = prefs.getString("pipeline_1", null)?.trim()
        return if (!savedSlot2.isNullOrEmpty()) savedSlot2 else MainActivity.DEFAULT_PIPELINES[1]
    }

    private fun ensureLtMigrated(prefs: android.content.SharedPreferences) {
        if (!prefs.getBoolean(KEY_MIGRATED_LT_SLOT4_ONLY, false)) {
            val editor = prefs.edit().putBoolean(KEY_MIGRATED_LT_SLOT4_ONLY, true)
            for (i in 0 until 5) {
                if (i == 3) continue
                val key = slotKey(i, "lt_url")
                val existing = prefs.getString(key, null)?.trim()
                if (existing == SlotSettings.DEFAULT_LOWER_THIRD_URL) {
                    editor.putString(key, "")
                }
            }
            editor.apply()
        }

        if (!prefs.getBoolean(KEY_MIGRATED_SLOT1_OBS_TIMER_V1, false)) {
            val editor = prefs.edit().putBoolean(KEY_MIGRATED_SLOT1_OBS_TIMER_V1, true)
            if (prefs.getString(slotKey(0, "obs_pipeline"), null).isNullOrBlank()) {
                editor.putString(slotKey(0, "obs_pipeline"), slot2DefaultPipeline(prefs))
            }
            if (prefs.getString(slotKey(0, "lt_url"), null).isNullOrBlank()) {
                editor.putString(slotKey(0, "lt_url"), SlotSettings.SLOT1_LOWER_THIRD_URL)
            }
            editor.apply()
        }

        if (!prefs.getBoolean(KEY_MIGRATED_REGULAR_DISPLAY_V1, false)) {
            val editor = prefs.edit()
                .putBoolean(KEY_MIGRATED_REGULAR_DISPLAY_V1, true)
                .putBoolean(KEY_SHOW_TIMER, false)
                .putString(KEY_OBS_WS_PASSWORD, "")
            for (i in 0 until 5) {
                editor.putBoolean(slotKey(i, "obs_ws_enabled"), false)
            }
            editor.apply()
        }
    }

    fun loadCommonObs(context: Context): CommonObsSettings {
        val prefs = context.getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)
        ensureLtMigrated(prefs)
        val obsWsHost = prefs.getString(KEY_OBS_WS_HOST, CommonObsSettings.DEFAULT_OBS_WS_HOST)
            ?.trim()
            .orEmpty()
        val obsWsPort = prefs.getInt(KEY_OBS_WS_PORT, CommonObsSettings.DEFAULT_OBS_WS_PORT)
            .coerceIn(1, 65535)
        val obsWsPassword = if (prefs.contains(KEY_OBS_WS_PASSWORD)) {
            prefs.getString(KEY_OBS_WS_PASSWORD, "").orEmpty()
        } else {
            CommonObsSettings.DEFAULT_OBS_WS_PASSWORD
        }
        val showTimer = prefs.getBoolean(KEY_SHOW_TIMER, false)
        return CommonObsSettings(
            obsWsHost = obsWsHost,
            obsWsPort = obsWsPort,
            obsWsPassword = obsWsPassword,
            showTimer = showTimer
        )
    }

    fun saveCommonObs(context: Context, settings: CommonObsSettings): CommonObsSettings {
        val sanitized = settings.copy(
            obsWsHost = settings.obsWsHost.trim(),
            obsWsPort = settings.obsWsPort.coerceIn(1, 65535)
        )
        context.getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_OBS_WS_HOST, sanitized.obsWsHost)
            .putInt(KEY_OBS_WS_PORT, sanitized.obsWsPort)
            .putString(KEY_OBS_WS_PASSWORD, sanitized.obsWsPassword)
            .putBoolean(KEY_SHOW_TIMER, sanitized.showTimer)
            .apply()
        return sanitized
    }

    fun loadSlot(context: Context, slotIndex: Int): SlotSettings {
        val prefs = context.getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)
        ensureLtMigrated(prefs)
        val ltUrlKey = slotKey(slotIndex, "lt_url")
        val url = cleanSingleLine(
            if (prefs.contains(ltUrlKey)) {
                prefs.getString(ltUrlKey, "").orEmpty()
            } else if (slotIndex == 0) {
                SlotSettings.SLOT1_LOWER_THIRD_URL
            } else if (slotIndex == 3) {
                SlotSettings.DEFAULT_LOWER_THIRD_URL
            } else {
                ""
            }
        )
        val heightPct = prefs.getInt(slotKey(slotIndex, "lt_height_pct"), SlotSettings.DEFAULT_LT_HEIGHT_PERCENT)
            .coerceIn(SlotSettings.MIN_LT_HEIGHT_PERCENT, SlotSettings.MAX_LT_HEIGHT_PERCENT)
        val scalePct = prefs.getInt(slotKey(slotIndex, "lt_scale_pct"), SlotSettings.DEFAULT_LT_SCALE_PERCENT)
            .coerceIn(SlotSettings.MIN_LT_SCALE_PERCENT, SlotSettings.MAX_LT_SCALE_PERCENT)
        val ltEnabled = prefs.getBoolean(slotKey(slotIndex, "lt_enabled"), false)
        val obsPipelineKey = slotKey(slotIndex, "obs_pipeline")
        val obsPipeline = cleanSingleLine(
            if (prefs.contains(obsPipelineKey)) {
                prefs.getString(obsPipelineKey, "").orEmpty()
            } else if (slotIndex == 0) {
                slot2DefaultPipeline(prefs)
            } else if (slotIndex == 3) {
                MainActivity.DEFAULT_PIPELINES[4]
            } else {
                ""
            }
        )
        val obsWsEnabled = prefs.getBoolean(slotKey(slotIndex, "obs_ws_enabled"), false)
        val rawMode = prefs.getString(slotKey(slotIndex, "obs_monitor_mode"), null)
        val obsMonitorMode = if (rawMode == SlotSettings.MONITOR_MODE_SCENE) {
            SlotSettings.MONITOR_MODE_SCENE
        } else {
            SlotSettings.MONITOR_MODE_PROGRAM
        }
        val legacyScene = cleanSingleLine(prefs.getString(slotKey(slotIndex, "obs_direct_scenes"), "").orEmpty())
        val obsMonitorScene = cleanSingleLine(
            prefs.getString(slotKey(slotIndex, "obs_monitor_scene"), null) ?: legacyScene
        )
        val keepBothLive = prefs.getBoolean(slotKey(slotIndex, "keep_both_live"), false)

        return SlotSettings(
            lowerThirdUrl = url,
            lowerThirdHeightPercent = heightPct,
            lowerThirdScalePercent = scalePct,
            lowerThirdEnabled = ltEnabled,
            obsPipeline = obsPipeline,
            obsWsEnabled = obsWsEnabled,
            obsMonitorMode = obsMonitorMode,
            obsMonitorScene = obsMonitorScene,
            keepBothPipelinesLive = keepBothLive
        )
    }

    fun saveSlot(context: Context, slotIndex: Int, settings: SlotSettings): SlotSettings {
        val sanitizedMode = if (settings.obsMonitorMode == SlotSettings.MONITOR_MODE_SCENE) {
            SlotSettings.MONITOR_MODE_SCENE
        } else {
            SlotSettings.MONITOR_MODE_PROGRAM
        }
        val sanitized = settings.copy(
            lowerThirdUrl = cleanSingleLine(settings.lowerThirdUrl),
            lowerThirdHeightPercent = settings.lowerThirdHeightPercent.coerceIn(
                SlotSettings.MIN_LT_HEIGHT_PERCENT,
                SlotSettings.MAX_LT_HEIGHT_PERCENT
            ),
            lowerThirdScalePercent = settings.lowerThirdScalePercent.coerceIn(
                SlotSettings.MIN_LT_SCALE_PERCENT,
                SlotSettings.MAX_LT_SCALE_PERCENT
            ),
            obsPipeline = cleanSingleLine(settings.obsPipeline),
            obsMonitorMode = sanitizedMode,
            obsMonitorScene = cleanSingleLine(settings.obsMonitorScene)
        )
        val prefs = context.getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)
        ensureLtMigrated(prefs)
        prefs.edit()
            .putString(slotKey(slotIndex, "lt_url"), sanitized.lowerThirdUrl)
            .putInt(slotKey(slotIndex, "lt_height_pct"), sanitized.lowerThirdHeightPercent)
            .putInt(slotKey(slotIndex, "lt_scale_pct"), sanitized.lowerThirdScalePercent)
            .putBoolean(slotKey(slotIndex, "lt_enabled"), sanitized.lowerThirdEnabled)
            .putString(slotKey(slotIndex, "obs_pipeline"), sanitized.obsPipeline)
            .putBoolean(slotKey(slotIndex, "obs_ws_enabled"), sanitized.obsWsEnabled)
            .putString(slotKey(slotIndex, "obs_monitor_mode"), sanitized.obsMonitorMode)
            .putString(slotKey(slotIndex, "obs_monitor_scene"), sanitized.obsMonitorScene)
            .putBoolean(slotKey(slotIndex, "keep_both_live"), sanitized.keepBothPipelinesLive)
            .apply()
        return sanitized
    }

    fun isLowerThirdEnabled(context: Context, slotIndex: Int): Boolean {
        return context.getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(slotKey(slotIndex, "lt_enabled"), false)
    }

    fun setLowerThirdEnabled(context: Context, slotIndex: Int, enabled: Boolean) {
        context.getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(slotKey(slotIndex, "lt_enabled"), enabled)
            .apply()
    }

    private fun cleanSingleLine(value: String): String {
        return value.replace("\r", " ").replace("\n", " ").trim()
    }
}

object PlayerSettingsDialog {

    private class SettingsWheelDrawable(
        private val color: Int,
        private val sizePx: Int
    ) : Drawable() {
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = this@SettingsWheelDrawable.color
            style = Paint.Style.STROKE
            strokeWidth = sizePx * 0.16f
        }
        private val toothPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = this@SettingsWheelDrawable.color
            style = Paint.Style.STROKE
            strokeWidth = sizePx * 0.14f
            strokeCap = Paint.Cap.ROUND
        }

        override fun getIntrinsicWidth(): Int = sizePx
        override fun getIntrinsicHeight(): Int = sizePx

        override fun draw(canvas: Canvas) {
            val b = bounds
            val cx = b.exactCenterX()
            val cy = b.exactCenterY()
            val radius = (minOf(b.width(), b.height()) * 0.5f).coerceAtLeast(4f)
            val ringR = radius * 0.50f
            val innerTooth = radius * 0.62f
            val outerTooth = radius * 0.86f

            canvas.drawCircle(cx, cy, ringR, ringPaint)
            for (i in 0 until 8) {
                val angle = (i * Math.PI / 4.0)
                val cosA = cos(angle).toFloat()
                val sinA = sin(angle).toFloat()
                canvas.drawLine(
                    cx + innerTooth * cosA,
                    cy + innerTooth * sinA,
                    cx + outerTooth * cosA,
                    cy + outerTooth * sinA,
                    toothPaint
                )
            }
        }

        override fun setAlpha(alpha: Int) {
            ringPaint.alpha = alpha
            toothPaint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            ringPaint.colorFilter = colorFilter
            toothPaint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    fun createSettingsWheelIconStateList(sizePx: Int): StateListDrawable {
        val blackWheel = SettingsWheelDrawable(Color.BLACK, sizePx)
        val whiteWheel = SettingsWheelDrawable(Color.WHITE, sizePx)
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), blackWheel)
            addState(intArrayOf(android.R.attr.state_focused), blackWheel)
            addState(intArrayOf(), whiteWheel)
        }
    }

    fun createRowSettingsWheelButton(
        context: Context,
        density: Float,
        backgroundDrawable: Drawable,
        contentDesc: String,
        onClick: () -> Unit
    ): ImageButton {
        val iconSizePx = (22 * density).toInt().coerceAtLeast(18)
        return ImageButton(context).apply {
            id = View.generateViewId()
            contentDescription = contentDesc
            scaleType = ImageView.ScaleType.CENTER
            background = backgroundDrawable
            setImageDrawable(createSettingsWheelIconStateList(iconSizePx))
            val hPad = (12 * density).toInt()
            val vPad = (6 * density).toInt()
            setPadding(hPad, vPad, hPad, vPad)
            minimumWidth = (48 * density).toInt()
            minimumHeight = (48 * density).toInt()
            isFocusable = true
            setOnClickListener { onClick() }
        }
    }

    fun showCommonObsDialog(
        activity: Activity,
        onSaved: (CommonObsSettings) -> Unit = {},
        onDismissed: (() -> Unit)? = null
    ): Dialog {
        val initial = PlayerSettingsStore.loadCommonObs(activity)
        val density = activity.resources.displayMetrics.density
        val pad = (12 * density).toInt()
        val gap = (8 * density).toInt()

        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setCanceledOnTouchOutside(true)

        val card = createDialogCard(activity, isLivePlayerOverlay = false, density = density, pad = pad)

        card.addView(TextView(activity).apply {
            text = "OBS Settings (Common)"
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, gap)
        })

        val form = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        form.addView(createSectionHeader(activity, "OBS WEBSOCKET SERVER", density, topPad = 0))

        val hostPortRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val hostCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 2f).apply {
                marginEnd = gap
            }
        }
        hostCol.addView(createFieldLabel(activity, "OBS Host / IP", density))
        val obsHostInput = createEditText(
            activity = activity,
            initialText = initial.obsWsHost,
            hint = CommonObsSettings.DEFAULT_OBS_WS_HOST,
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI,
            singleLine = true,
            density = density
        )
        hostCol.addView(obsHostInput)

        val portCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        portCol.addView(createFieldLabel(activity, "Port", density))
        val obsPortInput = createEditText(
            activity = activity,
            initialText = initial.obsWsPort.toString(),
            hint = CommonObsSettings.DEFAULT_OBS_WS_PORT.toString(),
            inputType = InputType.TYPE_CLASS_NUMBER,
            singleLine = true,
            density = density
        )
        portCol.addView(obsPortInput)

        hostPortRow.addView(hostCol)
        hostPortRow.addView(portCol)
        form.addView(hostPortRow)

        form.addView(createFieldLabel(activity, "WebSocket Password (optional)", density))
        val obsPasswordInput = createEditText(
            activity = activity,
            initialText = initial.obsWsPassword,
            hint = "Leave blank if OBS auth is off",
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            singleLine = true,
            density = density
        )
        form.addView(obsPasswordInput)

        form.addView(createSectionHeader(activity, "LATENCY TEST", density, topPad = pad))
        val showTimerCheck = CheckBox(activity).apply {
            text = "show timer"
            isChecked = initial.showTimer
            setTextColor(Color.WHITE)
            textSize = 16f
            isFocusable = true
            background = createMainInputBackground(density)
            setPadding((10 * density).toInt(), (8 * density).toInt(), (10 * density).toInt(), (8 * density).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        form.addView(showTimerCheck)

        val scrollView = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            addView(form)
        }
        card.addView(scrollView)

        val actionsRow = createActionsRow(
            activity = activity,
            density = density,
            pad = pad,
            gap = gap,
            onCancel = { dialog.dismiss() },
            onSave = {
                val parsedPort = obsPortInput.text.toString().trim().toIntOrNull()
                    ?: CommonObsSettings.DEFAULT_OBS_WS_PORT
                val updated = PlayerSettingsStore.saveCommonObs(
                    activity,
                    CommonObsSettings(
                        obsWsHost = obsHostInput.text.toString(),
                        obsWsPort = parsedPort,
                        obsWsPassword = obsPasswordInput.text.toString(),
                        showTimer = showTimerCheck.isChecked
                    )
                )
                onSaved(updated)
                dialog.dismiss()
            }
        )
        card.addView(actionsRow)

        dialog.setContentView(card)
        dialog.setOnDismissListener { onDismissed?.invoke() }
        configureDialogWindow(activity, dialog, density, isLivePlayerOverlay = false, heightFraction = 0.72f)
        dialog.show()
        return dialog
    }

    fun showSlotDialog(
        activity: Activity,
        slotIndex: Int,
        isLivePlayerOverlay: Boolean = false,
        onLiveLowerThirdPreview: ((heightPercent: Int, scalePercent: Int) -> Unit)? = null,
        onSaved: (SlotSettings) -> Unit,
        onDismissed: (() -> Unit)? = null
    ): Dialog {
        val initial = PlayerSettingsStore.loadSlot(activity, slotIndex)
        var heightPct = initial.lowerThirdHeightPercent
        var scalePct = initial.lowerThirdScalePercent
        var saved = false

        val density = activity.resources.displayMetrics.density
        val pad = (12 * density).toInt()
        val gap = (8 * density).toInt()

        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setCanceledOnTouchOutside(true)

        val card = createDialogCard(activity, isLivePlayerOverlay, density, pad)

        card.addView(TextView(activity).apply {
            text = "Slot ${slotIndex + 1} Settings"
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, gap)
        })

        val form = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        // Section 1: Lower Third (VerseView)
        form.addView(createSectionHeader(activity, "LOWER THIRD (VERSEVIEW)", density, topPad = 0))

        val heightValueView = createStepperValueText(activity, "$heightPct%", density)
        val scaleValueView = createStepperValueText(activity, "$scalePct%", density)

        form.addView(
            createStepperRow(
                activity = activity,
                label = "Bottom Height",
                valueView = heightValueView,
                density = density,
                onMinus = {
                    heightPct = (heightPct - SlotSettings.LT_HEIGHT_STEP)
                        .coerceAtLeast(SlotSettings.MIN_LT_HEIGHT_PERCENT)
                    heightValueView.text = "$heightPct%"
                    onLiveLowerThirdPreview?.invoke(heightPct, scalePct)
                },
                onPlus = {
                    heightPct = (heightPct + SlotSettings.LT_HEIGHT_STEP)
                        .coerceAtMost(SlotSettings.MAX_LT_HEIGHT_PERCENT)
                    heightValueView.text = "$heightPct%"
                    onLiveLowerThirdPreview?.invoke(heightPct, scalePct)
                }
            )
        )

        form.addView(
            createStepperRow(
                activity = activity,
                label = "View Scale",
                valueView = scaleValueView,
                density = density,
                onMinus = {
                    scalePct = (scalePct - SlotSettings.LT_SCALE_STEP)
                        .coerceAtLeast(SlotSettings.MIN_LT_SCALE_PERCENT)
                    scaleValueView.text = "$scalePct%"
                    onLiveLowerThirdPreview?.invoke(heightPct, scalePct)
                },
                onPlus = {
                    scalePct = (scalePct + SlotSettings.LT_SCALE_STEP)
                        .coerceAtMost(SlotSettings.MAX_LT_SCALE_PERCENT)
                    scaleValueView.text = "$scalePct%"
                    onLiveLowerThirdPreview?.invoke(heightPct, scalePct)
                }
            )
        )

        form.addView(createFieldLabel(activity, "Lower Third URL", density))
        val ltUrlInput = createEditText(
            activity = activity,
            initialText = initial.lowerThirdUrl,
            hint = "Optional URL (leave blank to hide LT button)",
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI,
            singleLine = true,
            density = density
        )
        form.addView(ltUrlInput)

        // Section 2: Per-Slot OBS Auto-Switch & Fallback Pipeline
        form.addView(createSectionHeader(activity, "OBS SWITCHING (SLOT ${slotIndex + 1})", density, topPad = pad))
        val obsWsEnabledCheck = CheckBox(activity).apply {
            text = "Enable OBS WebSocket auto-switch"
            isChecked = initial.obsWsEnabled
            setTextColor(Color.WHITE)
            textSize = 16f
            isFocusable = true
            background = createMainInputBackground(density)
            setPadding((10 * density).toInt(), (8 * density).toInt(), (10 * density).toInt(), (8 * density).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = gap
            }
        }
        form.addView(obsWsEnabledCheck)

        var selectedMonitorMode = initial.obsMonitorMode
        form.addView(createFieldLabel(activity, "OBS Monitoring Type", density))

        val sceneFieldContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (selectedMonitorMode == SlotSettings.MONITOR_MODE_SCENE) View.VISIBLE else View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        sceneFieldContainer.addView(createFieldLabel(activity, "Named Scene to Monitor", density))
        val obsSceneInput = createEditText(
            activity = activity,
            initialText = initial.obsMonitorScene,
            hint = "e.g. Camera 1",
            inputType = InputType.TYPE_CLASS_TEXT,
            singleLine = true,
            density = density
        )
        sceneFieldContainer.addView(obsSceneInput)

        val modeLabels = arrayOf("Program Output", "Named Scene")
        val modeAdapter = object : ArrayAdapter<String>(activity, android.R.layout.simple_spinner_item, modeLabels) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val tv = (convertView as? TextView) ?: TextView(activity)
                tv.text = getItem(position)
                tv.textSize = 16f
                tv.setTextColor(Color.WHITE)
                tv.setPadding((12 * density).toInt(), (8 * density).toInt(), (12 * density).toInt(), (8 * density).toInt())
                return tv
            }

            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
                val tv = (convertView as? TextView) ?: TextView(activity)
                tv.text = getItem(position)
                tv.textSize = 16f
                tv.setTextColor(Color.WHITE)
                tv.setBackgroundColor(Color.parseColor("#FF242424"))
                tv.setPadding((14 * density).toInt(), (12 * density).toInt(), (14 * density).toInt(), (12 * density).toInt())
                return tv
            }
        }
        val monitorModeSpinner = Spinner(activity, Spinner.MODE_DROPDOWN).apply {
            adapter = modeAdapter
            setSelection(if (selectedMonitorMode == SlotSettings.MONITOR_MODE_SCENE) 1 else 0, false)
            background = createMainInputBackground(density)
            setPopupBackgroundDrawable(ColorDrawable(Color.parseColor("#FF242424")))
            isFocusable = true
            minimumHeight = (44 * density).toInt()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = gap
            }
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    selectedMonitorMode = if (position == 1) {
                        SlotSettings.MONITOR_MODE_SCENE
                    } else {
                        SlotSettings.MONITOR_MODE_PROGRAM
                    }
                    sceneFieldContainer.visibility =
                        if (selectedMonitorMode == SlotSettings.MONITOR_MODE_SCENE) View.VISIBLE else View.GONE
                }

                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        }
        form.addView(monitorModeSpinner)
        form.addView(sceneFieldContainer)

        form.addView(createFieldLabel(activity, "OBS Fallback Pipeline (leave blank to disable switching)", density))
        val obsPipelineInput = createEditText(
            activity = activity,
            initialText = initial.obsPipeline,
            hint = "rtspsrc location=\"rtsp://192.168.0.107:8552/live\" latency=0 ...",
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE,
            singleLine = false,
            density = density
        ).apply {
            minLines = 2
            maxLines = 4
        }
        form.addView(obsPipelineInput)

        val keepBothLiveCheck = CheckBox(activity).apply {
            text = "Keep both pipelines live (surface switch only)"
            isChecked = initial.keepBothPipelinesLive
            setTextColor(Color.WHITE)
            textSize = 16f
            isFocusable = true
            background = createMainInputBackground(density)
            setPadding((10 * density).toInt(), (8 * density).toInt(), (10 * density).toInt(), (8 * density).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = gap
            }
        }
        form.addView(keepBothLiveCheck)

        val scrollView = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            addView(form)
        }
        card.addView(scrollView)

        val actionsRow = createActionsRow(
            activity = activity,
            density = density,
            pad = pad,
            gap = gap,
            onCancel = { dialog.dismiss() },
            onSave = {
                val latestLtEnabled = PlayerSettingsStore.isLowerThirdEnabled(activity, slotIndex)
                val updated = PlayerSettingsStore.saveSlot(
                    activity,
                    slotIndex,
                    SlotSettings(
                        lowerThirdUrl = ltUrlInput.text.toString(),
                        lowerThirdHeightPercent = heightPct,
                        lowerThirdScalePercent = scalePct,
                        lowerThirdEnabled = latestLtEnabled,
                        obsPipeline = obsPipelineInput.text.toString(),
                        obsWsEnabled = obsWsEnabledCheck.isChecked,
                        obsMonitorMode = selectedMonitorMode,
                        obsMonitorScene = obsSceneInput.text.toString(),
                        keepBothPipelinesLive = keepBothLiveCheck.isChecked
                    )
                )
                saved = true
                onSaved(updated)
                dialog.dismiss()
            }
        )
        card.addView(actionsRow)

        dialog.setContentView(card)
        dialog.setOnDismissListener {
            if (!saved) {
                onLiveLowerThirdPreview?.invoke(initial.lowerThirdHeightPercent, initial.lowerThirdScalePercent)
            }
            onDismissed?.invoke()
        }
        configureDialogWindow(
            activity = activity,
            dialog = dialog,
            density = density,
            isLivePlayerOverlay = isLivePlayerOverlay,
            heightFraction = if (isLivePlayerOverlay) 0.58f else 0.88f
        )
        dialog.show()
        return dialog
    }

    private fun createDialogCard(
        activity: Activity,
        isLivePlayerOverlay: Boolean,
        density: Float,
        pad: Int
    ): LinearLayout {
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply {
                setColor(Color.parseColor(if (isLivePlayerOverlay) "#E6121212" else "#F2121212"))
                setStroke((1 * density).toInt(), Color.parseColor("#FF666666"))
                cornerRadius = 8 * density
            }
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
    }

    private fun createActionsRow(
        activity: Activity,
        density: Float,
        pad: Int,
        gap: Int,
        onCancel: () -> Unit,
        onSave: () -> Unit
    ): LinearLayout {
        return LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = pad
            }

            addView(createActionButton(activity, "Cancel", density).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginEnd = gap
                }
                setOnClickListener { onCancel() }
            })

            addView(createActionButton(activity, "Save", density).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                setOnClickListener { onSave() }
            })
        }
    }

    @Suppress("DEPRECATION")
    private fun configureDialogWindow(
        activity: Activity,
        dialog: Dialog,
        density: Float,
        isLivePlayerOverlay: Boolean,
        heightFraction: Float
    ) {
        dialog.window?.let { win ->
            win.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            val dm = activity.resources.displayMetrics
            val maxW = (dm.widthPixels * 0.92f).toInt().coerceAtMost((620 * density).toInt())
            val maxH = if (isLivePlayerOverlay) {
                (dm.heightPixels * heightFraction).toInt().coerceAtLeast((240 * density).toInt())
            } else {
                (dm.heightPixels * heightFraction).toInt()
            }
            win.setLayout(maxW, maxH)
            if (isLivePlayerOverlay) {
                win.setDimAmount(0.20f)
                win.setGravity(Gravity.TOP or Gravity.CENTER_HORIZONTAL)
                win.attributes = win.attributes.apply {
                    y = (16 * density).toInt()
                }
            } else {
                win.setGravity(Gravity.CENTER)
            }
            win.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
    }

    private fun createSectionHeader(context: Context, title: String, density: Float, topPad: Int): TextView {
        return TextView(context).apply {
            text = title
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#FF80CBC4"))
            setPadding(0, topPad, 0, (6 * density).toInt())
        }
    }

    private fun createFieldLabel(context: Context, label: String, density: Float): TextView {
        return TextView(context).apply {
            text = label
            textSize = 14f
            setTextColor(Color.parseColor("#FFD0D8DC"))
            setPadding(0, (4 * density).toInt(), 0, (4 * density).toInt())
        }
    }

    private fun createStepperValueText(context: Context, text: String, density: Float): TextView {
        return TextView(context).apply {
            this.text = text
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            minWidth = (56 * density).toInt()
        }
    }

    private fun createStepperRow(
        activity: Activity,
        label: String,
        valueView: TextView,
        density: Float,
        onMinus: () -> Unit,
        onPlus: () -> Unit
    ): LinearLayout {
        val gap = (6 * density).toInt()
        val btnW = (44 * density).toInt()
        val btnH = (38 * density).toInt()
        val btnPadH = (6 * density).toInt()
        val btnPadV = (2 * density).toInt()
        return LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = (8 * density).toInt()
            }

            val labelView = TextView(activity).apply {
                text = label
                textSize = 16f
                setTextColor(Color.WHITE)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }

            val minusBtn = createActionButton(activity, "-", density).apply {
                textSize = 18f
                gravity = Gravity.CENTER
                minimumWidth = 0
                minimumHeight = 0
                minWidth = btnW
                minHeight = btnH
                setPadding(btnPadH, btnPadV, btnPadH, btnPadV)
                layoutParams = LinearLayout.LayoutParams(btnW, btnH)
                setOnClickListener { onMinus() }
            }

            val plusBtn = createActionButton(activity, "+", density).apply {
                textSize = 18f
                gravity = Gravity.CENTER
                minimumWidth = 0
                minimumHeight = 0
                minWidth = btnW
                minHeight = btnH
                setPadding(btnPadH, btnPadV, btnPadH, btnPadV)
                layoutParams = LinearLayout.LayoutParams(btnW, btnH).apply {
                    marginStart = gap
                }
                setOnClickListener { onPlus() }
            }

            valueView.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = gap
            }

            addView(labelView)
            addView(minusBtn)
            addView(valueView)
            addView(plusBtn)
        }
    }

    private fun createEditText(
        activity: Activity,
        initialText: String,
        hint: String,
        inputType: Int,
        singleLine: Boolean,
        density: Float
    ): EditText {
        val padH = (12 * density).toInt()
        val padV = (8 * density).toInt()
        return EditText(activity).apply {
            setText(initialText)
            this.hint = hint
            setHintTextColor(Color.parseColor("#FF78909C"))
            setTextColor(Color.WHITE)
            textSize = 16f
            this.inputType = inputType
            isSingleLine = singleLine
            if (!singleLine) {
                setHorizontallyScrolling(false)
                gravity = Gravity.TOP or Gravity.START
            }
            background = createMainInputBackground(density)
            setPadding(padH, padV, padH, padV)
            isFocusable = true
            isFocusableInTouchMode = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = (8 * density).toInt()
            }
        }
    }

    private fun createActionButton(
        context: Context,
        label: String,
        density: Float
    ): Button {
        return Button(context).apply {
            text = label
            isAllCaps = false
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            isFocusable = true
            minimumHeight = (44 * density).toInt()
            minimumWidth = (80 * density).toInt()
            setPadding((16 * density).toInt(), (8 * density).toInt(), (16 * density).toInt(), (8 * density).toInt())
            setTextColor(createMainButtonTextColors())
            background = createMainButtonBackground(density)
        }
    }

    fun createMainButtonBackground(density: Float): StateListDrawable {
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

    fun createMainButtonTextColors(): ColorStateList {
        return ColorStateList(
            arrayOf(
                intArrayOf(android.R.attr.state_pressed),
                intArrayOf(android.R.attr.state_focused),
                intArrayOf()
            ),
            intArrayOf(Color.BLACK, Color.BLACK, Color.WHITE)
        )
    }

    fun createMainInputBackground(density: Float): StateListDrawable {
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
