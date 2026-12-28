package com.supernova.agent

import android.app.Instrumentation
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import com.supernova.agent.fixture.PhoneProbe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** For an isolated debug emulator with the service and notifications already enabled. */
internal object PhoneProbeTest {
    fun verify(test: Instrumentation) {
        val context = test.targetContext
        check(BuildConfig.DEBUG && android.os.Build.MODEL.startsWith("sdk_gphone"))
        val host = test.startActivitySync(Intent(context, AgentActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        val app = ComponentName(test.context, PhoneProbe::class.java)
        val task = ScreenTask(app, "Probe", "Select First", false, PlanAccount("", "", "", ""),
            RunOptions(screen = TargetScreen.PHONE, history = false))
        val manager = context.getSystemService(NotificationManager::class.java)
        runBlocking {
            withTimeout(30000) {
                while (PreviewAccessibility.connected == null) delay(150)
                val access = checkNotNull(PreviewAccessibility.connected)
                check(access.snapshot(0, app.packageName) == null)
                val session = RunSession(task, context)
                val job = launch(Dispatchers.Main) {
                    session.execute {
                        host.startActivity(Intent.makeMainActivity(app).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        suspend fun awaitLabel(label: String): UiSnapshot = withContext(Dispatchers.IO) {
                            var snapshot: UiSnapshot?
                            do {
                                delay(200)
                                snapshot = access.snapshot(0, app.packageName)
                            } while (snapshot == null || !snapshot.description.contains(label, ignoreCase = true))
                            snapshot
                        }
                        val first = awaitLabel("First")
                        check(access.snapshot(0, context.packageName) == null)
                        val step = DisplayStep("tap", 360, 640, 0, 0, "", Effect.NAVIGATE, "First", true)
                        check(RunPolicy.decide(task.options, step, first.target(step)) == Gate.RUN)
                        check(access.performOnTarget(0, app.packageName, first, step))
                        awaitLabel("Second")
                        check(!access.performOnTarget(0, app.packageName, first, step))
                        session.approve("Probe")
                        error("Unexpected approval")
                    }
                }
                var notification: android.app.Notification?
                do {
                    delay(100)
                    notification = manager.activeNotifications.firstOrNull { it.id == RunSession.ID }?.notification
                } while (notification?.contentIntent == null)
                check(notification.actions.size == 2)
                notification.actions.first().actionIntent.send()
                job.join()
                check(job.isCancelled && RunSession.active == null)
                check(access.snapshot(0, app.packageName) == null)
            }
        }
    }
}
