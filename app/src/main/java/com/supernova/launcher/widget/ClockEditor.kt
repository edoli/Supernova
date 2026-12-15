package com.supernova.launcher.widget

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.core.graphics.toColorInt
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import androidx.appcompat.widget.SwitchCompat
import com.supernova.launcher.R
import com.supernova.launcher.data.ClockSpec
import com.supernova.launcher.data.LauncherPrefs
import com.supernova.launcher.ui.dp
import com.supernova.launcher.ui.settings.ColorPick
import com.supernova.launcher.ui.settings.ColorSheet
import com.supernova.launcher.ui.showTracked
import com.supernova.launcher.ui.theme.PaletteFactory
import com.supernova.launcher.ui.theme.ThemeEngine
import java.time.ZoneId
import java.util.Locale

private fun Context.column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

@Suppress("MagicNumber") // Editor dimensions in dp, preview colors and slider limits.
internal class ClockEditor(
    private val context: Context,
    prefs: LauncherPrefs,
    initial: ClockSpec,
    private val widgetWidth: Int,
    private val widgetHeight: Int
) {
    private val widgetRadiusDp = WidgetCorners.clockOverrideDp(context, prefs)
    private val preview = ClockView(context, initial, widgetRadiusDp)
    private val controls = context.column()
    private val palette = PaletteFactory.resolve(
        context, prefs.paletteSource, prefs.paletteSeed, ThemeEngine.accentColor(context, prefs.accentColor)
    )
    private var draft: ClockSpec
        get() = preview.spec
        set(value) { preview.spec = value }

    private fun dp(value: Int) = context.dp(value)

    private lateinit var fontPicker: ClockFontPicker

    fun show(fonts: ClockFontPicker, save: (ClockSpec) -> Unit) {
        fontPicker = fonts
        val root = context.column()
        val stage = FrameLayout(context).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR, intArrayOf(0xFF59677A.toInt(), 0xFF273143.toInt())
            ).apply { cornerRadius = dp(18).toFloat() }
            addView(preview, FrameLayout.LayoutParams(1, 1, Gravity.CENTER))
            addOnLayoutChangeListener { view, _, _, _, _, _, _, _, _ ->
                val fit = minOf((view.width - dp(16)) / widgetWidth.coerceAtLeast(1).toFloat(),
                    (view.height - dp(16)) / widgetHeight.coerceAtLeast(1).toFloat())
                val params = preview.layoutParams
                preview.radiusScale = fit.coerceAtLeast(0f)
                val w = (widgetWidth * fit).toInt().coerceAtLeast(1)
                val h = (widgetHeight * fit).toInt().coerceAtLeast(1)
                if (params.width != w || params.height != h) {
                    params.width = w
                    params.height = h
                    preview.layoutParams = params
                }
            }
        }
        root.addView(stage, LinearLayout.LayoutParams(
            MATCH_PARENT, minOf(dp(156), context.resources.displayMetrics.heightPixels / 5)
        ).apply { setMargins(dp(20), dp(12), dp(20), dp(8)) })
        controls.setPadding(dp(24), 0, dp(24), dp(8))
        root.addView(ScrollView(context).apply { addView(controls) }, MATCH_PARENT, WRAP_CONTENT)
        buildControls()
        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(R.string.clock_title)
            .setView(root)
            .setNegativeButton(R.string.cancel, null)
            .setNeutralButton(R.string.reset, null)
            .setPositiveButton(R.string.save) { _, _ -> save(draft) }
            .showTracked()
        dialog.getButton(android.content.DialogInterface.BUTTON_NEUTRAL).setOnClickListener {
            draft = ClockPreset.entries.first { it.spec.face == draft.face }.spec
            buildControls()
        }
    }

    private fun buildControls() {
        controls.removeAllViews()
        toggle(R.string.clock_show_time, draft.showTime) {
            draft = draft.copy(showTime = it)
            buildControls()
        }
        if (draft.showTime) {
            choice(R.string.clock_face, ClockPreset.entries.map { context.getString(it.title) }, draft.face.ordinal) {
                draft = draft.copy(face = ClockSpec.Face.entries[it])
                buildControls()
            }
            if (draft.face != ClockSpec.Face.ANALOG) {
                choice(R.string.clock_format, listOf(R.string.clock_system, R.string.clock_12, R.string.clock_24)
                    .map(context::getString), draft.format.ordinal) {
                    draft = draft.copy(format = ClockSpec.Format.entries[it])
                }
            }
        }
        val zones = listOf("") + ZoneId.getAvailableZoneIds().filter { '/' in it || it == "UTC" }.sorted()
        val system = context.getString(R.string.clock_system)
        choice(R.string.clock_zone, zones.map { it.ifEmpty { system }.replace('_', ' ') },
            zones.indexOf(draft.zone).coerceAtLeast(0)) { draft = draft.copy(zone = zones[it]) }
        if (draft.showTime) {
            toggle(R.string.clock_seconds, draft.seconds) { draft = draft.copy(seconds = it) }
            toggle(R.string.clock_date, draft.date) { draft = draft.copy(date = it) }
        }
        buildAppearance()
    }

    private fun buildAppearance() {
        val defaults = ClockPreset.entries.first { it.spec.face == draft.face }.spec
        color(R.string.style_slot_text, draft.foreground, defaults.foreground) { draft = draft.copy(foreground = it) }
        if (draft.showTime) {
            color(R.string.style_slot_accent, draft.accent, defaults.accent) { draft = draft.copy(accent = it) }
        }
        color(R.string.widget_background, draft.background, defaults.background) { draft = draft.copy(background = it) }
        if (draft.showDate || draft.face != ClockSpec.Face.ANALOG) {
            val fontValue = label("", true).apply { maxWidth = dp(144); gravity = Gravity.END }
            val fontRow = row(R.string.label_card_font, fontValue)
            fontPicker.bind(fontRow, fontValue, draft) { font, key ->
                draft = draft.copy(font = font, customFont = key)
                buildControls()
            }
            controls.addView(label(context.getString(R.string.clock_font_help), true))
            slider(R.string.clock_weight, 100..900 step 50, draft.weight, { it.toString() }) {
                draft = draft.copy(weight = it)
            }
        }
        choice(R.string.clock_alignment, listOf(R.string.tab_align_start, R.string.tab_align_center,
            R.string.clock_right).map(context::getString), draft.alignment.ordinal) {
            draft = draft.copy(alignment = ClockSpec.Alignment.entries[it])
        }
        slider(R.string.clock_size, 40..100, draft.scale, { context.getString(R.string.opacity_percent, it) }) {
            draft = draft.copy(scale = it)
        }
        toggle(R.string.clock_follow_widget_radius, draft.followWidgetRadius, widgetRadiusDp ?: draft.radius) {
            draft = draft.copy(followWidgetRadius = it)
            buildControls()
        }
        if (!draft.followWidgetRadius) {
            slider(R.string.style_corner_radius, 0..WidgetCorners.MAX_CLOCK_RADIUS, draft.radius,
                { context.getString(R.string.padding_dp_value, it) }) {
                draft = draft.copy(radius = it)
            }
        }
        controls.addView(label(context.getString(R.string.clock_hint), true))
    }

    private fun label(value: String, secondary: Boolean = false) = TextView(context).apply {
        text = value
        textSize = if (secondary) 14f else 16f
        setTextColor(context.getColor(if (secondary) R.color.textSecondary else R.color.textPrimary))
    }

    private fun row(title: Int, end: View) = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(48)
        addView(label(context.getString(title)), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        addView(end)
        controls.addView(this, MATCH_PARENT, WRAP_CONTENT)
    }

    private fun choice(title: Int, values: List<String>, current: Int, update: (Int) -> Unit) {
        var selected = current
        val value = label(values[current], true).apply { maxWidth = dp(144); gravity = Gravity.END }
        row(title, value).setOnClickListener {
            MaterialAlertDialogBuilder(context).setTitle(title)
                .setSingleChoiceItems(values.toTypedArray(), selected) { dialog, index ->
                    selected = index
                    value.text = values[index]
                    dialog.dismiss()
                    update(index)
                }.setNegativeButton(R.string.cancel, null).showTracked()
        }
    }

    private fun toggle(title: Int, current: Boolean, amount: Int? = null, update: (Boolean) -> Unit) {
        controls.addView(SwitchCompat(context).apply {
            showText = false
            setTextColor(context.getColor(R.color.textPrimary))
            text = if (amount == null) context.getString(title) else context.getString(title, amount)
            minHeight = dp(48)
            textSize = 16f
            isChecked = current
            setOnCheckedChangeListener { _, checked -> update(checked) }
        }, MATCH_PARENT, WRAP_CONTENT)
    }

    private fun slider(
        title: Int, range: IntProgression, current: Int, format: (Int) -> String, update: (Int) -> Unit
    ) {
        val value = label(format(current), true)
        row(title, value)
        controls.addView(SeekBar(context).apply {
            contentDescription = context.getString(title)
            val step = range.step
            max = (range.last - range.first) / step
            progress = (current.coerceIn(range.first, range.last) - range.first) / step
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onStartTrackingTouch(bar: SeekBar) = Unit
                override fun onStopTrackingTouch(bar: SeekBar) = Unit
                override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                    val result = range.first + progress * step
                    value.text = format(result)
                    update(result)
                }
            })
        }, MATCH_PARENT, dp(40))
    }

    private fun color(title: Int, current: Int, fallback: Int, update: (Int) -> Unit) {
        var selected = current
        val chip = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setSize(dp(28), dp(28))
            setStroke(dp(1), 0x66888888)
            setColor(current)
        }
        val swatch = View(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(28), dp(28))
            background = chip
        }
        row(title, swatch).setOnClickListener {
            val pick = ColorPick(title, String.format(Locale.ROOT, "#%08X", selected), fallback)
            ColorSheet(context, palette, pick).show { hex ->
                selected = if (hex.isEmpty()) fallback else hex.toColorInt()
                chip.setColor(selected)
                update(selected)
            }
        }
    }
}
