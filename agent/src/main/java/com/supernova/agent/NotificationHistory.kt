package com.supernova.agent

import android.app.NotificationManager
import android.content.ComponentName
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.provider.Settings
import android.service.notification.StatusBarNotification
import androidx.core.database.sqlite.transaction
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal fun Context.hasAlertAccess() = getSystemService(NotificationManager::class.java)
    .isNotificationListenerAccessGranted(ComponentName(this, AgentNotifications::class.java))

internal fun Context.alertAccessIntent(): Intent {
    val detail = Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
        .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME,
            ComponentName(this, AgentNotifications::class.java).flattenToString())
    return if (detail.resolveActivity(packageManager) == null)
        Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS) else detail
}

internal data class HistoryStatus(val rules: HistoryRules, val since: Long, val count: Long, val gaps: Boolean)

// One serialized store for listener callbacks, settings, searches and the expiry worker.
// Settings and the affected rows change in the same transaction.
internal class NotificationHistory private constructor(private val applicationContext: Context) :
    SQLiteOpenHelper(applicationContext, "notification-history.db", null, 2) {

    private data class State(
        val rules: HistoryRules = HistoryRules(), val since: Long = 0,
        val collectFrom: Long = 0
    ) {
        fun earliest(now: Long) = maxOf(since, rules.oldest(now))
    }

    @Volatile private var cached: State? = null
    @Volatile private var gaps = false
    private val queue = ThreadPoolExecutor(0, 1, 30, TimeUnit.SECONDS, ArrayBlockingQueue(128)) { _, _ ->
        gaps = true
    }

    override fun onCreate(db: SQLiteDatabase) = db.createAlertTables()

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) =
        error("Unsupported notification history version: $oldVersion")

    private fun state(): State = cached ?: readableDatabase.rawQuery(
        "SELECT since,collectFrom,days,onlySelected,packages,filterSensitive FROM policy", null
    ).use { c ->
        if (!c.moveToFirst()) State() else {
            val packages = JSONArray(c.getString(4))
            State(HistoryRules(c.getLong(0) > 0, c.getInt(2), c.getInt(3) != 0,
                (0 until packages.length()).mapTo(mutableSetOf()) { packages.getString(it) },
                c.getInt(5) != 0), c.getLong(0), c.getLong(1))
        }
    }.also { cached = it }

    // The timeline needs the date boundary, not a count of every retained row on each keystroke.
    @Synchronized fun availableSince(now: Long = System.currentTimeMillis()): Long? {
        val s = state()
        return if (s.rules.enabled) s.earliest(now) else null
    }

    @Synchronized fun status(now: Long = System.currentTimeMillis()): HistoryStatus {
        val s = state()
        val count = DatabaseUtils.queryNumEntries(readableDatabase, "entries", "ts >= ?",
            arrayOf(s.rules.oldest(now).toString()))
        return HistoryStatus(s.rules, s.since, count, gaps)
    }

    @Synchronized fun configure(rules: HistoryRules, clear: Boolean = false, now: Long = System.currentTimeMillis()) {
        val old = state()
        val reset = clear || !rules.enabled || !old.rules.enabled
        val since = when {
            !rules.enabled -> 0L
            reset -> now
            else -> old.since
        }
        val next = State(rules, since, now)
        writableDatabase.transaction {
            if (reset) {
                delete("entries", null, null)
            } else {
                // Extending retention must not revive rows awaiting the next expiry worker.
                prune(now, if (rules.days < old.rules.days) rules else old.rules)
                if (rules.onlySelected != old.rules.onlySelected || rules.packages != old.rules.packages) {
                    val excluded = mutableListOf<String>()
                    rawQuery("SELECT DISTINCT app FROM entries", null).use { c ->
                        while (c.moveToNext()) {
                            val pkg = c.getString(0)
                            if (!rules.accepts(pkg)) excluded.add(pkg)
                        }
                    }
                    for (pkg in excluded) delete("entries", "app=?", arrayOf(pkg))
                }
            }
            replaceOrThrow("policy", null, ContentValues().apply {
                put("id", 1)
                put("since", next.since)
                put("collectFrom", next.collectFrom)
                put("days", rules.days)
                put("onlySelected", rules.onlySelected)
                put("packages", JSONArray(rules.packages).toString())
                put("filterSensitive", rules.filterSensitive)
            })
        }
        cached = next
        if (reset) gaps = false
        val work = WorkManager.getInstance(applicationContext)
        if (rules.enabled) {
            work.enqueueUniquePeriodicWork(WORK, ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<HistoryExpiry>(1, TimeUnit.DAYS).build())
        } else work.cancelUniqueWork(WORK)
    }

    @Synchronized fun expire() = prune(System.currentTimeMillis(), state().rules)

    private fun prune(now: Long, rules: HistoryRules) {
        writableDatabase.delete("entries", "ts < ?", arrayOf(rules.oldest(now).toString()))
    }

    fun enqueue(post: StatusBarNotification, removed: Boolean) {
        if (post.packageName == applicationContext.packageName || cached?.rules?.accepts(post.packageName) == false) return
        val observed = System.currentTimeMillis()
        queue.execute {
            try {
                if (removed) markRemoved(post.packageName, post.key, observed) else record(post)
            } catch (_: Exception) {
                // Never log the notification or let malformed third-party extras kill the listener.
                gaps = true
            }
        }
    }

    @Synchronized fun record(post: StatusBarNotification, now: Long = System.currentTimeMillis()) {
        val s = state()
        val pkg = post.packageName
        if (pkg == applicationContext.packageName || !s.rules.accepts(pkg)) return
        val items = post.historyItems(maxOf(s.collectFrom, s.rules.oldest(now)), s.rules.filterSensitive)
        if (items.isEmpty()) return
        val source = post.key
        writableDatabase.transaction {
            for (item in items) {
                if (!hasAlert(source, item)) insertAlert(pkg, source, item)
            }
        }
    }

    @Synchronized fun markRemoved(pkg: String, source: String, now: Long) {
        if (!state().rules.accepts(pkg)) return
        writableDatabase.execSQL("UPDATE entries SET removed=? WHERE source=? AND removed IS NULL AND ts<=?",
            arrayOf<Any>(now, source, now))
    }

    @Synchronized fun search(filter: NotificationFilter, call: ToolCall, now: Long = System.currentTimeMillis()): JSONObject {
        val s = state()
        val result = JSONObject()
        if (!s.rules.enabled) return result.put("error", "notification_history_disabled")
        val pkg = filter.packageName
        if (pkg != null && !s.rules.accepts(pkg)) return result.put("error", "app_excluded_from_history")
        val window = HistoryWindow.parse(call) ?: return result.put("error", "invalid_notification_range")
        val earliest = s.earliest(now)
        val page = page(filter, window, call.limit, now = now)
        return result.put("items", JSONArray(page.rows.map { it.json() })).put("package", pkg)
            .put("availableSince", localTimeString(earliest))
            .put("captureIssue", gaps)
            .put("coverage", "Locally captured notification previews only. Gaps possible. Removal does not mean read or user dismissal.")
            .apply { if (page.more) put("truncated", true) }
    }

    // Keyset pagination remains stable when another alert arrives between pages, including
    // MessagingStyle rows with the same timestamp. SQLite returns at most one extra row.
    @Synchronized fun page(filter: NotificationFilter, window: HistoryWindow, limit: Int,
        before: SavedAlert? = null, now: Long = System.currentTimeMillis(),
        ensureActive: () -> Unit = {}): AlertPage {
        ensureActive()
        val s = state()
        val pkg = filter.packageName
        if (!s.rules.enabled || (pkg != null && !s.rules.accepts(pkg))) return AlertPage(emptyList(), false)
        val from = maxOf(window.from, s.earliest(now))
        val until = minOf(window.until, now + 1)
        return readableDatabase.alertPage(filter, window.copy(from = from, until = until), limit,
            before, s.rules.filterSensitive, ensureActive)
    }

    // Include packages without launcher icons and uninstalled apps.
    @Synchronized fun sources(now: Long = System.currentTimeMillis()): List<String> {
        val s = state()
        if (!s.rules.enabled) return emptyList()
        val from = s.earliest(now)
        return readableDatabase.rawQuery("SELECT DISTINCT app FROM entries WHERE ts>=? AND ts<=?",
            arrayOf(from.toString(), now.toString())).use { c ->
            buildList {
                while (c.moveToNext()) {
                    val pkg = c.getString(0)
                    if (s.rules.accepts(pkg)) add(pkg)
                }
            }
        }
    }

    companion object {
        private const val WORK = "notification-history-expiry"
        private var instance: NotificationHistory? = null
        @Synchronized fun get(context: Context) = instance ?: NotificationHistory(context.applicationContext)
            .also { instance = it }
    }
}

class HistoryExpiry(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        NotificationHistory.get(applicationContext).expire()
        return Result.success()
    }
}
