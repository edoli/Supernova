package com.supernova.agent

import android.content.Intent
import android.os.Bundle
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.ListView
import android.widget.Toast
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

internal class NotificationHistoryActivity : ToolActivity(R.string.history_title) {
    private val history by lazy { NotificationHistory.get(this) }
    private lateinit var saved: HistoryRules
    private lateinit var draft: HistoryRules
    private val status by lazy { label() }
    private val browse by lazy {
        button(R.string.timeline_view) {
            if (intent.getBooleanExtra(FROM_TIMELINE, false)) finish()
            else startActivity(Intent(this, NotificationTimelineActivity::class.java).putExtra(FROM_SETTINGS, true))
        }
    }
    private val enable by lazy { toggle(R.string.history_enable) }
    private val access by lazy { button(R.string.history_access) { startActivity(alertAccessIntent()) } }
    private val duration by lazy { button(0) { choosePeriod() } }
    private val apps by lazy { button(0) { chooseApps() } }
    private val filter by lazy { toggle(R.string.history_filter) }
    private val save by lazy { button(R.string.history_save, primary = true) { applySettings() } }
    private val clear by lazy {
        button(R.string.history_clear) {
            confirm(R.string.history_clear, getString(R.string.history_clear_detail), R.string.history_clear) {
                persist(saved, clear = true)
            }
        }
    }
    private var busy = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        content.isVisible = false
        enable.setOnCheckedChangeListener { _, checked ->
            draft = draft.copy(enabled = checked)
            render()
        }
        status.textSize = 14f
        browse.isVisible = false
        label(R.string.history_notice)
        access.isVisible = false
        duration.isAllCaps = false
        apps.isAllCaps = false
        filter.setOnCheckedChangeListener { _, checked ->
            draft = draft.copy(filterSensitive = checked)
            render()
        }
        label(R.string.history_detail).textSize = 14f
        save.isEnabled = false
        clear.isVisible = false
        background {
            showStatus(withContext(Dispatchers.IO) { history.status() })
        }
    }

    override fun onResume() {
        super.onResume()
        if (::saved.isInitialized) render()
    }

    private fun toggle(id: Int) = MaterialSwitch(this).apply {
        setText(id)
        textSize = 17f
        minimumHeight = dp(54)
        content.addView(this, -1, -2)
    }

    private fun showStatus(snapshot: HistoryStatus) {
        saved = snapshot.rules
        draft = saved
        status.text = if (saved.enabled) {
            val date = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
            getString(R.string.history_running, snapshot.count, date.format(Date(snapshot.since))) +
                if (snapshot.gaps) "\n" + getString(R.string.history_gap) else ""
        } else getString(R.string.history_inactive)
        enable.isChecked = saved.enabled
        filter.isChecked = saved.filterSensitive
        content.isVisible = true
        render()
    }

    private fun render() {
        access.isVisible = !hasAlertAccess()
        duration.text = getString(R.string.history_retention, daysLabel(draft.days))
        apps.text = when {
            draft.onlySelected -> getString(R.string.history_only, draft.packages.size)
            draft.packages.isEmpty() -> getString(R.string.history_all)
            else -> getString(R.string.history_except, draft.packages.size)
        }
        browse.isVisible = saved.enabled
        browse.isEnabled = !busy && draft == saved
        clear.isVisible = saved.enabled
        for (v in listOf(enable, filter, duration, apps, clear, access)) v.isEnabled = !busy
        save.isEnabled = !busy && draft != saved && (!draft.enabled || !access.isVisible)
    }

    private fun daysLabel(days: Int) = resources.getQuantityString(R.plurals.history_days, days, days)

    private fun choosePeriod() {
        val options = HistoryRules.periods
        MaterialAlertDialogBuilder(this).setTitle(R.string.history_period)
            .setSingleChoiceItems(options.map(::daysLabel).toTypedArray(),
                options.indexOf(draft.days)) { dialog, i ->
                draft = draft.copy(days = options[i])
                render()
                dialog.dismiss()
            }.show()
    }

    private fun chooseApps() = background {
        val names = withContext(Dispatchers.IO) {
            launchableApps().associate { it.packageName to it.name }.toMutableMap().apply {
                for (pkg in draft.packages) putIfAbsent(pkg, pkg)
            }.entries.sortedBy { it.value.lowercase() }
        }
        val selected = draft.packages.toMutableSet()
        val panel = stack().apply { setPadding(dp(20), 0, dp(20), 0) }
        val mode = MaterialSwitch(this).apply {
            isChecked = draft.onlySelected
            setText(if (isChecked) R.string.history_include else R.string.history_exclude)
        }
        val search = EditText(this).apply {
            setSingleLine()
            setHint(R.string.history_find)
        }
        val list = ListView(this).apply { choiceMode = ListView.CHOICE_MODE_MULTIPLE }
        panel.addView(mode, -1, dp(52))
        panel.addView(search, -1, -2)
        panel.addView(list, -1, dp(320))
        fun update() {
            val query = search.text.toString().trim()
            val visible = names.filter { it.key.contains(query, true) || it.value.contains(query, true) }
            list.adapter = ArrayAdapter(this, android.R.layout.simple_list_item_multiple_choice,
                visible.map { it.value + "\n" + it.key })
            list.clearChoices()
            visible.forEachIndexed { i, app -> if (app.key in selected) list.setItemChecked(i, true) }
            list.setOnItemClickListener { _, _, i, _ ->
                val pkg = visible[i].key
                if (list.isItemChecked(i)) selected.add(pkg) else selected.remove(pkg)
            }
        }
        mode.setOnCheckedChangeListener { _, checked ->
            mode.setText(if (checked) R.string.history_include else R.string.history_exclude)
            selected.clear()
            update()
        }
        search.doAfterTextChanged { update() }
        update()
        MaterialAlertDialogBuilder(this).setTitle(R.string.history_apps).setView(panel)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                draft = draft.copy(onlySelected = mode.isChecked, packages = selected.toSet())
                render()
            }.show()
    }

    private fun applySettings() {
        if (draft.onlySelected && draft.packages.isEmpty() && draft.enabled) {
            Toast.makeText(this, R.string.history_need_apps, Toast.LENGTH_SHORT).show()
            return
        }
        val warning = when {
            !saved.enabled -> null
            !draft.enabled -> R.string.history_disable
            draft.days < saved.days || saved.onlySelected != draft.onlySelected ||
                draft.packages != saved.packages -> R.string.history_prune
            else -> null
        }
        if (warning == null) persist(draft)
        else confirm(R.string.history_title, getString(warning), R.string.history_save) { persist(draft) }
    }

    private fun persist(rules: HistoryRules, clear: Boolean = false) = background {
        withContext(Dispatchers.IO) { history.configure(rules, clear) }
        finish()
    }

    private fun background(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        if (::saved.isInitialized) render()
        lifecycleScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                Toast.makeText(this@NotificationHistoryActivity, R.string.history_error, Toast.LENGTH_LONG).show()
                if (!::saved.isInitialized) finish()
            } finally {
                busy = false
                if (::saved.isInitialized && !isFinishing) render()
            }
        }
    }
}
