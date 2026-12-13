package com.supernova.launcher.widget

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.widget.SeekBar
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.graphics.toColorInt
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.supernova.launcher.R
import com.supernova.launcher.appGraph
import com.supernova.launcher.databinding.DialogAppActivityWidgetBinding
import com.supernova.launcher.databinding.ItemSettingSliderBinding
import com.supernova.launcher.ui.Steppers
import com.supernova.launcher.ui.settings.ColorPick
import com.supernova.launcher.ui.settings.ColorSheet
import com.supernova.launcher.ui.theme.PaletteFactory
import com.supernova.launcher.ui.theme.ThemeEngine
import com.supernova.launcher.ui.theme.TonalPalette
import kotlinx.coroutines.launch
import java.util.Locale

class AppActivityWidgetSettingsActivity : AppCompatActivity() {
    private val widgets get() = appGraph.activityWidgets
    private var draft: AppActivityAppearance? = null
    private var dialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val manager = AppWidgetManager.getInstance(this)
        val id = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        val result = Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
        setResult(RESULT_CANCELED, result)
        val info = manager.getAppWidgetInfo(id)
        if (info?.configure != ComponentName(this, javaClass)) {
            finish()
            return
        }
        draft = savedInstanceState?.getString(DRAFT)?.let(AppActivityAppearance::decode) ?: widgets.appearance.read(id)
        lifecycleScope.launch {
            val prefs = appGraph.preferences.snapshot()
            ThemeEngine.applyAccent(this@AppActivityWidgetSettingsActivity, prefs.accentColor)
            val palette = PaletteFactory.resolve(
                this@AppActivityWidgetSettingsActivity, prefs.paletteSource, prefs.paletteSeed,
                ThemeEngine.accentColor(this@AppActivityWidgetSettingsActivity, prefs.accentColor)
            )
            showSettings(info.loadLabel(packageManager), palette) { appearance ->
                if (manager.getAppWidgetInfo(id)?.configure == info.configure) {
                    widgets.appearance.write(id, appearance)
                    widgets.syncHosts(intArrayOf(id))
                    setResult(RESULT_OK, result)
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        draft?.let { outState.putString(DRAFT, it.encode()) }
    }

    override fun onDestroy() {
        dialog?.setOnDismissListener(null)
        dialog?.dismiss()
        super.onDestroy()
    }

    private fun showSettings(label: String, palette: TonalPalette, save: (AppActivityAppearance) -> Unit) {
        val current = requireNotNull(draft)
        val binding = DialogAppActivityWidgetBinding.inflate(layoutInflater)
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
        dialog = MaterialAlertDialogBuilder(this)
            .setTitle(label)
            .setView(binding.root)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.save) { _, _ -> save(requireNotNull(draft)) }
            .create().apply {
                setOnDismissListener { finish() }
                show()
            }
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
        select(draft?.background)
        binding.widgetBackgroundDefault.setOnClickListener { edit { copy(background = null) } }
        binding.widgetBackgroundNone.setOnClickListener { edit { copy(background = Color.TRANSPARENT) } }
        binding.widgetBackgroundCustom.setOnClickListener {
            val fill = draft?.background
            select(fill)
            val custom = fill?.takeIf { Color.alpha(it) != 0 }
                ?.let { String.format(Locale.ROOT, "#%08X", it) }.orEmpty()
            val pick = ColorPick(R.string.widget_background, custom, getColor(R.color.surface))
            ColorSheet(this, palette, pick).show { color ->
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
        settingSeek.contentDescription = getString(title)
        settingSeek.min = range.first
        settingSeek.max = range.last
        settingSeek.progress = initial
        settingValue.text = getString(format, initial)
        fun change(value: Int) {
            settingValue.text = getString(format, value)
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
        draft = requireNotNull(draft).update()
    }

    private companion object {
        const val DRAFT = "widget_appearance_draft"
    }
}
