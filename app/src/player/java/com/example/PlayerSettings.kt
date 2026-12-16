package com.example

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

data class PlayerSettings(
    val lowerThirdUrl: String = DEFAULT_LOWER_THIRD_URL,
    val lowerThirdHeightPercent: Int = DEFAULT_LT_HEIGHT_PERCENT,
    val lowerThirdScalePercent: Int = DEFAULT_LT_SCALE_PERCENT,
    val obsPipeline: String = "",
    val obsWsEnabled: Boolean = false,
    val obsWsHost: String = DEFAULT_OBS_WS_HOST,
    val obsWsPort: Int = DEFAULT_OBS_WS_PORT,
    val obsWsPassword: String = "",
    val obsDirectScenes: String = ""
) {
    companion object {
        const val DEFAULT_LOWER_THIRD_URL = "https://verseviewserver.onrender.com/obs/2"
        const val DEFAULT_LT_HEIGHT_PERCENT = 35
        const val MIN_LT_HEIGHT_PERCENT = 15
        const val MAX_LT_HEIGHT_PERCENT = 100
        const val LT_HEIGHT_STEP = 5

        const val DEFAULT_LT_SCALE_PERCENT = 100
        const val MIN_LT_SCALE_PERCENT = 25
        const val MAX_LT_SCALE_PERCENT = 200
        const val LT_SCALE_STEP = 5

        const val DEFAULT_OBS_WS_HOST = "192.168.0.107"
        const val DEFAULT_OBS_WS_PORT = 4455
    }
}

object PlayerSettingsStore {
    private const val KEY_LT_URL = "settings_lt_url"
    private const val KEY_LT_HEIGHT_PCT = "settings_lt_height_pct"
    private const val KEY_LT_SCALE_PCT = "settings_lt_scale_pct"
    private const val KEY_OBS_PIPELINE = "settings_obs_pipeline"
    private const val KEY_OBS_WS_ENABLED = "settings_obs_ws_enabled"
    private const val KEY_OBS_WS_HOST = "settings_obs_ws_host"
    private const val KEY_OBS_WS_PORT = "settings_obs_ws_port"
    private const val KEY_OBS_WS_PASSWORD = "settings_obs_ws_password"
    private const val KEY_OBS_DIRECT_SCENES = "settings_obs_direct_scenes"

    fun load(context: Context): PlayerSettings {
        val prefs = context.getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)
        val url = prefs.getString(KEY_LT_URL, null)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: PlayerSettings.DEFAULT_LOWER_THIRD_URL
        val heightPct = prefs.getInt(KEY_LT_HEIGHT_PCT, PlayerSettings.DEFAULT_LT_HEIGHT_PERCENT)
            .coerceIn(PlayerSettings.MIN_LT_HEIGHT_PERCENT, PlayerSettings.MAX_LT_HEIGHT_PERCENT)
        val scalePct = prefs.getInt(KEY_LT_SCALE_PCT, PlayerSettings.DEFAULT_LT_SCALE_PERCENT)
            .coerceIn(PlayerSettings.MIN_LT_SCALE_PERCENT, PlayerSettings.MAX_LT_SCALE_PERCENT)
        val obsPipeline = cleanSingleLine(prefs.getString(KEY_OBS_PIPELINE, null).orEmpty())
        val obsWsEnabled = prefs.getBoolean(KEY_OBS_WS_ENABLED, false)
        val obsWsHost = prefs.getString(KEY_OBS_WS_HOST, PlayerSettings.DEFAULT_OBS_WS_HOST)
            ?.trim()
            .orEmpty()
        val obsWsPort = prefs.getInt(KEY_OBS_WS_PORT, PlayerSettings.DEFAULT_OBS_WS_PORT)
            .coerceIn(1, 65535)
        val obsWsPassword = prefs.getString(KEY_OBS_WS_PASSWORD, "").orEmpty()
        val obsDirectScenes = cleanSingleLine(prefs.getString(KEY_OBS_DIRECT_SCENES, "").orEmpty())

        return PlayerSettings(
            lowerThirdUrl = url,
            lowerThirdHeightPercent = heightPct,
            lowerThirdScalePercent = scalePct,
            obsPipeline = obsPipeline,
            obsWsEnabled = obsWsEnabled,
            obsWsHost = obsWsHost,
            obsWsPort = obsWsPort,
            obsWsPassword = obsWsPassword,
            obsDirectScenes = obsDirectScenes
        )
    }

    fun save(context: Context, settings: PlayerSettings): PlayerSettings {
        val sanitized = settings.copy(
            lowerThirdUrl = settings.lowerThirdUrl.trim().ifEmpty { PlayerSettings.DEFAULT_LOWER_THIRD_URL },
            lowerThirdHeightPercent = settings.lowerThirdHeightPercent.coerceIn(
                PlayerSettings.MIN_LT_HEIGHT_PERCENT,
                PlayerSettings.MAX_LT_HEIGHT_PERCENT
            ),
            lowerThirdScalePercent = settings.lowerThirdScalePercent.coerceIn(
                PlayerSettings.MIN_LT_SCALE_PERCENT,
                PlayerSettings.MAX_LT_SCALE_PERCENT
            ),
            obsPipeline = cleanSingleLine(settings.obsPipeline),
            obsWsHost = settings.obsWsHost.trim(),
            obsWsPort = settings.obsWsPort.coerceIn(1, 65535),
            obsDirectScenes = cleanSingleLine(settings.obsDirectScenes)
        )
        val prefs = context.getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putString(KEY_LT_URL, sanitized.lowerThirdUrl)
            .putInt(KEY_LT_HEIGHT_PCT, sanitized.lowerThirdHeightPercent)
            .putInt(KEY_LT_SCALE_PCT, sanitized.lowerThirdScalePercent)
            .putString(KEY_OBS_PIPELINE, sanitized.obsPipeline)
            .putBoolean(KEY_OBS_WS_ENABLED, sanitized.obsWsEnabled)
            .putString(KEY_OBS_WS_HOST, sanitized.obsWsHost)
            .putInt(KEY_OBS_WS_PORT, sanitized.obsWsPort)
            .putString(KEY_OBS_WS_PASSWORD, sanitized.obsWsPassword)
            .putString(KEY_OBS_DIRECT_SCENES, sanitized.obsDirectScenes)
            .apply()
        return sanitized
    }

    private fun cleanSingleLine(value: String): String {
        return value.replace("\r", " ").replace("\n", " ").trim()
    }
}

object PlayerSettingsDialog {

    fun show(
        activity: Activity,
        isLivePlayerOverlay: Boolean = false,
        onLiveLowerThirdPreview: ((heightPercent: Int, scalePercent: Int) -> Unit)? = null,
        onSaved: (PlayerSettings) -> Unit,
        onDismissed: (() -> Unit)? = null
    ): Dialog {
        val initial = PlayerSettingsStore.load(activity)
        var heightPct = initial.lowerThirdHeightPercent
        var scalePct = initial.lowerThirdScalePercent
        var saved = false

        val density = activity.resources.displayMetrics.density
        val pad = (12 * density).toInt()
        val gap = (8 * density).toInt()

        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setCanceledOnTouchOutside(true)

        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply {
                setColor(Color.parseColor(if (isLivePlayerOverlay) "#E010141A" else "#F210141A"))
                setStroke((1 * density).toInt(), Color.parseColor("#FF455A64"))
                cornerRadius = 10 * density
            }
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val titleView = TextView(activity).apply {
            text = "Player Settings"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, gap)
        }
        card.addView(titleView)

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

        val heightRow = createStepperRow(
            activity = activity,
            label = "Bottom Height",
            valueView = heightValueView,
            density = density,
            onMinus = {
                heightPct = (heightPct - PlayerSettings.LT_HEIGHT_STEP)
                    .coerceAtLeast(PlayerSettings.MIN_LT_HEIGHT_PERCENT)
                heightValueView.text = "$heightPct%"
                onLiveLowerThirdPreview?.invoke(heightPct, scalePct)
            },
            onPlus = {
                heightPct = (heightPct + PlayerSettings.LT_HEIGHT_STEP)
                    .coerceAtMost(PlayerSettings.MAX_LT_HEIGHT_PERCENT)
                heightValueView.text = "$heightPct%"
                onLiveLowerThirdPreview?.invoke(heightPct, scalePct)
            }
        )
        form.addView(heightRow)

        val scaleRow = createStepperRow(
            activity = activity,
            label = "View Scale",
            valueView = scaleValueView,
            density = density,
            onMinus = {
                scalePct = (scalePct - PlayerSettings.LT_SCALE_STEP)
                    .coerceAtLeast(PlayerSettings.MIN_LT_SCALE_PERCENT)
                scaleValueView.text = "$scalePct%"
                onLiveLowerThirdPreview?.invoke(heightPct, scalePct)
            },
            onPlus = {
                scalePct = (scalePct + PlayerSettings.LT_SCALE_STEP)
                    .coerceAtMost(PlayerSettings.MAX_LT_SCALE_PERCENT)
                scaleValueView.text = "$scalePct%"
                onLiveLowerThirdPreview?.invoke(heightPct, scalePct)
            }
        )
        form.addView(scaleRow)

        form.addView(createFieldLabel(activity, "Lower Third URL", density))
        val ltUrlInput = createEditText(
            activity = activity,
            initialText = initial.lowerThirdUrl,
            hint = PlayerSettings.DEFAULT_LOWER_THIRD_URL,
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI,
            singleLine = true,
            density = density
        )
        form.addView(ltUrlInput)

        // Section 2: OBS Fallback Pipeline
        form.addView(createSectionHeader(activity, "OBS FALLBACK PIPELINE", density, topPad = pad))
        form.addView(createFieldLabel(activity, "OBS Pipeline (main pipeline is Direct Camera; leave blank to use paired row)", density))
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

        // Section 3: OBS WebSocket
        form.addView(createSectionHeader(activity, "OBS WEBSOCKET (AUTO-SWITCH)", density, topPad = pad))
        val obsWsEnabledCheck = CheckBox(activity).apply {
            text = "Enable OBS WebSocket auto-switch"
            isChecked = initial.obsWsEnabled
            setTextColor(Color.WHITE)
            textSize = 13f
            isFocusable = true
            background = createInputBackground(density)
            setPadding((8 * density).toInt(), (6 * density).toInt(), (8 * density).toInt(), (6 * density).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = gap
            }
        }
        form.addView(obsWsEnabledCheck)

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
            hint = PlayerSettings.DEFAULT_OBS_WS_HOST,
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
            hint = PlayerSettings.DEFAULT_OBS_WS_PORT.toString(),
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

        form.addView(createFieldLabel(activity, "Direct Camera Scene Name(s) (comma-separated)", density))
        val obsScenesInput = createEditText(
            activity = activity,
            initialText = initial.obsDirectScenes,
            hint = "Camera 1, Pulpit",
            inputType = InputType.TYPE_CLASS_TEXT,
            singleLine = true,
            density = density
        )
        form.addView(obsScenesInput)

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

        val actionsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = pad
            }
        }

        val cancelBtn = createActionButton(activity, "Cancel", primary = false, density = density).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = gap
            }
            setOnClickListener {
                dialog.dismiss()
            }
        }

        val saveBtn = createActionButton(activity, "Save", primary = true, density = density).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener {
                val parsedPort = obsPortInput.text.toString().trim().toIntOrNull()
                    ?: PlayerSettings.DEFAULT_OBS_WS_PORT
                val updated = PlayerSettingsStore.save(
                    activity,
                    PlayerSettings(
                        lowerThirdUrl = ltUrlInput.text.toString(),
                        lowerThirdHeightPercent = heightPct,
                        lowerThirdScalePercent = scalePct,
                        obsPipeline = obsPipelineInput.text.toString(),
                        obsWsEnabled = obsWsEnabledCheck.isChecked,
                        obsWsHost = obsHostInput.text.toString(),
                        obsWsPort = parsedPort,
                        obsWsPassword = obsPasswordInput.text.toString(),
                        obsDirectScenes = obsScenesInput.text.toString()
                    )
                )
                saved = true
                onSaved(updated)
                dialog.dismiss()
            }
        }

        actionsRow.addView(cancelBtn)
        actionsRow.addView(saveBtn)
        card.addView(actionsRow)

        dialog.setContentView(card)
        dialog.setOnDismissListener {
            if (!saved) {
                onLiveLowerThirdPreview?.invoke(initial.lowerThirdHeightPercent, initial.lowerThirdScalePercent)
            }
            onDismissed?.invoke()
        }

        dialog.window?.let { win ->
            win.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            val dm = activity.resources.displayMetrics
            val maxW = (dm.widthPixels * 0.92f).toInt().coerceAtMost((620 * density).toInt())
            val maxH = if (isLivePlayerOverlay) {
                (dm.heightPixels * 0.58f).toInt().coerceAtLeast((240 * density).toInt())
            } else {
                (dm.heightPixels * 0.88f).toInt()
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

        dialog.show()
        return dialog
    }

    private fun createSectionHeader(context: Context, title: String, density: Float, topPad: Int): TextView {
        return TextView(context).apply {
            text = title
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#FF80CBC4"))
            setPadding(0, topPad, 0, (6 * density).toInt())
        }
    }

    private fun createFieldLabel(context: Context, label: String, density: Float): TextView {
        return TextView(context).apply {
            text = label
            textSize = 12f
            setTextColor(Color.parseColor("#FFB0BEC5"))
            setPadding(0, (2 * density).toInt(), 0, (4 * density).toInt())
        }
    }

    private fun createStepperValueText(context: Context, text: String, density: Float): TextView {
        return TextView(context).apply {
            this.text = text
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            minWidth = (64 * density).toInt()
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
                textSize = 14f
                setTextColor(Color.WHITE)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }

            val minusBtn = createActionButton(activity, "-", primary = false, density = density).apply {
                minWidth = (48 * density).toInt()
                minHeight = (40 * density).toInt()
                setOnClickListener { onMinus() }
            }

            val plusBtn = createActionButton(activity, "+", primary = false, density = density).apply {
                minWidth = (48 * density).toInt()
                minHeight = (40 * density).toInt()
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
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
        val padH = (10 * density).toInt()
        val padV = (8 * density).toInt()
        return EditText(activity).apply {
            setText(initialText)
            this.hint = hint
            setHintTextColor(Color.parseColor("#FF78909C"))
            setTextColor(Color.WHITE)
            textSize = 13f
            this.inputType = inputType
            isSingleLine = singleLine
            if (!singleLine) {
                setHorizontallyScrolling(false)
                gravity = Gravity.TOP or Gravity.START
            }
            background = createInputBackground(density)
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
        primary: Boolean,
        density: Float
    ): Button {
        return Button(context).apply {
            text = label
            isAllCaps = false
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            isFocusable = true
            minHeight = (40 * density).toInt()
            minWidth = (76 * density).toInt()
            setPadding((14 * density).toInt(), (6 * density).toInt(), (14 * density).toInt(), (6 * density).toInt())
            setTextColor(createButtonTextColors())
            background = createButtonBackground(density, primary)
        }
    }

    private fun createButtonBackground(density: Float, primary: Boolean): StateListDrawable {
        val radius = 6 * density
        val strokeFocused = (2 * density).toInt()
        val strokeNormal = (1 * density).toInt()

        val pressed = GradientDrawable().apply {
            setColor(Color.parseColor("#FFFF9100"))
            setStroke(strokeFocused, Color.WHITE)
            cornerRadius = radius
        }
        val focused = GradientDrawable().apply {
            setColor(if (primary) Color.parseColor("#FF00E676") else Color.parseColor("#FFFFD600"))
            setStroke(strokeFocused, Color.WHITE)
            cornerRadius = radius
        }
        val normal = GradientDrawable().apply {
            setColor(if (primary) Color.parseColor("#FF00A152") else Color.parseColor("#FF3A3A3A"))
            setStroke(strokeNormal, Color.parseColor(if (primary) "#FF69F0AE" else "#FF777777"))
            cornerRadius = radius
        }

        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), pressed)
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(), normal)
        }
    }

    private fun createButtonTextColors(): ColorStateList {
        return ColorStateList(
            arrayOf(
                intArrayOf(android.R.attr.state_pressed),
                intArrayOf(android.R.attr.state_focused),
                intArrayOf()
            ),
            intArrayOf(Color.BLACK, Color.BLACK, Color.WHITE)
        )
    }

    private fun createInputBackground(density: Float): StateListDrawable {
        val radius = 4 * density
        val strokeFocused = (2 * density).toInt()
        val strokeNormal = (1 * density).toInt()

        val focused = GradientDrawable().apply {
            setColor(Color.parseColor("#3300E5FF"))
            setStroke(strokeFocused, Color.parseColor("#FF00E5FF"))
            cornerRadius = radius
        }
        val normal = GradientDrawable().apply {
            setColor(Color.parseColor("#44000000"))
            setStroke(strokeNormal, Color.parseColor("#FF607D8B"))
            cornerRadius = radius
        }

        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(), normal)
        }
    }
}
