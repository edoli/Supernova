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
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit

// Retain the worker IDs of old one-shot tasks. Import each as its own conversation,
// preserving pending requests. onCreate runs inside SQLiteOpenHelper's transaction.
private class ChatDatabase(app: Context) :
    SQLiteOpenHelper(app, BuildConfig.CHAT_STORAGE_PREFIX + "conversations.db", null, 1) {
    val threads = ChatThreads(File(app.noBackupFilesDir, BuildConfig.CHAT_STORAGE_PREFIX + "codex-conversations"))
    private val legacy = app.getSharedPreferences(BuildConfig.CHAT_STORAGE_PREFIX + "tasks", Context.MODE_PRIVATE)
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
        val heads = db.rawQuery("""
            SELECT chat, id FROM turns WHERE rowid IN (SELECT MAX(rowid) FROM turns GROUP BY chat)
        """.trimIndent(), null).use { cursor ->
            buildMap { while (cursor.moveToNext()) put(cursor.getString(0), cursor.getString(1)) }
        }
        threads.prune(heads)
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
    private val chats get() = synchronized(lock) { database ?: ChatDatabase(app).also { database = it } }
    private val db get() = synchronized(lock) { chats.writableDatabase }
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

    private fun latest(chat: String) = db.rawQuery(
        "SELECT id FROM turns WHERE chat=? ORDER BY rowid DESC LIMIT 1", arrayOf(chat)
    ).use { if (it.moveToFirst()) it.getString(0) else null }

    fun beginThread(chat: String, session: String, lastId: String?) = synchronized(lock) {
        chats.threads.begin(chat, session, lastId, latest(chat))?.apply {
            // A scheduled result may have completed after newer chat messages.
            // Only consume the exact rows observed here when this turn commits.
            pending = rows("""
                SELECT body FROM turns WHERE chat=? AND state='done' AND instr(body,?)>0
                ORDER BY rowid DESC LIMIT 12
            """.trimIndent(), chat, "\"codexPending\":\"$session\"")
                .filter { it.optString("codexPending") == session }.asReversed().map(Turn::from)
        }
    }

    fun abandon(thread: ChatThread) = synchronized(lock) { chats.threads.abandon(thread) }
    fun forgetThreads(session: String) = synchronized(lock) { chats.threads.logout(session) }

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

    private fun add(chat: String, id: String, request: JSONObject, time: Long, result: JSONObject?,
                    thread: ChatThread? = null) = synchronized(lock) {
        val state = if (result == null) "queued" else "done"
        val row = JSONObject().put("id", id).put("request", request).put("created", System.currentTimeMillis())
            .put("time", time).put("state", state).put("result", result)
        val store = db
        val parent = latest(chat)
        if (thread?.externalAnswer == true) row.put("codexPending", thread.session)
        var evicted: String? = null
        store.transaction {
            store.insertOrThrow("turns", null, values(chat, row))
            if (thread?.updated == true) for (included in thread.pending) {
                val prior = get(included.id) ?: continue
                if (prior.optString("codexPending") != thread.session) continue
                prior.remove("codexPending")
                store.update("turns", values(chat, prior), "chat=? AND id=?", arrayOf(chat, included.id))
            }
            if (store.compileStatement("SELECT COUNT(DISTINCT chat) FROM turns").use { it.simpleQueryForLong() } > 20) {
                val oldest = store.rawQuery("""
                    SELECT chat FROM turns WHERE chat<>? GROUP BY chat
                    HAVING SUM(state IN ('queued','running'))=0 ORDER BY MAX(rowid) LIMIT 1
                """.trimIndent(), arrayOf(chat)).use { check(it.moveToFirst()) { "Queue full" }; it.getString(0) }
                store.delete("turns", "chat=?", arrayOf(oldest))
                evicted = oldest
            }
        }
        evicted?.let { chats.threads.delete(it) }
        if (result == null) chats.threads.queued(chat, request.optString("session"), parent, id)
        else chats.threads.saved(chat, parent, id, thread)
        revision.value++
    }

    fun completed(chat: String, request: JSONObject, response: JSONObject, thread: ChatThread? = null) {
        add(chat, UUID.randomUUID().toString(), request, System.currentTimeMillis(), response, thread)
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
        if (state == "done") task.getJSONObject("request").optString("session")
            .takeIf { it.startsWith("codex:") }?.let { task.put("codexPending", it) }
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
        chats.threads.delete(chat)
        revision.value++
        ids.forEach { work.cancelWorkById(UUID.fromString(it)) }
    }

    private companion object {
        val lock = Any()
        var database: ChatDatabase? = null
        val revision = MutableStateFlow(0L)
    }
}
