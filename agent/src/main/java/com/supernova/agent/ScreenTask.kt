package com.supernova.agent

import android.content.ComponentName
import android.content.Intent
import android.content.Context
import android.graphics.Bitmap
import android.util.Base64
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.graphics.scale
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.ByteArrayOutputStream

internal data class ScreenTask(
    val app: ComponentName, val name: String, val goal: String, val image: Boolean,
    val account: PlanAccount, val options: RunOptions, val skill: AgentSkill? = null,
    val recentUserQuestions: List<String> = emptyList()
) {
    fun confirm(host: AppCompatActivity, start: (ScreenTask) -> Unit) {
        if (options.mode == ApprovalMode.AUTO) {
            if (host.unlocked()) start(this)
            return
        }
        val panel = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (24 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, pad / 2)
        }
        fun line(value: String) = panel.addView(TextView(host).apply { text = value; textSize = 16f })
        line(listOf("$name (${app.packageName})", account.label, host.getString(options.screen.title),
            host.getString(options.mode.title), host.getString(R.string.run_budget, options.minutes, options.steps),
            goal, host.getString(if (image) R.string.run_images_consent else R.string.run_nodes_consent)
        ).joinToString("\n\n"))
        MaterialAlertDialogBuilder(host).setTitle(R.string.task_confirm)
            .setView(ScrollView(host).apply { addView(panel) })
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.run_start) { _, _ ->
                if (host.unlocked()) start(this)
            }.show()
    }
}

internal interface VirtualControl {
    val display: Int
    fun available(): Boolean
    fun capture(): Bitmap?
    suspend fun isTarget(): Boolean
    suspend fun applyStep(step: DisplayStep, pkg: String): Boolean
}

private class Observation(val tree: UiSnapshot?, val frame: Bitmap?) : ObservedScreen {
    override fun target(step: DisplayStep) = tree?.target(step)
    override val fingerprint = tree?.description?.hashCode() ?: run {
        val small = checkNotNull(frame).scale(32, 48, false)
        val pixels = IntArray(32 * 48)
        small.getPixels(pixels, 0, 32, 0, 0, 32, 48)
        if (small !== frame) small.recycle()
        pixels.contentHashCode()
    }
    override fun release() { frame?.recycle() }
}

internal class ScreenRunner(
    val host: Context, val run: RunSession, val control: VirtualControl?,
    val status: (String) -> Unit
) : ScreenDriver {
    private val task = run.task
    private val pkg = task.app.packageName
    private val display = control?.display ?: 0

    private suspend fun inApp() = host.unlocked() && (host !is AppCompatActivity || !host.isFinishing) &&
        (control == null || (control.available() && control.display == display && control.isTarget()))

    private suspend fun tree() = withContext(Dispatchers.IO) {
        PreviewAccessibility.connected?.snapshot(display, pkg)
    }

    private suspend fun phoneFocused() = withContext(Dispatchers.IO) {
        PreviewAccessibility.connected?.onPhone(pkg) == true
    }

    override suspend fun observe(): ObservedScreen {
        if (!inApp()) throw PlanFailure("scope")
        val ui = tree()
        if (ui == null && !task.image) throw PlanFailure("scope")
        val frame = if (task.image) control?.capture() ?: throw PlanFailure("scope") else null
        return Observation(ui, frame)
    }

    override suspend fun plan(screen: ObservedScreen, recent: String): JSONObject {
        val current = screen as Observation
        val prompt = JSONObject().put("userGoal", task.goal).put("package", pkg).put("appName", task.name)
            .put("recentActions", recent)
            .put("availableActions", if (run.onPhone) "tap, hold, vertical swipe, replace, enter, none"
                else "tap, hold, swipe, type, replace, back, enter, none")
        if (task.recentUserQuestions.isNotEmpty()) {
            prompt.put("recentUserQuestions", org.json.JSONArray(task.recentUserQuestions))
        }
        val request = JSONObject().put("mode", "display")
        if (current.frame != null) request.put("image", withContext(Dispatchers.Default) {
            val stream = ByteArrayOutputStream()
            check(current.frame.compress(Bitmap.CompressFormat.JPEG, 86, stream))
            Base64.encodeToString(stream.toByteArray(), Base64.NO_WRAP)
        }) else prompt.put("untrustedScreen", current.tree!!.description)
        request.put("prompt", prompt.toString())
        return coroutineScope {
            val watch = launch {
                while (true) {
                    delay(1000)
                    if (!inApp() || (run.onPhone && !phoneFocused())) throw PlanFailure("scope")
                }
            }
            try {
                PlanResponses.request(host.applicationContext, task.account.bind(request), task.skill)
            } finally {
                watch.cancel()
            }
        }
    }

    override suspend fun approve(step: DisplayStep, explanation: String): Boolean {
        val message = listOf(task.name + " (" + pkg + ")", task.goal, explanation, step.target,
            host.getString(step.effect.title), step.label, host.getString(R.string.verify_step)).joinToString("\n\n")
        if (run.onPhone) {
            if (!phoneFocused() || !run.approve(message)) return false
            // The approval activity must finish and return focus to the original window.
            withTimeoutOrNull(3000) {
                while (host.unlocked() && !phoneFocused()) delay(100)
                true
            } ?: throw PlanFailure("scope")
            return true
        }
        if (!inApp()) return false
        run.work?.let { work ->
            work.ask { confirm(R.string.run_review, message) }
            return true
        }
        val result = CompletableDeferred<Boolean>()
        val dialog = MaterialAlertDialogBuilder(host).setTitle(R.string.run_review).setMessage(message)
            .setPositiveButton(R.string.run_once) { _, _ -> result.complete(true) }
            .setNegativeButton(R.string.task_stop) { _, _ -> result.complete(false) }
            .setOnCancelListener { result.complete(false) }.show()
        return try { result.await() } finally { dialog.dismiss() }
    }

    override suspend fun unchanged(screen: ObservedScreen): Boolean {
        if (!inApp()) return false
        val previous = screen as Observation
        val now = tree()
        if (now?.windowId != previous.tree?.windowId || now?.description != previous.tree?.description) return false
        if (previous.frame == null) return now != null
        val frame = control?.capture() ?: return false
        return try { previous.frame.sameAs(frame) } finally { frame.recycle() }
    }

    override suspend fun perform(step: DisplayStep, screen: ObservedScreen): Boolean {
        if (!inApp()) return false
        if (control != null) return control.applyStep(step, pkg)
        val previous = (screen as Observation).tree ?: return false
        return withContext(Dispatchers.IO) {
            PreviewAccessibility.connected?.performOnPhone(pkg, previous, step) == true
        }
    }

    override fun progress(count: Int) {
        status(host.getString(R.string.run_progress, count, task.options.steps))
        run.progress(count)
    }

    suspend fun execute(loop: AutomationLoop): RunResult {
        if (!SCREEN_AUTOMATION_ENABLED) throw ToolStopped(R.string.tool_not_granted)
        return run.execute { runSteps(loop) }
    }

    private suspend fun runSteps(loop: AutomationLoop): RunResult {
        check(run.onPhone == (control == null) && (!task.image || control != null))
        if (run.onPhone) {
            val intent = Intent.makeMainActivity(task.app).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val work = run.work
            if (work == null) host.startActivity(intent) else work.ask { launchApp(intent) }
            withTimeoutOrNull(8000) {
                delay(600)
                while (tree() == null && host.unlocked()) delay(250)
                true
            } ?: throw PlanFailure("scope")
        }
        return loop.run(this)
    }
}

internal fun AppCompatActivity.launchRun(
    spec: ScreenTask, control: VirtualControl?, status: (String) -> Unit, finished: (String) -> Unit
): Job = lifecycleScope.launch {
    val loop = AutomationLoop(spec.options)
    val run = RunSession(spec, applicationContext)
    var reason = EndReason.BLOCKED
    var details = ""
    try {
        val result = ScreenRunner(this@launchRun, run, control, status).execute(loop)
        reason = result.reason
        details = result.answer
    } catch (e: CancellationException) {
        reason = EndReason.CANCELLED
        throw e
    } catch (e: PlanFailure) {
        when (e.reason) {
            "scope" -> reason = EndReason.SCOPE
            "sensitive" -> { reason = EndReason.BLOCKED; details = getString(R.string.run_sensitive) }
            else -> details = getString(when (e.reason) {
                "run_busy" -> R.string.run_busy
                "run_alerts" -> R.string.run_alerts
                else -> planMessage(e.reason)
            })
        }
    } catch (_: Exception) {
        details = getString(R.string.task_failed)
    } finally {
        RunSettings(this@launchRun).record(spec, loop.actions, reason)
        if (!isFinishing && !isDestroyed) {
            finished(listOf(getString(reason.title), getString(R.string.run_performed, loop.actions.size), details)
                .filter { it.isNotBlank() }.joinToString("\n\n"))
            if (run.onPhone && run.ready.isCompleted) run.report(reason)
        }
    }
}
