package com.supernova.agent

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Rect
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Read-only lab probe. Only the two fixed, signed fixture packages may be observed. */
internal object PorterTreeProbe {
    private const val PHONE = "com.supernova.controlsfixture"
    private val buttons = setOf("Apple", "Pear", "Mango")

    suspend fun run(ctx: Context, testContext: Context, account: PlanAccount, server: IPorterSession,
                    report: (String) -> Unit) = withContext(Dispatchers.Main) {
        check(ctx.unlocked() && AgentWork.active == null && RunSession.active == null)
        check(ctx.packageManager.checkSignatures(ctx.packageName, PHONE) == PackageManager.SIGNATURE_MATCH)
        val virtual = ComponentName(testContext, LabBoard::class.java)
        check(virtual.packageName == "com.supernova.agent.test")
        for (screen in listOf(TargetScreen.PHONE, TargetScreen.VIRTUAL)) {
            val target = if (screen == TargetScreen.PHONE) ComponentName(PHONE, "$PHONE.Board") else virtual
            val task = ScreenTask(target, "Fruit", "Read controls", true, account,
                RunOptions(screen = screen, notify = false, history = false))
            val run = RunSession(task, ctx)
            lateinit var reader: PorterTreeReader
            var area: Rect? = null
            suspend fun measure(display: Int) = withContext(Dispatchers.IO) {
                check(run.ownsScreen() && SessionProvider.connectedSession() === server)
                val pkg = target.packageName
                val region = if (run.onPhone) PhoneDisplay(ctx, run, server).region()
                    ?: throw LabFailure("fixture_not_visible") else null
                area = region?.crop
                val inactive = object : IFileCheck.Stub() { override fun active() = false }
                check(server.screenTree(display, pkg, area, inactive)?.getString("blocked") == "scope")
                reader = PorterTreeReader(run, display, server)
                try {
                    repeat(10) { index ->
                        val start = SystemClock.elapsedRealtimeNanos()
                        val tree = reader.snapshot(area)
                        val readMs = (SystemClock.elapsedRealtimeNanos() - start) / 1e6
                        val access = PreviewAccessibility.connected
                        val nativeStart = SystemClock.elapsedRealtimeNanos()
                        val native = access?.snapshot(display, pkg, region)
                        val nativeMs = if (access != null) (SystemClock.elapsedRealtimeNanos() - nativeStart) / 1e6 else null
                        val match = if (access != null) tree?.matches(native) == true else null
                        val labels = tree != null && tree.elements.filter { it.clickable }
                            .map { it.info.label }.containsAll(buttons) &&
                            (!run.onPhone || tree.elements.any { it.info.label == "Step 0" })
                        val compact = !ScreenFrames.needsCapture(tree)
                        report("trees=$screen index=${index + 1} readMs=$readMs connected=${access != null} " +
                            "nativeMs=$nativeMs match=$match labels=$labels compact=$compact nodes=${tree?.elements?.size}")
                        check(labels && compact && match != false && tree != null && tree.elements.all { it.node == null })
                    }
                    // On the phone this also exercises the remote crop check with the correct owner.
                    expectScopeFailure(reader, area?.let { Rect(it).apply { offset(40, 40) } } ?: Rect())
                } finally {
                    reader.release()
                }
            }
            run.execute {
                if (run.onPhone) measure(0)
                else AgentDisplay.use(ctx, task, {}) { measure(it.display) }
                RunResult(EndReason.COMPLETE)
            }
            expectScopeFailure(reader, area)
            report("trees=$screen reads=10 inactiveBlocked=true wrongAreaBlocked=true staleBlocked=true")
        }
    }

    private suspend fun expectScopeFailure(reader: PorterTreeReader, area: Rect?) {
        try {
            reader.snapshot(area)
            throw LabFailure("tree_out_of_scope")
        } catch (error: PlanFailure) {
            if (error.reason != "scope") throw error
        }
    }
}
