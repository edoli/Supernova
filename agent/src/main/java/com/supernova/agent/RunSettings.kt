package com.supernova.agent

import android.content.Context
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.edit
import com.google.android.material.materialswitch.MaterialSwitch
import org.json.JSONArray
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date

internal val ApprovalMode.title get() = when (this) {
    ApprovalMode.MANUAL -> R.string.mode_manual
    ApprovalMode.SELECTIVE -> R.string.mode_selective
    ApprovalMode.AUTO -> R.string.mode_auto
}

internal val TargetScreen.title get() = when (this) {
    TargetScreen.VIRTUAL -> R.string.run_virtual
    TargetScreen.PHONE -> R.string.run_phone
}

internal val EndReason.title get() = when (this) {
    EndReason.COMPLETE -> R.string.run_done
    EndReason.BLOCKED -> R.string.run_blocked
    EndReason.REPEAT -> R.string.run_repeated
    EndReason.LIMIT -> R.string.run_limit
    EndReason.TIMEOUT -> R.string.run_timeout
    EndReason.CANCELLED -> R.string.task_cancelled
    EndReason.SCOPE -> R.string.run_scope
    EndReason.STALE -> R.string.screen_changed
    EndReason.FAILED -> R.string.input_error
}

internal val Effect.title get() = when (this) {
    Effect.SEND -> R.string.effect_send
    Effect.PURCHASE -> R.string.effect_purchase
    Effect.DELETE -> R.string.effect_delete
    Effect.SETTINGS -> R.string.effect_settings
    else -> R.string.run_step
}

internal class RunSettings(context: Context) {
    private val store = context.applicationContext.getSharedPreferences("automation", Context.MODE_PRIVATE)
    fun read() = RunOptions(
        mode = ApprovalMode.entries.firstOrNull { it.name == store.getString("mode", "") } ?: ApprovalMode.SELECTIVE,
        screen = TargetScreen.entries.firstOrNull { it.name == store.getString("screen", "") } ?: TargetScreen.VIRTUAL,
        minutes = store.getInt("minutes", 10).coerceIn(1, 30),
        steps = store.getInt("steps", 100).coerceIn(1, 200),
        notify = store.getBoolean("notify", true),
        history = store.getBoolean("history", true)
    )

    fun save(value: RunOptions) {
        store.edit {
            putString("mode", value.mode.name)
            putString("screen", value.screen.name)
            putInt("minutes", value.minutes)
            putInt("steps", value.steps)
            putBoolean("notify", value.notify)
            putBoolean("history", value.history)
        }
    }

    fun records() = JSONArray(store.getString("runs", "[]"))
    fun clear() = store.edit { remove("runs") }

    fun record(spec: ScreenTask, actions: List<String>, result: EndReason) {
        if (!spec.options.history || !store.getBoolean("history", true)) return
        val previous = records()
        val recent = JSONArray().put(JSONObject().put("at", System.currentTimeMillis())
            .put("app", spec.app.packageName).put("mode", spec.options.mode.name)
            .put("result", result.name).put("steps", JSONArray(actions)))
        for (i in 0 until minOf(19, previous.length())) recent.put(previous.getJSONObject(i))
        store.edit { putString("runs", recent.toString()) }
    }
}

internal fun LinearLayout.choices(labels: List<String>, selected: Int) = Spinner(context).also { spinner ->
    spinner.adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, labels)
    spinner.setSelection(selected)
    spinner.minimumHeight = (52 * resources.displayMetrics.density).toInt()
    addView(spinner, -1, -2)
}

internal fun LinearLayout.modePicker(value: ApprovalMode, detailed: Boolean = false): RadioGroup {
    val group = RadioGroup(context)
    addView(group, -1, -2)
    val details = listOf(R.string.run_manual_help, R.string.selective_help, R.string.auto_help)
    for (mode in ApprovalMode.entries) {
        val option = RadioButton(context).apply {
            id = View.generateViewId()
            text = if (detailed) context.getString(R.string.run_option, context.getString(mode.title),
                context.getString(details[mode.ordinal])) else context.getString(mode.title)
            minimumHeight = ((if (detailed) 76 else 46) * resources.displayMetrics.density).toInt()
            textSize = 15f
        }
        group.addView(option, -1, -2)
        if (mode == value) group.check(option.id)
    }
    return group
}

internal fun RadioGroup.mode(): ApprovalMode = ApprovalMode.entries[indexOfChild(findViewById(checkedRadioButtonId))]

internal class RunSettingsActivity : ToolActivity(R.string.run_settings) {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val settings = RunSettings(this)
        val defaults = settings.read()
        label(R.string.run_mode)
        val mode = content.modePicker(defaults.mode, detailed = true)
        val screen = if (SCREEN_AUTOMATION_ENABLED) {
            label(R.string.run_environment)
            content.choices(TargetScreen.entries.map { getString(it.title) }, defaults.screen.ordinal)
                .also { label(R.string.run_environment_help) }
        } else null
        fun number(hint: Int, value: Int): EditText {
            label(hint)
            return EditText(this).apply {
                inputType = InputType.TYPE_CLASS_NUMBER
                setText(String.format(java.util.Locale.getDefault(), "%d", value))
                content.addView(this, -1, -2)
            }
        }
        val minutes = number(R.string.run_minutes, defaults.minutes)
        val count = number(R.string.run_count, defaults.steps)
        fun toggle(title: Int, initial: Boolean) = MaterialSwitch(this).apply {
            setText(title)
            isChecked = initial
            minHeight = dp(52)
            content.addView(this, -1, -2)
        }
        val notify = toggle(R.string.run_notifications, defaults.notify)
        val history = if (SCREEN_AUTOMATION_ENABLED) {
            toggle(R.string.run_history, defaults.history).also { label(R.string.run_history_note) }
        } else null
        button(R.string.run_save, primary = true) {
            val duration = minutes.text.toString().toIntOrNull() ?: 0
            val limit = count.text.toString().toIntOrNull() ?: 0
            if (duration !in 1..30 || limit !in 1..200) {
                Toast.makeText(this, R.string.run_invalid, Toast.LENGTH_LONG).show()
                return@button
            }
            settings.save(RunOptions(mode.mode(), TargetScreen.entries[screen?.selectedItemPosition ?: defaults.screen.ordinal],
                duration, limit, notify.isChecked, history?.isChecked ?: defaults.history))
            finish()
        }
        val records = settings.records()
        if (records.length() == 0) return
        val log = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        button(R.string.clear_runs) {
            confirm(R.string.clear_runs, getString(R.string.clear_runs_check), R.string.clear_runs) {
                settings.clear()
                log.removeAllViews()
            }
        }
        content.addView(log, -1, -2)
        val dates = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
        for (i in 0 until records.length()) {
            val item = records.getJSONObject(i)
            val steps = item.getJSONArray("steps")
            val summary = listOf(dates.format(Date(item.getLong("at"))), item.getString("app"),
                getString(ApprovalMode.valueOf(item.getString("mode")).title),
                getString(EndReason.valueOf(item.getString("result")).title),
                getString(R.string.run_performed, steps.length())).joinToString(" · ")
            log.addView(TextView(this).apply {
                text = summary
                setPadding(0, dp(14), 0, dp(14))
                setOnClickListener {
                    val trace = (0 until steps.length()).joinToString(" → ") { steps.getString(it) }
                    com.google.android.material.dialog.MaterialAlertDialogBuilder(this@RunSettingsActivity)
                        .setMessage(summary + "\n\n" + trace).setPositiveButton(android.R.string.ok, null).show()
                }
            }, -1, -2)
        }
    }
}
