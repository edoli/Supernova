package com.supernova.agent

import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.view.View
import android.view.WindowManager
import android.widget.CheckBox
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.ActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import kotlinx.coroutines.async
import androidx.core.view.isVisible
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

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

    init {
        host.lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onResume(owner: LifecycleOwner) { AgentWork.resumed.value = this@AgentInteraction }
            override fun onPause(owner: LifecycleOwner) { AgentWork.resumed.compareAndSet(this@AgentInteraction, null) }
        })
    }

    suspend fun <T> interact(block: suspend AgentInteraction.() -> T): T {
        // Destroying a dialog's host must never grant the action or leave a pending coroutine behind.
        val prompt = host.lifecycleScope.async { foreground(); block() }
        return try { prompt.await() } finally { prompt.cancel() }
    }

    fun launchApp(intent: Intent) = host.startActivity(intent)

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

    suspend fun reviewShell(command: String, startPorter: Boolean = false, output: JSONObject? = null) {
        foreground()
        val approved = CompletableDeferred<Unit>()
        val panel = host.stack().apply { setPadding(host.px(22), host.px(8), host.px(22), host.px(8)) }
        fun label(text: String) = panel.place(host.caption(14).apply { this.text = text }, top = 8)
        fun code(text: String) = panel.place(host.caption(14).apply {
            typeface = Typeface.MONOSPACE
            textDirection = View.TEXT_DIRECTION_LTR
            background = host.rounded(R.color.ch_chip, 12)
            setPadding(host.px(12), host.px(12), host.px(12), host.px(12))
            this.text = text
            setTextIsSelectable(true)
        }, top = 8)
        if (startPorter) label(host.getString(R.string.shell_start))
        label(host.getString(if (output == null) R.string.shell_warning else R.string.shell_share))
        code(command)
        if (output != null) {
            label(if (output.getBoolean("timedOut")) host.getString(R.string.shell_timeout)
                else host.getString(R.string.shell_exit, output.getInt("exitCode")))
            if (output.getBoolean("truncated")) label(host.getString(R.string.shell_clipped))
            if (output.getBoolean("sanitized")) label(host.getString(R.string.shell_sanitized))
            for (field in listOf("stdout", "stderr")) {
                label(host.getString(if (field == "stdout") R.string.shell_stdout else R.string.shell_stderr))
                val value = output.getString(field)
                if (value.isEmpty()) label(host.getString(R.string.shell_empty)) else code(value)
            }
        }
        val scroll = ScrollView(host).apply { addView(panel) }
        val dialog = MaterialAlertDialogBuilder(host)
            .setTitle(if (output == null) R.string.tool_shell else R.string.shell_result)
            .setView(scroll)
            .setPositiveButton(if (output == null) R.string.shell_execute else R.string.shell_send) { _, _ ->
                approved.complete(Unit)
            }
            .setNegativeButton(if (output == null) R.string.task_stop else R.string.shell_end) { _, _ -> approved.cancel() }
            .setOnCancelListener { approved.cancel() }.create()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.show()
        val accept = dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE)
        accept.filterTouchesWhenObscured = true
        if (output == null) {
            // Long commands can contain several lines. Require the end to be visible before running.
            accept.isEnabled = false
            scroll.viewTreeObserver.addOnGlobalLayoutListener { accept.isEnabled = !scroll.canScrollVertically(1) }
            scroll.setOnScrollChangeListener { _, _, _, _, _ -> accept.isEnabled = !scroll.canScrollVertically(1) }
        }
        try { approved.await() } finally { dialog.dismiss() }
        foreground()
    }

    fun review(account: PlanAccount, text: String, web: Boolean, skills: List<AgentSkill>, mention: String?,
        memory: String?, forceReview: Boolean, schedule: (String?) -> Unit, send: (AgentOptions?, String?) -> Unit) {
        val defaults = RunSettings(host).read()
        if (defaults.mode == ApprovalMode.AUTO && !forceReview) {
            val choice = if (mention == null) SkillChoice(candidates = skills)
                else SkillChoice(pinned = skills.first { it.name == mention })
            send(if (web) null else AgentOptions(defaults, choice), memory)
            return
        }
        val panel = host.stack().apply {
            setPadding(host.px(22), host.px(4), host.px(22), host.px(8))
        }
        fun line(value: String) = host.caption(14, color = R.color.ch_faint).apply {
            this.text = value
            panel.place(this, top = 8)
        }
        line(account.label)
        panel.place(host.caption(16).apply {
            this.text = text
            background = host.rounded(R.color.ch_chip, 16)
            setPadding(host.px(14), host.px(12), host.px(14), host.px(12))
        }, top = 12, bottom = 4)
        val history = if (memory == null) null else CheckBox(host).apply {
            setText(R.string.chat_saved_context)
            isChecked = true
            panel.place(this)
            panel.place(host.caption(14, true, R.color.ch_accent).apply {
                setText(R.string.chat_context_detail)
                gravity = android.view.Gravity.CENTER_VERTICAL
                setOnClickListener {
                    val pairs = org.json.JSONArray(memory)
                    val detail = (0 until pairs.length()).joinToString("\n\n") {
                        val pair = pairs.getJSONObject(it)
                        pair.getString("user") + "\n\n" + pair.getString("assistant")
                    }
                    MaterialAlertDialogBuilder(host).setTitle(R.string.chat_context_detail).setMessage(detail)
                        .setPositiveButton(android.R.string.ok, null).show()
                        .window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                }
            }, h = 40, start = 8)
        }
        fun previous() = memory?.takeIf { history?.isChecked == true }
        line(host.getString(if (web) R.string.task_web_detail else R.string.agent_consent))
        fun show(approve: () -> Unit) {
            MaterialAlertDialogBuilder(host).setTitle(R.string.task_confirm)
                .setView(ScrollView(host).apply { addView(panel) })
                .setPositiveButton(R.string.send_now) { _, _ -> approve() }
                .setNeutralButton(R.string.schedule) { _, _ -> schedule(previous()) }
                .setNegativeButton(android.R.string.cancel, null).show()
                .window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        if (web) {
            show { send(null, previous()) }
            return
        }
        val controls = host.stack()
        val details = host.menuRow(R.drawable.ch_shield, R.string.chat_run_options)
        details.textSize = 14f
        val selectedSkill = mention ?: host.getString(if (skills.isEmpty()) R.string.skills_none else R.string.skills_auto)
        fun summary(mode: String, screen: String?, skill: String) {
            details.text = if (controls.isVisible) host.getString(R.string.chat_run_options)
                else listOfNotNull(mode, screen, skill).joinToString(" · ")
            details.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ch_shield, 0,
                if (controls.isVisible) R.drawable.ch_close else R.drawable.ch_down, 0)
        }
        panel.place(details, top = 6)
        controls.isVisible = defaults.mode == ApprovalMode.AUTO
        summary(host.getString(defaults.mode.title),
            if (SCREEN_AUTOMATION_ENABLED) host.getString(defaults.screen.title) else null, selectedSkill)
        controls.place(host.caption(14, color = R.color.ch_faint).apply { this.text = host.storageDescription() })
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
        val autoHelp = host.caption(14, color = R.color.ch_faint).apply { setText(R.string.auto_help) }
        controls.place(autoHelp)
        mode.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: android.widget.AdapterView<*>?, v: android.view.View?, i: Int, id: Long) {
                autoHelp.isVisible = i == ApprovalMode.AUTO.ordinal
            }
            override fun onNothingSelected(p: android.widget.AdapterView<*>?) = Unit
        }
        val screen = if (SCREEN_AUTOMATION_ENABLED) {
            controls.addView(TextView(host).apply { setText(R.string.agent_screen_target) })
            controls.choices(TargetScreen.entries.map { host.getString(it.title) }, defaults.screen.ordinal)
        } else null
        details.setOnClickListener {
            controls.isVisible = !controls.isVisible
            summary(mode.selectedItem.toString(), screen?.selectedItem?.toString(),
                skillPicker?.selectedItem?.toString() ?: selectedSkill)
        }
        controls.place(host.caption(14, color = R.color.ch_faint).apply {
            this.text = host.getString(R.string.run_budget, defaults.minutes, defaults.steps)
        })
        show {
            val run = defaults.copy(mode = ApprovalMode.entries[mode.selectedItemPosition],
                screen = TargetScreen.entries[screen?.selectedItemPosition ?: defaults.screen.ordinal])
            val choice = when (val i = skillPicker?.selectedItemPosition ?: 1) {
                0 -> SkillChoice(candidates = skills)
                1 -> SkillChoice()
                else -> SkillChoice(pinned = skills[i - 2])
            }
            send(AgentOptions(run, choice), previous())
        }
    }
}
