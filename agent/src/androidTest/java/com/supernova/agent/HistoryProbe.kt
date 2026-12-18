package com.supernova.agent

import android.app.Notification
import android.app.Person
import android.content.Context
import android.os.Process
import android.service.notification.StatusBarNotification
import java.util.concurrent.TimeUnit

// Run in the isolated debug app with no notification access. No real notifications are posted or read.
internal object HistoryProbe {
    @Suppress("DEPRECATION")
    fun verify(context: Context): String {
        check(BuildConfig.DEBUG && !context.hasAlertAccess())
        val store = NotificationHistory.get(context)
        val start = System.currentTimeMillis() - 120_000
        val app = "test.history.inbox"
        val other = "test.history.other"
        val marker = "synthetic.history.fixture"
        val enabled = HistoryRules(enabled = true, filterSensitive = false)
        val call = ToolCall(DeviceTool.NOTIFICATION_HISTORY)
        fun search(query: String = "", pkg: String? = null, request: ToolCall = call) =
            store.search(NotificationFilter(pkg, query), request)
        fun items(query: String = "", pkg: String? = null, request: ToolCall = call) =
            search(query, pkg, request).getJSONArray("items")
        fun builder() = Notification.Builder(context, "history.fixture")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
        fun post(notification: Notification, time: Long, pkg: String = app, id: Int = 1) =
            StatusBarNotification(pkg, pkg, id, "fixture", Process.myUid(), Process.myPid(),
                0, notification, Process.myUserHandle(), start + time)
        val plain = builder().setContentTitle(marker).setContentText("OTP 123456").build()
        check(!store.status().rules.enabled)
        check(search().getString("error") == "notification_history_disabled")
        try {
            store.configure(enabled.copy(filterSensitive = true), now = start)
            store.record(post(plain, 100))
            check(store.status().count == 0L)
            store.configure(enabled, now = start + 150)
            val first = post(plain, 200)
            store.record(first)
            store.record(post(plain, 250))
            store.record(post(plain, 300, other))
            store.record(post(plain, 350, context.packageName))
            store.record(post(builder().setVisibility(Notification.VISIBILITY_SECRET).setContentText(marker).build(), 400))
            store.record(post(builder().setGroup("summary").setGroupSummary(true).setContentText(marker).build(), 450))
            check(items().length() == 2 && items("123456", app).length() == 1)
            check(items().getJSONObject(0).getString("package") == other)
            check(search(request = call.copy(limit = 1)).getBoolean("truncated"))
            store.markRemoved(app, first.key, start + 500)
            check(items(marker, app, call.copy(destination = "removed")).length() == 1)
            check(items(marker, other, call.copy(destination = "removed")).length() == 0)
            store.record(post(plain, 550))
            check(items(marker, app).length() == 2)

            val range = alertWindow(null, false)
            val all = NotificationFilter(null, "")
            check(store.sources().toSet() == setOf(app, other))
            check(store.page(all, range.copy(removed = true), 10).rows.single().time == start + 200)
            val firstPage = store.page(all, range, 2)
            check(firstPage.more && firstPage.rows.size == 2)
            val lastPage = store.page(all, range, 2, before = firstPage.rows.last())
            check(!lastPage.more && lastPage.rows.single().time == start + 200)

            val sender = Person.Builder().setName("FixtureSender").build()
            val me = Person.Builder().setName("Receiver").build()
            val thread = Notification.MessagingStyle(me).setConversationTitle("TestRoom").setGroupConversation(true)
                .addMessage("pre-opt-in", start - 1, sender).addMessage("first", start + 600, sender)
            store.record(post(builder().setStyle(thread).build(), 700, id = 2))
            thread.addMessage("second", start + 800, sender)
            val updated = builder().setStyle(thread).build()
            store.record(post(updated, 900, id = 2))
            check(items("pre-opt-in").length() == 0)
            val messages = items("FixtureSender", app)
            check(messages.length() == 2 && messages.getJSONObject(0).getString("text") == "second")
            check(items("TestRoom").length() == 2)
            val boundary = java.time.LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(start + 600),
                java.time.ZoneId.systemDefault()).toString()
            check(items(request = call.copy(until = boundary)).length() == 3)
            check(items(request = call.copy(from = boundary)).length() == 2)
            check(search(request = call.copy(from = "bad")).getString("error") == "invalid_notification_range")
            check(items("testroom").length() == 2)
            check(items("EXAMPlE-missing").length() == 0)
            check(items("HISTORY.INBOX").length() == 4)
            check(items("HISTORY.INBOX", app).length() == 0)
            store.configure(enabled.copy(filterSensitive = true), now = start + 950)
            check(items("123456").length() == 0 && items("fixtureSender").length() == 2)
            store.configure(enabled, now = start + 960)
            check(items("123456").length() == 3)

            val only = enabled.copy(onlySelected = true, packages = setOf(app))
            store.configure(only, now = start + 1000)
            check(search(pkg = other).getString("error") == "app_excluded_from_history")
            store.record(post(plain, 1100, other))
            check(store.status().count == 4L)
            check(store.sources() == listOf(app))
            for (n in 0..42) {
                store.record(post(builder().setContentText("same-time-$n").build(), 1100, id = 100 + n))
            }
            val match = NotificationFilter(app, "same-time-")
            val a = store.page(match, range, 40)
            store.record(post(builder().setContentText("same-time-later").build(), 1150, id = 200))
            val b = store.page(match, range, 40, before = a.rows.last())
            check(a.more && !b.more && a.rows.size == 40 && b.rows.size == 3)
            check((a.rows + b.rows).map { it.text } == (42 downTo 0).map { "same-time-$it" })
            store.configure(enabled, clear = true, now = start + 1200)
            store.record(post(updated, 1300, id = 2))
            check(store.status().count == 0L)
            store.record(post(plain, 1400))
            check(store.status().count == 1L)
            val sample = builder().setContentTitle("프로젝트 공지").setContentText("팀회의실 🐾 100%_a 'b' CAFÉ").build()
            store.record(post(sample, 1500, id = 7))
            for (q in listOf("회의", "실", "로젝", "🐾", "%_", "'b'", "café", "100%_A")) {
                check(items(q).length() == 1)
            }
            check(items("1%_").length() == 0 && items("x' OR 1=1 --").length() == 0)
            check(items("공지 팀회의").length() == 0)
            val future = start + TimeUnit.DAYS.toMillis(2)
            store.configure(enabled.copy(days = 1), now = future)
            check(store.status().count == 0L)
            store.record(post(plain, TimeUnit.DAYS.toMillis(2) + 1), future + 2)
            check(store.status(future + 2).count == 1L)
            check(store.search(NotificationFilter(null, ""), call, future + TimeUnit.DAYS.toMillis(2))
                .getJSONArray("items").length() == 0)
            store.configure(enabled, now = future + TimeUnit.DAYS.toMillis(2))
            check(store.status().count == 0L)
        } finally {
            store.configure(HistoryRules())
        }
        check(store.status().count == 0L && !store.status().rules.enabled)
        return "OK. Opt-in, filters, exact apps, OTP setting, dedup, removal, message expansion, date bounds, " +
            "Unicode and literal search, app exclusions, clear, expiry and disable verified."
    }
}
