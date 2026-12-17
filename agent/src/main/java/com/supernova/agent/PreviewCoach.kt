package com.supernova.agent

import android.content.ComponentName
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal class PreviewCoach(
    private val host: PreviewActivity, private val control: VirtualControl,
    private val status: (String) -> Unit, private val busy: (Boolean) -> Unit
) {
    private var job: Job? = null
    private var draft = ""
    val running get() = job?.isActive == true

    fun start(app: ComponentName, label: String) {
        if (!control.available() || running) return
        val panel = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (22 * resources.displayMetrics.density).toInt()
            setPadding(pad, 0, pad, 0)
        }
        val form = RunForm(panel, draft, true)
        MaterialAlertDialogBuilder(host).setTitle(R.string.run_title)
            .setView(ScrollView(host).apply { addView(panel) })
            .setPositiveButton(R.string.run_review) { _, _ ->
                draft = form.goal.text.toString().trim()
                if (draft.isEmpty()) return@setPositiveButton toast(R.string.task_hint)
                if (!form.image && PreviewAccessibility.connected == null)
                    return@setPositiveButton toast(R.string.inspect_none)
                job = host.lifecycleScope.launch {
                    val account = runCatching { PlanAccounts(host).list().active }.getOrNull()
                        ?: return@launch toast(R.string.plan_login)
                    // AUTO starts synchronously, so the account lookup must no longer count as a running task.
                    job = null
                    if (control.available()) ScreenTask(app, label, draft, form.image, account, form.options)
                        .confirm(host, ::run)
                }
            }.setNegativeButton(android.R.string.cancel, null).show().also {
                form.bindStart(it.getButton(android.content.DialogInterface.BUTTON_POSITIVE))
            }
    }

    fun run(spec: ScreenTask) {
        if (!control.available() || running) return
        draft = spec.goal
        busy(true)
        job = host.launchRun(spec, control, status) { message ->
            busy(false)
            status(message.lineSequence().first())
            if (control.available()) MaterialAlertDialogBuilder(host).setTitle(R.string.run_title)
                .setMessage(message).setPositiveButton(android.R.string.ok, null).show()
        }
    }

    fun stop() { job?.cancel() }
    private fun toast(id: Int) = Toast.makeText(host, id, Toast.LENGTH_LONG).show()
}
