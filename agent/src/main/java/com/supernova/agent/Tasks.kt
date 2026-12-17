package com.supernova.agent

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import androidx.core.content.edit
import androidx.core.database.sqlite.transaction
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.TimeUnit

// Retain the worker IDs of old one-shot tasks. Import each as its own conversation,
// preserving pending requests. onCreate runs inside SQLiteOpenHelper's transaction.
private class ChatDatabase(app: Context) : SQLiteOpenHelper(app, "conversations.db", null, 1) {
    private val legacy = app.getSharedPreferences("tasks", Context.MODE_PRIVATE)
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE turns (id TEXT PRIMARY KEY, chat TEXT NOT NULL, state TEXT NOT NULL, body TEXT NOT NULL)")
        db.execSQL("CREATE INDEX by_chat ON turns(chat)")
        legacy.all.values.mapNotNull {
            runCatching { JSONObject(it as String) }.getOrNull()
        }.sortedBy { it.optLong("created") }.forEach { row ->
            db.insertOrThrow("turns", null, values(row.getString("id"), row))
        }
    }

    override fun onOpen(db: SQLiteDatabase) {
        if (legacy.all.isNotEmpty()) legacy.edit { clear() }
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = error("Unknown chat version")
}

private fun values(chat: String, row: JSONObject) = ContentValues().apply {
    put("id", row.getString("id"))
    put("chat", chat)
    put("state", row.getString("state"))
    put("body", row.toString())
}

// All reads and writes run off the UI thread. Keep 20 conversations, never evict queued work.
internal class Tasks(context: Context) {
    private val app = context.applicationContext
    private val db get() = synchronized(lock) {
        (database ?: ChatDatabase(app).also { database = it }).writableDatabase
    }
    private val work get() = WorkManager.getInstance(app)
    val changes get() = revision

    private fun rows(sql: String, vararg args: String) = db.rawQuery(sql, args).use { cursor ->
        buildList { while (cursor.moveToNext()) add(JSONObject(cursor.getString(0))) }
    }

    fun get(id: String) = rows("SELECT body FROM turns WHERE id=?", id).firstOrNull()
    fun pending() = rows("SELECT body FROM turns WHERE state IN ('running','queued')")
    fun messages(chat: String, count: Int): List<Turn> = rows(
        "SELECT body FROM turns WHERE chat=? ORDER BY rowid DESC LIMIT ?", chat, count.toString()
    ).asReversed().map(Turn::from)

    fun conversations(): List<ChatSummary> = db.rawQuery("""
        SELECT c.chat, first.body, last.body FROM
          (SELECT chat, MIN(rowid) start, MAX(rowid) end FROM turns GROUP BY chat) c
          JOIN turns first ON first.rowid=c.start JOIN turns last ON last.rowid=c.end
          ORDER BY c.end DESC
    """.trimIndent(), null).use { cursor ->
        buildList {
            while (cursor.moveToNext()) {
                val first = JSONObject(cursor.getString(1))
                val last = JSONObject(cursor.getString(2))
                val title = first.optJSONObject("result")?.optString("title")
                    ?.takeUnless { it.isBlank() || it == "Supernova" }
                    ?: first.getJSONObject("request").getString("prompt")
                val snippet = last.optJSONObject("result")?.optString("answer")?.takeIf { it.isNotBlank() }
                    ?: TaskPrompt.restore(last.getJSONObject("request"))
                add(ChatSummary(cursor.getString(0), title.take(160).summaryText(),
                    snippet.take(180).summaryText(), last.getLong("created")))
            }
        }
    }

    private fun String.summaryText() = replace("**", "").replace('`', ' ').replace('\n', ' ').trim()

    private fun add(chat: String, id: String, request: JSONObject, time: Long, result: JSONObject?) = synchronized(lock) {
        val state = if (result == null) "queued" else "done"
        val row = JSONObject().put("id", id).put("request", request).put("created", System.currentTimeMillis())
            .put("time", time).put("state", state).put("result", result)
        val store = db
        store.transaction {
            store.insertOrThrow("turns", null, values(chat, row))
            if (store.compileStatement("SELECT COUNT(DISTINCT chat) FROM turns").use { it.simpleQueryForLong() } > 20) {
                val oldest = store.rawQuery("""
                    SELECT chat FROM turns WHERE chat<>? GROUP BY chat
                    HAVING SUM(state IN ('queued','running'))=0 ORDER BY MAX(rowid) LIMIT 1
                """.trimIndent(), arrayOf(chat)).use { check(it.moveToFirst()) { "Queue full" }; it.getString(0) }
                store.delete("turns", "chat=?", arrayOf(oldest))
            }
        }
        revision.value++
    }

    fun completed(chat: String, request: JSONObject, response: JSONObject) {
        add(chat, UUID.randomUUID().toString(), request, System.currentTimeMillis(), response)
    }

    fun submit(chat: String, request: JSONObject, time: Long) {
        val job = OneTimeWorkRequestBuilder<TaskWorker>()
            .setInitialDelay(maxOf(0L, time - System.currentTimeMillis()), TimeUnit.MILLISECONDS).build()
        add(chat, job.id.toString(), request, time, null)
        work.enqueue(job)
    }

    fun transition(id: String, state: String, result: JSONObject? = null): Boolean = synchronized(lock) {
        val task = get(id) ?: return false
        if (task.getString("state") !in setOf("queued", "running")) return false
        task.put("state", state)
        if (state != "running") task.getJSONObject("request").remove("previous")
        if (result != null) task.put("result", result)
        val data = ContentValues().apply { put("state", state); put("body", task.toString()) }
        val changed = db.update("turns", data, "id=?", arrayOf(id)) == 1
        if (changed) revision.value++
        changed
    }

    fun cancel(id: String) {
        if (transition(id, "cancelled")) work.cancelWorkById(UUID.fromString(id))
    }

    fun delete(chat: String?) = synchronized(lock) {
        val where = if (chat == null) "" else " AND chat=?"
        val ids = db.rawQuery("SELECT id FROM turns WHERE state IN ('queued','running')$where",
            chat?.let { arrayOf(it) }).use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
        }
        db.delete("turns", if (chat == null) null else "chat=?", chat?.let { arrayOf(it) })
        revision.value++
        ids.forEach { work.cancelWorkById(UUID.fromString(it)) }
    }

    private companion object {
        val lock = Any()
        var database: ChatDatabase? = null
        val revision = MutableStateFlow(0L)
    }
}
