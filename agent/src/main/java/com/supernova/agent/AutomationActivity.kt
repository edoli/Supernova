package com.supernova.agent

import android.Manifest
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputFilter
import android.view.View
import android.widget.AdapterView
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import java.util.UUID
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal class RunForm(panel: LinearLayout, draft: String, virtualOnly: Boolean) {
    private val context = panel.context
    private val defaults = RunSettings(context).read()
    val goal = EditText(context).apply {
        setHint(R.string.task_hint)
        minLines = 2
        filters = arrayOf(InputFilter.LengthFilter(2000))
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        isSaveEnabled = false
        setText(draft)
        panel.addView(this, -1, -2)
    }
    private fun LinearLayout.heading(id: Int) = addView(TextView(context).apply {
        setText(id)
        setPadding(0, (12 * resources.displayMetrics.density).toInt(), 0, 0)
    })
    private val environment = if (virtualOnly) null else {
        panel.heading(R.string.run_environment)
        panel.choices(TargetScreen.entries.map { context.getString(it.title) }, defaults.screen.ordinal)
    }
    private val source = panel.choices(listOf(R.string.send_nodes, R.string.send_frame).map { context.getString(it) },
        if (PreviewAccessibility.connected == null) 1 else 0)
    private val mode = panel.run {
        heading(R.string.run_mode)
        modePicker(defaults.mode)
    }
    val options get() = defaults.copy(mode = mode.mode(),
        screen = TargetScreen.entries[environment?.selectedItemPosition ?: 0])
    val image get() = options.screen == TargetScreen.VIRTUAL && source.selectedItemPosition == 1
    fun bindStart(button: TextView) {
        fun update() = button.setText(if (options.mode == ApprovalMode.AUTO) R.string.run_start else R.string.run_review)
        update()
        mode.setOnCheckedChangeListener { _, _ -> update() }
    }

    init {
        source.isVisible = options.screen == TargetScreen.VIRTUAL
        environment?.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                source.isVisible = position == TargetScreen.VIRTUAL.ordinal
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
    }
}

internal class AutomationActivity : ToolActivity(R.string.run_title) {
    private val interaction = AgentInteraction(this)
    private var selected: ComponentName? = null
    private lateinit var pick: TextView
    private lateinit var form: RunForm
    private lateinit var status: TextView
    private lateinit var stop: View
    private lateinit var setup: LinearLayout
    private var running: Job? = null
    private val picker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode != RESULT_OK) return@registerForActivityResult
        val id = it.data?.getStringExtra("component") ?: return@registerForActivityResult
        val component = ComponentName.unflattenFromString(id) ?: return@registerForActivityResult
        val info = runCatching { packageManager.getActivityInfo(component, 0) }.getOrNull()
            ?: return@registerForActivityResult
        if (!info.exported || !info.enabled || !info.permission.isNullOrEmpty() || component.packageName == packageName)
            return@registerForActivityResult
        selected = component
        pick.text = info.loadLabel(packageManager)
    }
    private val alerts = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) prepare() else alertSettings()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!SCREEN_AUTOMATION_ENABLED) return finish()
        setup = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(setup, -1, -2)
        val outer = content
        content = setup
        pick = button(R.string.run_pick) {
            picker.launch(Intent(this, PreviewActivity::class.java).putExtra("chooseOnly", true))
        }
        form = RunForm(setup, intent.getStringExtra("draft").orEmpty(), false)
        label(R.string.run_environment_help)
        form.bindStart(button(R.string.run_review, primary = true) { prepare() })
        content = outer
        val view = button(R.string.bg_view) {
            AgentWork.active?.let { startActivity(AgentViewer.intent(this, it.id)) }
        }.apply { isVisible = false }
        stop = button(R.string.task_stop) { AgentWork.active?.stop() }.apply { isVisible = false }
        status = label()
        lifecycleScope.launch {
            var current: String? = null
            AgentWork.state.collect { state ->
                if (state == null || (!state.running && current != state.id)) return@collect
                current = state.id
                setup.isVisible = !state.running
                stop.isVisible = state.running
                view.isVisible = state.preview
                status.text = state.turn?.trace ?: getString(R.string.bg_done)
            }
        }
    }

    private fun alertSettings() {
        confirm(R.string.run_title, getString(R.string.run_alerts), R.string.run_settings) {
            startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
        }
    }

    private fun prepare() {
        if (running?.isActive == true) return
        val app = selected ?: return toast(R.string.run_pick)
        val goal = form.goal.text.toString().trim()
        if (goal.isEmpty()) return toast(R.string.task_hint)
        val options = form.options
        val image = form.image
        if (options.screen == TargetScreen.VIRTUAL) {
            if (SessionProvider.connectedSession() == null) return toast(R.string.preview_offline)
            if (DisplayKeeper.held != null) return toast(R.string.run_held)
        }
        if (!image && PreviewAccessibility.connected == null) {
            confirm(R.string.inspect_access, getString(R.string.inspect_access_description), R.string.inspect_enable) {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
            return
        }
        if (options.screen == TargetScreen.PHONE && !getSystemService(NotificationManager::class.java).areNotificationsEnabled()) {
            if (Build.VERSION.SDK_INT >= 33) alerts.launch(Manifest.permission.POST_NOTIFICATIONS)
            else alertSettings()
            return
        }
        running = lifecycleScope.launch {
            val account = runCatching { PlanAccounts(applicationContext).list().active }.getOrNull()
            if (!lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED) || isFinishing) return@launch
            if (account == null) {
                confirm(R.string.run_title, getString(R.string.plan_login), R.string.open_account) {
                    startActivity(Intent(this@AutomationActivity, ChatGptActivity::class.java))
                }
                return@launch
            }
            ScreenTask(app, pick.text.toString(), goal, image, account, options).confirm(this@AutomationActivity) {
                if (!AgentWork.start(this@AutomationActivity, UUID.randomUUID().toString(), it.goal, it.options.notify) {
                        runScreen(it)
                    }) toast(R.string.run_busy)
            }
        }
    }

    private fun toast(id: Int) = Toast.makeText(this, id, Toast.LENGTH_LONG).show()
}
