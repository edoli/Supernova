package com.supernova.agent

import android.app.Instrumentation
import android.app.Notification
import android.content.Intent
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import androidx.core.view.children
import androidx.recyclerview.widget.RecyclerView

// Isolated, disposable emulator only. No chat account or network required.
internal object TimelineProbe {
    @Suppress("DEPRECATION")
    fun verify(test: Instrumentation): String {
        val app = test.targetContext
        check(BuildConfig.DEBUG && Build.PRODUCT.startsWith("sdk_") && app.hasAlertAccess())
        val store = NotificationHistory.get(app)
        check(!store.status().rules.enabled)
        val now = System.currentTimeMillis()
        val pkg = "com.android.settings"
        store.configure(HistoryRules(enabled = true, onlySelected = true, packages = setOf(pkg)), now = now - 300000)
        try {
            for (id in 1..4) {
                val body = if (id == 2) "Morning coffee" else "Lunch at the park"
                val n = Notification.Builder(app, "timeline").setContentTitle("Fixture $id")
                    .setContentText(body).setSmallIcon(android.R.drawable.ic_dialog_info).build()
                val post = StatusBarNotification(pkg, pkg, id, "test", Process.myUid(), Process.myPid(),
                    0, n, Process.myUserHandle(), now - 1000 * id)
                store.record(post)
                if (id == 2) store.markRemoved(pkg, post.key, now)
            }
            val activity = test.startActivitySync(Intent(app, NotificationTimelineActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            val root = activity.window.decorView
            fun View.descendants(): Sequence<View> = sequence {
                yield(this@descendants)
                if (this@descendants is ViewGroup) for (child in children) yieldAll(child.descendants())
            }
            fun views() = root.descendants().filter { it.isShown }
            fun waitFor(main: Boolean = true, condition: () -> Boolean) {
                val deadline = SystemClock.elapsedRealtime() + 20000
                while (SystemClock.elapsedRealtime() < deadline) {
                    var done = false
                    if (main) test.runOnMainSync { done = condition() } else done = condition()
                    if (done) return
                    SystemClock.sleep(100)
                }
                error("Timeline state not reached")
            }
            fun list() = views().filterIsInstance<RecyclerView>().first()
            fun size() = list().adapter!!.itemCount
            fun text(label: Int) = views().filterIsInstance<TextView>().first { it.text.toString() == app.getString(label) }
            fun search(value: String) = test.runOnMainSync { views().filterIsInstance<EditText>().first().setText(value) }
            waitFor { size() == 4 && list().childCount >= 2 }
            search("coffee")
            waitFor { size() == 1 && views().filterIsInstance<TextView>().any { it.text.toString() == "Fixture 2" } }
            search("")
            waitFor { size() == 4 }
            test.runOnMainSync { text(R.string.timeline_removed_only).performClick() }
            waitFor { size() == 1 }
            test.runOnMainSync { text(R.string.timeline_removed_only).performClick() }
            waitFor { size() == 4 && list().childCount >= 2 }
            test.runOnMainSync {
                fun card(i: Int) = (list().getChildAt(i) as ViewGroup).getChildAt(1)
                check(card(0).performLongClick())
                check(card(1).performClick())
                check(views().filterIsInstance<TextView>().any { it.text.toString() == app.getString(R.string.timeline_selected, 2) })
                text(R.string.timeline_ask).performClick()
            }
            val ui = test.uiAutomation
            waitFor(main = false) {
                val screen = ui.rootInActiveWindow
                screen != null && screen.findAccessibilityNodeInfosByText("Fixture 1").isNotEmpty() &&
                    screen.findAccessibilityNodeInfosByText("Fixture 2").isNotEmpty() &&
                    screen.findAccessibilityNodeInfosByText("Fixture 3").isEmpty()
            }
            check(AgentWork.active == null)
            test.runOnMainSync { activity.finish() }
            return "OK. Timeline, keyword, removed filter, multi-select and review of only two previews. No send."
        } finally {
            store.configure(HistoryRules())
        }
    }
}
