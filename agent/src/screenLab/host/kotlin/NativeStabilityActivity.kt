package com.supernova.agent

import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** Shell-only lab host. All observations and actions are restricted to the signed fixture. */
class NativeStabilityActivity : ComponentActivity() {
    private var started = false

    override fun onPostResume() {
        super.onPostResume()
        if (started) return
        started = true
        val batch = intent.getIntExtra("batch", 1)
        lifecycleScope.launch {
            try {
                require(batch in 1..3)
                check(packageManager.checkSignatures(packageName, PKG) == PackageManager.SIGNATURE_MATCH)
                check(unlocked() && AgentWork.active == null && RunSession.active == null)
                val account = checkNotNull(PlanAccounts(this@NativeStabilityActivity).list().active)
                check(account.signedIn)
                val access = withTimeout(8000) { PreviewAccessibility.connection.filterNotNull().first() }
                val target = ComponentName(PKG, "$PKG.Board")
                val task = ScreenTask(target, "Fixture", "Apple", false, account,
                    RunOptions(screen = TargetScreen.PHONE, steps = 10, history = false))
                check(lifecycle.currentState == Lifecycle.State.RESUMED && !isFinishing)
                RunSession(task, this@NativeStabilityActivity).execute {
                    check(unlocked() && RunSession.ownsPhone(PKG))
                    check(lifecycle.currentState == Lifecycle.State.RESUMED && !isFinishing)
                    startActivity(Intent.makeMainActivity(target).addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
                    withContext(Dispatchers.IO) {
                        withTimeout(8000) {
                            var last: UiSnapshot? = null
                            while (true) {
                                val initial = access.snapshot(0, PKG)
                                if (initial != null && valid(initial, 0) && initial.matches(last)) break
                                last = initial
                                delay(100)
                            }
                        }
                        repeat(10) { measure(access, batch, it) }
                    }
                    RunResult(EndReason.COMPLETE)
                }
                Log.i(TAG, "done batch=$batch")
            } catch (e: Exception) {
                val source = e.stackTrace.firstOrNull { it.className.startsWith(NativeStabilityActivity::class.java.name) }
                Log.i(TAG, "failed batch=$batch class=${e.javaClass.simpleName} line=${source?.lineNumber}")
                if (e is CancellationException) throw e
            } finally {
                finish()
            }
        }
    }

    private fun valid(ui: UiSnapshot, step: Int): Boolean {
        val labels = ui.elements.map { it.info.label }
        return labels.containsAll(listOf("Pear", "Apple", "Mango", "Step $step")) &&
            labels.count { it.startsWith("Step ") } == 1
    }

    private suspend fun measure(access: PreviewAccessibility, batch: Int, step: Int) {
        var readMs = -1.0
        var clickAckMs = -1.0
        var polls = 0
        var ok = false
        try {
            currentCoroutineContext().ensureActive()
            check(unlocked() && RunSession.ownsPhone(PKG) && PreviewAccessibility.connected === access)
            check(access.onPhone(PKG))
            val begin = SystemClock.elapsedRealtimeNanos()
            val ui = checkNotNull(access.snapshot(0, PKG))
            readMs = (SystemClock.elapsedRealtimeNanos() - begin) / 1e6
            check(valid(ui, step))
            val node = checkNotNull(ui.elements.single { it.info.label == "Apple" && it.clickable }.node)
            check(node.refresh() && node.isEnabled && node.isClickable && node.isVisibleToUser &&
                !node.isPassword && node.packageName?.toString() == PKG && node.windowId == ui.windowId &&
                (node.text ?: node.contentDescription)?.toString() == "Apple")
            currentCoroutineContext().ensureActive()
            check(unlocked() && RunSession.ownsPhone(PKG) && access.onPhone(PKG))
            val click = SystemClock.elapsedRealtimeNanos()
            check(node.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            while (true) {
                currentCoroutineContext().ensureActive()
                check(PreviewAccessibility.connected === access && RunSession.ownsPhone(PKG))
                polls++
                val after = checkNotNull(access.snapshot(0, PKG))
                clickAckMs = (SystemClock.elapsedRealtimeNanos() - click) / 1e6
                check(clickAckMs <= 2000 && after.windowId == ui.windowId)
                if (valid(after, step + 1)) {
                    ok = true
                    return
                }
                check(valid(after, step))
                delay(20)
            }
        } finally {
            Log.i(TAG, "$batch,$step,$readMs,$clickAckMs,$polls,$ok")
        }
    }

    private companion object {
        const val TAG = "SupernovaStable"
        const val PKG = "com.supernova.controlsfixture"
    }
}
