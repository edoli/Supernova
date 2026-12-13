package com.supernova.launcher.widget

import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.supernova.launcher.R
import com.supernova.launcher.data.ClockSpec
import com.supernova.launcher.ui.showTracked
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// Registered when the launcher is created. Only the current editor receives a file.
internal class ClockFontPicker(private val activity: AppCompatActivity) {
    private var onImported: ((String) -> Unit)? = null
    private val document = activity.registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        val select = onImported
        onImported = null
        if (uri != null && select != null) {
            activity.lifecycleScope.launch {
                val key = withContext(Dispatchers.IO) {
                    runCatching { ClockFonts.importFont(activity, uri) }.getOrNull()
                }
                if (key == null) failed() else select(key)
            }
        }
    }

    private fun failed() = Toast.makeText(activity, R.string.clock_font_failed, Toast.LENGTH_LONG).show()

    private fun importFile(select: (String) -> Unit) {
        onImported = select
        // File providers often classify fonts as generic binary data.
        runCatching { document.launch("*/*") }.onFailure {
            onImported = null
            failed()
        }
    }

    fun bind(row: View, value: TextView, current: ClockSpec, choose: (ClockSpec.Font, String?) -> Unit) {
        val names = listOf(R.string.font_default, R.string.font_condensed, R.string.font_serif, R.string.font_monospace)
            .map { activity.getString(it) }
        value.text = current.customFont?.let(ClockFonts::label) ?: names[current.font.ordinal]
        current.customFont?.let { key ->
            activity.lifecycleScope.launch {
                val face = withContext(Dispatchers.IO) { ClockFonts.load(activity, key) }
                if (face == null) value.setText(R.string.clock_font_missing)
            }
        }
        val chooseFile = {
            importFile { key ->
                if (row.isAttachedToWindow) choose(current.font, key)
            }
        }
        row.setOnClickListener {
            activity.lifecycleScope.launch {
                val keys = withContext(Dispatchers.IO) { ClockFonts.available(activity) }
                if (!row.isAttachedToWindow) return@launch
                val selected = current.customFont?.let { key ->
                    keys.indexOf(key).takeIf { it >= 0 }?.plus(names.size) ?: -1
                } ?: current.font.ordinal
                val options = names + keys.map(ClockFonts::label) + activity.getString(R.string.clock_font_import)
                MaterialAlertDialogBuilder(activity)
                    .setTitle(R.string.label_card_font)
                    .setSingleChoiceItems(options.toTypedArray(), selected) { dialog, index ->
                        dialog.dismiss()
                        when {
                            index < names.size -> choose(ClockSpec.Font.entries[index], null)
                            index < options.lastIndex -> choose(current.font, keys[index - names.size])
                            else -> chooseFile()
                        }
                    }
                    .setNegativeButton(R.string.cancel, null)
                    .showTracked()
            }
        }
    }
}
