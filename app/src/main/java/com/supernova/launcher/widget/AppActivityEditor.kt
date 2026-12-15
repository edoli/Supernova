package com.supernova.launcher.widget

import android.graphics.Color
import android.widget.SeekBar
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.graphics.toColorInt
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.supernova.launcher.R
import com.supernova.launcher.data.LauncherPrefs
import com.supernova.launcher.databinding.DialogAppActivityWidgetBinding
import com.supernova.launcher.databinding.ItemSettingSliderBinding
import com.supernova.launcher.ui.SearchAppTab
import com.supernova.launcher.ui.Steppers
import com.supernova.launcher.ui.settings.ColorPick
import com.supernova.launcher.ui.settings.ColorSheet
import com.supernova.launcher.ui.showTracked
import com.supernova.launcher.ui.theme.PaletteFactory
import com.supernova.launcher.ui.theme.ThemeEngine
import com.supernova.launcher.ui.theme.TonalPalette
import java.util.Locale

internal class AppActivityEditor(
    private val activity: AppCompatActivity,
    private val spec: AppActivitySpec
) {
    private var draft = spec.appearance.clamped()

    fun show(prefs: LauncherPrefs, save: (AppActivitySpec) -> Unit): AlertDialog {
        val palette = PaletteFactory.resolve(
            activity, prefs.paletteSource, prefs.paletteSeed, ThemeEngine.accentColor(activity, prefs.accentColor)
        )
        val current = draft
        val binding = DialogAppActivityWidgetBinding.inflate(activity.layoutInflater)
        val types = mapOf(
            SearchAppTab.FREQUENT to R.id.widget_frequent,
            SearchAppTab.RECENT to R.id.widget_recent,
            SearchAppTab.NEW_UPDATED to R.id.widget_new_updated
        )
        binding.widgetActivityType.check(types.getValue(spec.tab))
        binding.widgetShowTitle.isChecked = current.showTitle
        binding.widgetShowTitle.setOnCheckedChangeListener { _, checked -> edit { copy(showTitle = checked) } }
        bindBackground(binding, palette)
        binding.widgetIconSize.bindSize(
            R.string.icon_size, R.string.padding_dp_value, AppActivityAppearance.ICON_RANGE, current.iconDp
        ) { size -> edit { copy(iconDp = size) } }
        binding.widgetLabelSize.bindSize(
            R.string.label_size, R.string.label_size_value, AppActivityAppearance.LABEL_RANGE, current.labelSp
        ) { size -> edit { copy(labelSp = size) } }
        bindPadding(binding, current.padding)
        return MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.widget_app_activity)
            .setView(binding.root)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.save) { _, _ ->
                val tab = types.entries.first { it.value == binding.widgetActivityType.checkedChipId }.key
                save(spec.copy(tab = tab, appearance = draft))
            }
            .showTracked()
    }

    private fun bindBackground(binding: DialogAppActivityWidgetBinding, palette: TonalPalette) {
        fun select(fill: Int?) {
            val button = when {
                fill == null -> R.id.widget_background_default
                Color.alpha(fill) == 0 -> R.id.widget_background_none
                else -> R.id.widget_background_custom
            }
            binding.widgetBackground.check(button)
        }
        select(draft.background)
        binding.widgetBackgroundDefault.setOnClickListener { edit { copy(background = null) } }
        binding.widgetBackgroundNone.setOnClickListener { edit { copy(background = Color.TRANSPARENT) } }
        binding.widgetBackgroundCustom.setOnClickListener {
            val fill = draft.background
            select(fill)
            val custom = fill?.takeIf { Color.alpha(it) != 0 }
                ?.let { String.format(Locale.ROOT, "#%08X", it) }.orEmpty()
            val pick = ColorPick(R.string.widget_background, custom, activity.getColor(R.color.surface))
            ColorSheet(activity, palette, pick).show { color ->
                val picked = color.takeIf { it.isNotEmpty() }?.toColorInt()
                edit { copy(background = picked) }
                select(picked)
            }
        }
    }

    private fun bindPadding(binding: DialogAppActivityWidgetBinding, padding: AppActivityPadding) {
        binding.widgetPaddingHorizontal.bindPadding(R.string.widget_padding_horizontal, padding.horizontal) {
            copy(horizontal = it)
        }
        binding.widgetPaddingVertical.bindPadding(R.string.widget_padding_vertical, padding.vertical) {
            copy(vertical = it)
        }
    }

    private fun ItemSettingSliderBinding.bindPadding(
        title: Int, initial: Int, update: AppActivityPadding.(Int) -> AppActivityPadding
    ) {
        bindSize(title, R.string.padding_dp_value, AppActivityPadding.RANGE, initial) { dp ->
            edit { copy(padding = padding.update(dp)) }
        }
    }

    private fun ItemSettingSliderBinding.bindSize(
        title: Int, format: Int, range: IntRange, initial: Int, update: (Int) -> Unit
    ) {
        root.isSaveFromParentEnabled = false
        settingTitle.setText(title)
        settingSeek.contentDescription = activity.getString(title)
        settingSeek.min = range.first
        settingSeek.max = range.last
        settingSeek.progress = initial
        settingValue.text = activity.getString(format, initial)
        fun change(value: Int) {
            settingValue.text = activity.getString(format, value)
            update(value)
        }
        settingSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) change(progress)
            }
            override fun onStartTrackingTouch(bar: SeekBar) = Unit
            override fun onStopTrackingTouch(bar: SeekBar) = Unit
        })
        Steppers.bar(stepDown, settingSeek, -1) { change(settingSeek.progress) }
        Steppers.bar(stepUp, settingSeek, 1) { change(settingSeek.progress) }
    }

    private fun edit(update: AppActivityAppearance.() -> AppActivityAppearance) {
        draft = draft.update()
    }
}
