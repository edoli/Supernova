package com.supernova.agent

import android.content.ComponentName
import android.content.Intent
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.widget.ImageView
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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

internal data class ScreenTask(
    val app: ComponentName, val name: String, val goal: String, val image: Boolean,
    val account: PlanAccount, val options: RunOptions,
    val approvedServer: IPorterSession? = if (image) SessionProvider.connectedSession() else null
) {
    fun confirm(host: AppCompatActivity, start: (ScreenTask) -> Unit) {
        if (!account.managed || !account.signedIn) {
            android.widget.Toast.makeText(host, R.string.skydive_login, android.widget.Toast.LENGTH_LONG).show()
            return
        }
        val panel = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (24 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, pad / 2)
        }
        fun line(value: String) = panel.addView(TextView(host).apply { text = value; textSize = 16f })
        line(listOfNotNull("$name (${app.packageName})", account.label, host.getString(options.screen.title),
            host.getString(options.mode.title), host.getString(R.string.run_budget, options.minutes, options.steps),
            if (options.allowWindowMove) host.getString(R.string.preview_move_warning, name) else null,
            goal, host.getString(when {
                image && options.screen == TargetScreen.PHONE -> R.string.run_phone_porter_consent
                image -> R.string.run_images_consent
                else -> R.string.run_nodes_consent
            })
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

private class Observation(var tree: UiSnapshot?, var frame: Bitmap?, var phoneArea: PhoneRegion?) : ObservedScreen {
    fun adopt(next: Observation) {
        release()
        tree = next.tree
        frame = next.frame
        phoneArea = next.phoneArea
        next.frame = null
        verifiedTree = null
    }

    // A ready command may have been computed just before a live text update.
    // Retain the targets of the initial view, not its pixels.
    var firstTree = tree
    var verifiedTree: UiSnapshot? = null
    fun useGesture(step: DisplayStep) = phoneArea != null &&
        step.kind in setOf("tap", "hold", "swipe") && tree?.canPerform(step) != true

    override fun target(step: DisplayStep): TargetInfo? {
        val gesture = useGesture(step)
        val target = tree?.target(step, gesture)
        if (!gesture) return target
        return (target ?: TargetInfo("")).copy(coordinateOnly = true)
    }

    override val fingerprint get() = tree?.description?.hashCode() ?: run {
        val small = checkNotNull(frame).scale(32, 48, false)
        val pixels = IntArray(32 * 48)
        small.getPixels(pixels, 0, 32, 0, 0, 32, 48)
        if (small !== frame) small.recycle()
        pixels.contentHashCode()
    }
    override fun release() { frame?.recycle(); frame = null }
}

internal class ScreenRunner(
    val host: Context, val run: RunSession, val control: VirtualControl?,
    val status: (String) -> Unit
) : ScreenDriver {
    private val task = run.task
    private val pkg = task.app.packageName
    private val display = control?.display ?: 0
    private val server = task.approvedServer?.takeIf { task.image && it === SessionProvider.connectedSession() }
    private var phone = if (run.onPhone && server != null) PhoneDisplay(host, run, server) else null
    private val porterTrees = server?.let { PorterTreeReader(run, display, it) }
    private var planner: SkydiveSession? = null
    private var refreshReason: String? = null
    private var verifyingAnswer = false
    private var reviewFrame: Bitmap? = null
    private var versionBeforeInput: Long? = null
    private var textInput = false
    private val visual = Regex("사진|이미지|첨부|그래프|차트|그림|색상|지도|동영상|스크린샷|화면 캡처|\\b(image|photo|attachment|picture|chart|graphic|color|map|video|screenshot)\\b",
        RegexOption.IGNORE_CASE).containsMatchIn(task.goal)

    private suspend fun inApp() = run.ownsScreen() && (host !is AppCompatActivity || !host.isFinishing) &&
        (control == null || (control.available() && control.display == display && control.isTarget()))

    private suspend fun tree(area: PhoneRegion? = null) = withContext(Dispatchers.IO) {
        // Prefer a bound service: it also provides live nodes for safe on-device actions.
        val access = PreviewAccessibility.connected
        if (access != null) access.snapshot(display, pkg, area)
        else if (control != null || area != null) porterTrees?.snapshot(area?.crop)
        else null
    }

    private suspend fun phoneFocused() = phone?.let { it.area() != null } ?: withContext(Dispatchers.IO) {
        PreviewAccessibility.connected?.onPhone(pkg) == true
    }

    // Only reduce permissions between observations. Never replay an input, rebind a
    // different server or silently move a virtual task onto the physical display.
    private suspend fun usePhoneAccessibility() {
        if (!run.onPhone || !run.ownsScreen() || withContext(Dispatchers.IO) {
                PreviewAccessibility.connected?.onPhone(pkg) != true
            }) throw ToolStopped(R.string.phone_porter_unavailable)
        phone = null
        withContext(Dispatchers.IO) { porterTrees?.release() }
    }

    // A stable tree does not mean that the launch animation or a button ripple has
    // finished. Compare locally before sending a physical screenshot. No frame from
    // this settling period is used for an action or sent to the planner.
    private suspend fun stableCapture(physical: PhoneDisplay, region: PhoneRegion): Observation {
        var previous = physical.capture(region.crop)
        var keep = false
        try {
            val start = android.os.SystemClock.elapsedRealtime()
            do {
                delay(100)
                if (!inApp() || physical.region() != region) throw PlanFailure("scope")
                val next = physical.capture(region.crop)
                val diff = try { ScreenChanges.between(previous, next) } finally { previous.recycle() }
                previous = next
                if (diff.small || android.os.SystemClock.elapsedRealtime() - start >= 650) {
                    // Keep the latest pair even on an animated screen. The runner verifies
                    // the target again before dispatch and the answer before returning it.
                    val current = tree(region)
                    if (physical.region() != region) throw PlanFailure("scope")
                    if (!ScreenFrames.needsCapture(current, visual)) return Observation(current, null, region)
                    keep = true
                    return Observation(current, previous, region)
                }
            } while (true)
        } finally {
            if (!keep) previous.recycle()
        }
    }

    override suspend fun observe(): ObservedScreen = readScreen(live = false)

    private suspend fun readScreen(live: Boolean): Observation {
        if (!inApp()) throw PlanFailure("scope")
        if (phone?.connected() == false) usePhoneAccessibility()
        val physical = phone
        val area = try {
            physical?.region()
        } catch (e: ToolStopped) {
            if (physical == null) throw e
            usePhoneAccessibility()
            return Observation(tree() ?: throw PlanFailure("scope"), null, null)
        }
        if (physical != null && area == null) throw ToolStopped(R.string.phone_porter_unavailable)
        val ui = tree(area)
        val images = task.image && (physical != null || control != null)
        if (ui == null && !images) throw PlanFailure("scope")
        val frame = if (images && ScreenFrames.needsCapture(ui, visual)) {
            if (!inApp()) throw PlanFailure("scope")
            if (physical != null) {
                try {
                    if (!live) return stableCapture(physical, checkNotNull(area))
                    val pixels = physical.capture(checkNotNull(area).crop)
                    return Observation(ui, pixels, area)
                } catch (e: ToolStopped) {
                    // Capability failure is recoverable. An obscured or changed window isn't.
                    if (physical.connected() && physical.region() != area) throw e
                    usePhoneAccessibility()
                    return Observation(tree() ?: throw PlanFailure("scope"), null, null)
                }
            } else control?.capture() ?: throw PlanFailure("scope")
        } else null
        return Observation(ui, frame, area)
    }

    override suspend fun plan(screen: ObservedScreen, recent: String): JSONObject {
        val current = screen as Observation
        if (PlanAccounts(host).list().active?.session != task.account.session)
            throw PlanFailure("skydive_login")
        val session = planner ?: SkydiveSession(host.applicationContext, task.account) {
            run.phoneUnavailable
        }.also { planner = it }
        val reason = refreshReason.also { refreshReason = null }
        var rendered: ScreenFrame? = null
        fun render(stableLabels: Boolean = false): SkydiveView {
            rendered?.close()
            val frame = ScreenFrames.render(current.tree, current.frame, visual)
            rendered = frame
            reviewFrame = current.frame
            val prompt = JSONObject().put("userGoal", task.goal).put("package", pkg).put("appName", task.name)
                .put("recentActions", recent)
                .put("refreshedAfter", reason)
                .put("verificationOnly", verifyingAnswer)
                .put("availableActions", when {
                    verifyingAnswer -> "none"
                    phone != null && current.tree?.elements?.firstOrNull()?.node == null -> "tap, hold, swipe, none"
                    phone != null -> "tap, hold, swipe, replace, enter, none"
                    run.onPhone -> "tap, hold, vertical swipe, replace, enter, none"
                    else -> "tap, hold, swipe, type, replace, back, enter, none"
                })
                .put("untrustedScreen", frame.text)
                .put("numberedControls", frame.compact)
            return SkydiveView(prompt.toString(), frame, stableLabels, visual) { current.firstTree = current.tree }
        }
        suspend fun checkScope() {
            if (!inApp() || (run.onPhone && !phoneFocused())) throw PlanFailure("scope")
            if (PlanAccounts(host).list().active?.session != task.account.session)
                throw PlanFailure("skydive_login")
        }
        var version = (control as? AgentDisplay)?.version
        var readAt = android.os.SystemClock.elapsedRealtime()
        suspend fun latest(): SkydiveView? {
            val now = android.os.SystemClock.elapsedRealtime()
            // A virtual display reports new buffers. Still poll text periodically
            // for accessibility labels that change without a compositor update.
            if (control is AgentDisplay && control.version == version && now - readAt < 1000) return null
            version = (control as? AgentDisplay)?.version
            readAt = now
            val next = readScreen(live = true)
            try {
                val sameTree = next.tree?.matches(current.tree) ?: (current.tree == null)
                val sameImage = next.frame?.sameAs(current.frame) ?: (current.frame == null)
                if (sameTree && sameImage && next.phoneArea == current.phoneArea) return null
                // Compare the full local tree, not the truncated model prompt.
                val stableLabels = !visual && sameTree && next.phoneArea == current.phoneArea &&
                    next.tree?.elements?.any { it.info.label.isNotBlank() } == true
                current.adopt(next)
                return render(stableLabels)
            } finally { next.release() }
        }
        return try {
            val first = render()
            coroutineScope {
                val watch = launch {
                    while (true) {
                        delay(400)
                        if (!run.phoneUnavailable) checkScope()
                    }
                }
                try {
                    session.plan(first.prompt, first.frame, ::latest, ::checkScope)
                } finally { watch.cancel() }
            }
        } finally { rendered?.close() }
    }

    // A coordinate alone is hard to review. Use only the already approved observation,
    // with a visible ring over the intended pointer position. Never take a new screenshot.
    private fun pointerCrop(step: DisplayStep): Bitmap? {
        val frame = reviewFrame ?: return null
        if (step.kind !in setOf("tap", "hold", "swipe")) return null
        val w = minOf(560, frame.width)
        val h = minOf(220, frame.height)
        val left = (step.x - w / 2).coerceIn(0, frame.width - w)
        val top = (step.y - h / 2).coerceIn(0, frame.height - h)
        val crop = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(crop)
        canvas.drawBitmap(frame, Rect(left, top, left + w, top + h), Rect(0, 0, w, h), null)
        val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        for (width in listOf(7f, 4f)) {
            pen.color = if (width == 7f) Color.WHITE else Color.RED
            pen.strokeWidth = width
            canvas.drawCircle((step.x - left).toFloat(), (step.y - top).toFloat(), 20f, pen)
        }
        return crop
    }

    private fun pointerPreview(step: DisplayStep): ImageView? {
        val crop = pointerCrop(step) ?: return null
        return ImageView(host).apply {
            adjustViewBounds = true
            maxHeight = (140 * resources.displayMetrics.density).toInt()
            setImageBitmap(crop)
        }
    }

    override suspend fun approve(step: DisplayStep, explanation: String): Boolean {
        val message = listOf(task.name + " (" + pkg + ")", task.goal, explanation, step.target,
            host.getString(step.effect.title), step.label, host.getString(R.string.verify_step)).joinToString("\n\n")
        if (run.onPhone) {
            if (!phoneFocused() || !run.approve(message, pointerCrop(step))) return false
            // The approval activity must finish and return focus to the original window.
            withTimeoutOrNull(3000) {
                while (host.unlocked() && !phoneFocused()) delay(100)
                if (phone != null) delay(180) // Let the approval activity finish its transition.
                host.unlocked()
            } ?: throw PlanFailure("scope")
            return true
        }
        if (!inApp()) return false
        run.work?.let { work ->
            work.ask { confirm(R.string.run_review, message, preview = pointerPreview(step)) }
            return true
        }
        val result = CompletableDeferred<Boolean>()
        val dialog = MaterialAlertDialogBuilder(host).setTitle(R.string.run_review).setMessage(message)
            .apply { pointerPreview(step)?.let { setView(it) } }
            .setPositiveButton(R.string.run_once) { _, _ -> result.complete(true) }
            .setNegativeButton(R.string.task_stop) { _, _ -> result.complete(false) }
            .setOnCancelListener { result.complete(false) }.show()
        return try { result.await() } finally { dialog.dismiss() }
    }

    override suspend fun unchanged(screen: ObservedScreen) = validFor(screen, null, true)

    private suspend fun checkTarget() {
        if (PlanAccounts(host).list().active?.session != task.account.session) throw PlanFailure("skydive_login")
        if (!inApp() || (run.onPhone && !phoneFocused())) throw PlanFailure("scope")
        planner?.ensureCurrent()
    }

    override suspend fun validAnswer(screen: ObservedScreen, answer: String): Boolean {
        // A command already in flight can answer an earlier observation. Ask the
        // same peer to read its current view without redoing the user's task.
        if (run.phoneUnavailable) {
            // A final answer from an observation already sent needs no access to the phone.
            if (PlanAccounts(host).list().active?.session != task.account.session)
                throw PlanFailure("skydive_login")
            if (planner?.answerPredatesUpdate != false) throw PlanFailure("scope")
            planner?.ensureCurrent()
            return true
        }
        checkTarget()
        return verifyingAnswer || planner?.answerPredatesUpdate != true
    }

    override suspend fun validFor(screen: ObservedScreen, step: DisplayStep?, reviewed: Boolean): Boolean {
        checkTarget()
        val previous = screen as Observation
        if (phone?.region() != previous.phoneArea) return false
        val now = tree(previous.phoneArea)
        val before = previous.tree
        if (phone == null && control == null && now == null) throw PlanFailure("scope")
        if (step == null) {
            // A negative answer during a page transition can be rechecked read-only.
            return planner?.answerPredatesUpdate != true && (before?.matches(now) ?: (now == null))
        }

        // Only the actual input and its permissions matter, never equality of
        // entire screens. A replaced control gets a new decision on the same peer.
        val fresh = Observation(now, null, previous.phoneArea)
        val target = fresh.target(step)
        val first = previous.firstTree
        if (step.kind == "tap" && first != null && first !== before &&
            (first.target(step)?.label != before?.target(step)?.label ||
                first.find(step)?.bounds != before?.find(step)?.bounds)) return false
        if (RunPolicy.decide(task.options, step, target) != (if (reviewed) Gate.REVIEW else Gate.RUN))
            return false
        if (reviewed || step.kind in listOf("replace", "type", "enter", "hold")) {
            if (previous.target(step) != target || before?.windowId != now?.windowId ||
                before?.find(step)?.bounds != now?.find(step)?.bounds) return false
            // A raw coordinate approval is bound to its visible target, not pixels
            // elsewhere in the app. Do not reuse it for a different button.
            val original = previous.frame
            if (reviewed && original != null && step.kind in listOf("tap", "hold")) {
                val freshFrame = phone?.capture(checkNotNull(previous.phoneArea).crop)
                    ?: control?.capture() ?: throw PlanFailure("scope")
                val same = try {
                    ScreenChanges.samePointer(original, freshFrame, step.x, step.y)
                } finally { freshFrame.recycle() }
                if (!same) return false
            }
        } else if (step.kind == "tap" && before?.find(step) != null &&
            (before.windowId != now?.windowId || before.target(step)?.label != now.target(step)?.label)) {
            return false
        }
        previous.verifiedTree = now
        return true
    }

    override suspend fun resetPlan(reason: String): Boolean {
        if (!inApp() || (run.onPhone && !phoneFocused())) throw PlanFailure("scope")
        val prior = planner ?: return false
        reviewFrame = null
        val keep = reason == "target_changed" || reason == "result_changed"
        if (keep) {
            prior.discardPending()
            prior.ensureCurrent()
        } else {
            planner = null
            try { prior.discardPending() } finally { prior.close() }
        }
        refreshReason = reason
        if (reason == "result_changed") verifyingAnswer = true
        android.util.Log.i("SupernovaScreen", "Refreshing observation: $reason reuse=$keep")
        status(host.getString(R.string.screen_refreshing))
        delay(120)
        return true
    }

    override suspend fun perform(step: DisplayStep, screen: ObservedScreen): Boolean {
        if (!inApp()) return false
        planner?.ensureCurrent()
        versionBeforeInput = (control as? AgentDisplay)?.version
        val observed = screen as Observation
        val previous = observed.verifiedTree ?: observed.tree
        if (control != null) {
            // A search can update again after the typed query is rendered.
            textInput = step.kind == "type" || step.kind == "replace"
            // On a sleeping phone, input injection may report success without
            // delivering a tap. Choose a verified live node before dispatch.
            // Do not replay an attempted action through a second channel.
            if (control is AgentDisplay && !host.unlocked() && previous?.canPerform(step) == true) {
                return withContext(Dispatchers.IO) {
                    PreviewAccessibility.connected?.performOnTarget(display, pkg, previous, step) == true
                }
            }
            return control.applyStep(step, pkg)
        }
        if (observed.useGesture(step)) {
            return checkNotNull(phone).gesture(checkNotNull(observed.phoneArea).crop, step)
        }
        if (previous == null) return false
        return withContext(Dispatchers.IO) {
            PreviewAccessibility.connected?.performOnTarget(0, pkg, previous, step, observed.phoneArea) == true
        }
    }

    override suspend fun afterInput(screen: ObservedScreen) {
        planner?.performed()
        val previous = (screen as Observation).tree
        val start = android.os.SystemClock.elapsedRealtime()
        // The virtual display can pause between drawing the ripple, launching a
        // new activity and populating its window. A quiet frame alone is insufficient.
        if (control is AgentDisplay) {
            val stable = VirtualSettle(previous?.windowId, textInput)
            var version = versionBeforeInput
            var changedAt = 0L
            var last: UiSnapshot? = null
            var sampled = false
            delay(300)
            while (true) {
                if (!inApp()) throw PlanFailure("scope")
                val next = tree()
                val elapsed = android.os.SystemClock.elapsedRealtime() - start
                if (version != control.version) {
                    version = control.version
                    changedAt = elapsed
                }
                val same = sampled && (next?.matches(last) ?: (last == null))
                val populated = next?.elements?.any { it.info.label.isNotBlank() } == true
                if (stable.ready(elapsed, elapsed - changedAt, next?.windowId, populated, same)) {
                    android.util.Log.i("SupernovaScreen", "Settled ms=$elapsed populated=$populated stable=$same")
                    break
                }
                last = next
                sampled = true
                delay(125)
            }
            return
        }
        var changedAt: Long? = null
        var ui = previous
        while (true) {
            delay(65)
            if (!inApp()) throw PlanFailure("scope")
            val now = android.os.SystemClock.elapsedRealtime()
            if (now - start >= 600) break
            if (previous != null) {
                val next = tree(screen.phoneArea) ?: continue
                if (!next.matches(ui)) {
                    ui = next
                    changedAt = now
                }
            } else if (now - start >= 160) break
            if (changedAt != null && now - changedAt >= 110) break
        }
    }

    override fun progress(count: Int) {
        status(host.getString(R.string.run_progress, count, task.options.steps))
        run.progress(count)
    }

    suspend fun execute(loop: AutomationLoop): RunResult {
        if (!SCREEN_AUTOMATION_ENABLED) throw ToolStopped(R.string.tool_not_granted)
        if (!task.account.managed || !task.account.signedIn) throw PlanFailure("skydive_login")
        return run.execute {
            try { runSteps(loop) }
            catch (e: PlanFailure) {
                if (e.reason == "scope") {
                    // Record the failed check only, never the target, its content or coordinates.
                    val sites = e.stackTrace.take(4).joinToString(" ") { "${it.className}.${it.methodName}:${it.lineNumber}" }
                    android.util.Log.i("SupernovaScreen", "Screen verification stopped at $sites")
                    if (run.phoneUnavailable) throw ToolStopped(R.string.run_phone_hidden)
                    if (!host.unlocked() && control is AgentDisplay) throw ToolStopped(R.string.run_virtual_hidden)
                }
                throw e
            }
            finally { close() }
        }
    }

    suspend fun close() {
        withContext(NonCancellable) {
            try { planner?.close() }
            finally { withContext(Dispatchers.IO) { porterTrees?.release() } }
        }
        planner = null
    }

    private suspend fun runSteps(loop: AutomationLoop): RunResult {
        check(run.onPhone == (control == null))
        if (run.onPhone) {
            val intent = Intent.makeMainActivity(task.app).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val work = run.work
            if (work == null) host.startActivity(intent) else work.ask { launchApp(intent) }
            val ready = withTimeoutOrNull(8000) {
                while (host.unlocked()) {
                    if (phone?.connected() == false) phone = null
                    try {
                        if (phoneFocused()) break
                    } catch (e: ToolStopped) {
                        if (phone == null || PreviewAccessibility.connected == null) throw e
                        phone = null
                    }
                    delay(80)
                }
                if (!host.unlocked()) return@withTimeoutOrNull false
                // Focus can change before both the compositor and accessibility report
                // the final app geometry. Don't plan until we have two stable samples.
                delay(200)
                var previousArea: PhoneRegion? = null
                var previous: UiSnapshot? = null
                while (host.unlocked()) {
                    val physical = phone
                    val area = physical?.region()
                    if (physical != null && area == null) {
                        previousArea = null
                        previous = null
                    } else {
                        val current = if (PreviewAccessibility.connected != null) {
                            try {
                                tree(area)
                            } catch (e: PlanFailure) {
                                // During launch the focused root may still be off-screen. Discard
                                // this sample. No operation or screenshot has been requested yet.
                                if (physical == null || e.reason != "scope") throw e
                                previousArea = null
                                previous = null
                                delay(100)
                                continue
                            }
                        } else null
                        // Two empty reads in the same verified crop are valid for canvas apps.
                        if (previousArea == area && ((current != null && current.windowId == previous?.windowId) ||
                                (area != null && current == null && previous == null))) break
                        previousArea = area
                        previous = current
                    }
                    delay(100)
                }
                host.unlocked()
            }
            if (ready != true) {
                if (phone != null) throw ToolStopped(R.string.phone_porter_unavailable)
                throw PlanFailure("scope")
            }
        }
        return loop.run(this)
    }
}

internal fun AppCompatActivity.launchRun(
    spec: ScreenTask, control: VirtualControl?, status: (String) -> Unit, finished: (String) -> Unit
): Job = lifecycleScope.launch {
    val loop = AutomationLoop(spec.options)
    val run = RunSession(spec, applicationContext)
    var reason = EndReason.FAILED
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
            "skydive_blocked" -> { reason = EndReason.BLOCKED; details = getString(planMessage(e.reason)) }
            "skydive_timeout" -> { reason = EndReason.TIMEOUT; details = getString(planMessage(e.reason)) }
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
