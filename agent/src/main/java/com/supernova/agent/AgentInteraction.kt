package com.supernova.agent

import android.content.Intent
import android.net.Uri
import android.view.WindowManager
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.ActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.withResumed
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal class AgentInteraction(private val host: AppCompatActivity) {
    private var launched: CompletableDeferred<ActivityResult>? = null
    private var permission: CompletableDeferred<Unit>? = null
    private var folder: CompletableDeferred<Uri?>? = null
    private val activityLauncher = host.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        launched?.complete(it)
    }
    private val permissions = host.registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        permission?.complete(Unit)
    }
    private val directory = host.registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) {
        folder?.complete(it)
    }

    suspend fun foreground() {
        currentCoroutineContext().ensureActive()
        host.lifecycle.withResumed {
            if (!host.unlocked() || host.isFinishing) throw ToolStopped(R.string.tool_locked)
        }
    }

    suspend fun requirePermissions(vararg names: String) {
        foreground()
        if (names.all(host::granted)) return
        check(permission == null)
        val result = CompletableDeferred<Unit>()
        permission = result
        try {
            permissions.launch(arrayOf(*names))
            result.await()
            foreground()
        } finally { permission = null }
    }

    suspend fun open(intent: Intent): ActivityResult {
        foreground()
        check(launched == null)
        val result = CompletableDeferred<ActivityResult>()
        launched = result
        try {
            activityLauncher.launch(intent)
            return result.await().also { foreground() }
        } finally { launched = null }
    }

    suspend fun chooseFolder(): Uri {
        foreground()
        check(folder == null)
        val result = CompletableDeferred<Uri?>()
        folder = result
        try {
            directory.launch(null)
            val chosen = result.await() ?: throw CancellationException()
            foreground()
            return chosen
        } finally { folder = null }
    }

    suspend fun choose(title: Int, labels: List<String>): Int {
        foreground()
        if (labels.isEmpty()) throw ToolStopped(R.string.tool_unavailable)
        val result = CompletableDeferred<Int>()
        val dialog = MaterialAlertDialogBuilder(host).setTitle(title)
            .setItems(labels.toTypedArray()) { _, index -> result.complete(index) }
            .setNegativeButton(android.R.string.cancel) { _, _ -> result.cancel() }
            .setOnCancelListener { result.cancel() }.show()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        return try { result.await() } finally { dialog.dismiss() }
    }

    suspend fun confirm(title: Int, detail: String, accept: Int = R.string.run_once) {
        foreground()
        val result = CompletableDeferred<Unit>()
        val dialog = MaterialAlertDialogBuilder(host).setTitle(title).setMessage(detail)
            .setPositiveButton(accept) { _, _ -> result.complete(Unit) }
            .setNegativeButton(R.string.task_stop) { _, _ -> result.cancel() }
            .setOnCancelListener { result.cancel() }.show()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        try { result.await() } finally { dialog.dismiss() }
        foreground()
    }

    fun review(account: PlanAccount, text: String, web: Boolean, skills: List<AgentSkill>, mention: String?,
        schedule: () -> Unit, send: (AgentOptions?) -> Unit) {
        val defaults = RunSettings(host).read()
        if (web) {
            MaterialAlertDialogBuilder(host).setTitle(R.string.task_confirm)
                .setMessage(listOf(account.label, host.getString(R.string.task_web_detail), text).joinToString("\n\n"))
                .setPositiveButton(R.string.send_now) { _, _ -> send(null) }
                .setNeutralButton(R.string.schedule) { _, _ -> schedule() }
                .setNegativeButton(android.R.string.cancel, null).show()
                .window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            return
        }
        val panel = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (22 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, pad / 2)
        }
        fun line(value: String) = panel.addView(TextView(host).apply { this.text = value; textSize = 15f })
        line(account.label + "\n\n" + text + "\n\n" + host.getString(R.string.agent_consent))
        line(host.storageDescription())
        val controls = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL }
        panel.addView(controls, -1, -2)
        val mode = controls.choices(ApprovalMode.entries.map { host.getString(it.title) }, defaults.mode.ordinal)
        val skillPicker = if (skills.isEmpty()) null else {
            controls.addView(TextView(host).apply { setText(R.string.skills_for_task) })
            val labels = listOf(host.getString(R.string.skills_auto), host.getString(R.string.skills_none)) +
                skills.map { it.name }
            val picker = controls.choices(labels, if (mention == null) 0 else labels.indexOf(mention))
            val hint = TextView(host)
            controls.addView(hint)
            picker.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: android.widget.AdapterView<*>?, v: android.view.View?, i: Int, id: Long) {
                    hint.text = when (i) {
                        0 -> host.getString(R.string.skills_auto_info)
                        1 -> ""
                        else -> skills[i - 2].description + "\n" + host.getString(R.string.skills_selected_info)
                    }
                    hint.visibility = if (i == 1) android.view.View.GONE else android.view.View.VISIBLE
                }
                override fun onNothingSelected(p: android.widget.AdapterView<*>?) = Unit
            }
            picker
        }
        val grants = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL }
        val selected = mutableSetOf<ToolAccess>()
        val effects = mutableSetOf<Effect>()
        grants.addView(TextView(host).apply { setText(R.string.agent_grants) })
        val sensitive = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL }
        sensitive.visibility = android.view.View.GONE
        for ((grant, label) in listOf(ToolAccess.MEDIA to R.string.agent_media,
            ToolAccess.FILES to R.string.agent_files, ToolAccess.APPS to R.string.agent_apps,
            ToolAccess.AGENDA to R.string.agent_agenda, ToolAccess.ALERTS to R.string.agent_notifications,
            ToolAccess.EDIT to R.string.agent_edit, ToolAccess.ERASE to R.string.agent_erase,
            ToolAccess.SCHEDULE to R.string.agent_schedule, ToolAccess.REMOVE_EVENT to R.string.agent_remove_event,
            ToolAccess.LAUNCH to R.string.tool_open, ToolAccess.SERVER to R.string.agent_server,
            ToolAccess.WEB to R.string.tool_web, ToolAccess.DISPLAY to R.string.agent_display)) {
            grants.addView(CheckBox(host).apply {
                setText(label)
                setOnCheckedChangeListener { _, yes ->
                    if (yes) selected.add(grant) else selected.remove(grant)
                    if (grant == ToolAccess.DISPLAY) sensitive.visibility = if (yes) android.view.View.VISIBLE else android.view.View.GONE
                }
            })
        }
        sensitive.addView(TextView(host).apply { setText(R.string.run_grants) })
        for (effect in RunPolicy.restricted) sensitive.addView(CheckBox(host).apply {
            setText(effect.title)
            setOnCheckedChangeListener { _, yes -> if (yes) effects.add(effect) else effects.remove(effect) }
        })
        grants.addView(sensitive)
        controls.addView(grants)
        fun update() {
            grants.visibility = if (mode.selectedItemPosition == ApprovalMode.AUTO.ordinal)
                android.view.View.VISIBLE else android.view.View.GONE
        }
        update()
        mode.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: android.widget.AdapterView<*>?, v: android.view.View?, i: Int, id: Long) = update()
            override fun onNothingSelected(p: android.widget.AdapterView<*>?) = Unit
        }
        controls.addView(TextView(host).apply { setText(R.string.agent_screen_target) })
        val screen = controls.choices(TargetScreen.entries.map { host.getString(it.title) }, defaults.screen.ordinal)
        line(host.getString(R.string.run_budget, defaults.minutes, defaults.steps))
        MaterialAlertDialogBuilder(host).setTitle(R.string.task_confirm).setView(ScrollView(host).apply { addView(panel) })
            .setPositiveButton(R.string.send_now) { _, _ ->
                val run = defaults.copy(mode = ApprovalMode.entries[mode.selectedItemPosition],
                    screen = TargetScreen.entries[screen.selectedItemPosition],
                    allow = if (ToolAccess.DISPLAY in selected) effects.toSet() else emptySet())
                val choice = when (val i = skillPicker?.selectedItemPosition ?: 1) {
                    0 -> SkillChoice(candidates = skills)
                    1 -> SkillChoice()
                    else -> SkillChoice(pinned = skills[i - 2])
                }
                send(AgentOptions(run, selected.toSet(), choice))
            }
            .setNeutralButton(R.string.schedule) { _, _ -> schedule() }
            .setNegativeButton(android.R.string.cancel, null).show()
            .window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }
}
