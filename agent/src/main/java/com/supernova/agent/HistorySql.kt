package com.supernova.agent

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase

// Fold once at insertion. SQLite's built-in lower() alone does not cover Unicode.
// Keep title/sender and body separate so substrings cannot cross field boundaries.
internal fun String.foldForHistory(): String = buildString(length) {
    var index = 0
    while (index < this@foldForHistory.length) {
        val cp = this@foldForHistory.codePointAt(index)
        appendCodePoint(Character.toLowerCase(Character.toUpperCase(cp)))
        index += Character.charCount(cp)
    }
}

internal fun SQLiteDatabase.createAlertTables() {
    execSQL("""CREATE TABLE policy (id INTEGER PRIMARY KEY, since INTEGER, collectFrom INTEGER,
        days INTEGER, onlySelected INTEGER, packages TEXT, filterSensitive INTEGER)""")
    execSQL("""CREATE TABLE entries (
        id INTEGER PRIMARY KEY, ts INTEGER NOT NULL, app TEXT NOT NULL, source TEXT,
        message INTEGER NOT NULL, removed INTEGER, title TEXT NOT NULL, sender TEXT NOT NULL,
        body TEXT NOT NULL, sensitive INTEGER NOT NULL, searchTitle TEXT NOT NULL, searchBody TEXT)""")
    execSQL("CREATE INDEX timeline ON entries(ts)")
    execSQL("CREATE INDEX by_app ON entries(app, ts)")
    execSQL("CREATE INDEX by_removed ON entries(ts) WHERE removed IS NOT NULL")
    execSQL("CREATE INDEX by_source ON entries(source) WHERE removed IS NULL")
    execSQL("CREATE INDEX by_message ON entries(source, ts) WHERE message=1")
}

internal fun SQLiteDatabase.insertAlert(pkg: String, source: String, item: HistoryItem) {
    val heading = item.title + " " + item.sender
    insertOrThrow("entries", null, ContentValues().apply {
        put("ts", item.time)
        put("app", pkg)
        put("source", source)
        put("message", item.message)
        put("title", item.title)
        put("sender", item.sender)
        put("body", item.text)
        put("sensitive", sensitiveAlert(heading, item.text))
        put("searchTitle", heading.foldForHistory())
        // Most Hangul and numeric previews already have their searchable spelling.
        put("searchBody", item.text.foldForHistory().takeUnless { it == item.text })
    })
}

// MessagingStyle replays previous messages. Ordinary posts only deduplicate until removal.
// Use the source indexes to check a small set rather than indexing the entire text.
internal fun SQLiteDatabase.hasAlert(source: String, item: HistoryItem): Boolean {
    val args = mutableListOf(source, item.title, item.sender, item.text)
    val scope = if (item.message) {
        args.add(item.time.toString())
        "message=1 AND ts=?"
    } else "message=0 AND removed IS NULL"
    return rawQuery("SELECT 1 FROM entries WHERE source=? AND title=? AND sender=? AND body=? AND $scope LIMIT 1",
        args.toTypedArray()).use { it.moveToFirst() }
}

internal fun SQLiteDatabase.alertPage(filter: NotificationFilter, window: HistoryWindow, limit: Int,
    before: SavedAlert?, filterSensitive: Boolean, ensureActive: () -> Unit): AlertPage {
    val args = mutableListOf(window.from.toString(), window.until.toString())
    val sql = buildString {
        append("SELECT id,ts,removed,app,title,sender,body FROM entries WHERE ts>=? AND ts<?")
        if (before != null) {
            append(" AND (ts,id)<(?,?)")
            args.add(before.time.toString())
            args.add(before.id.toString())
        }
        filter.packageName?.let {
            append(" AND app=?")
            args.add(it)
        }
        if (window.removed) append(" AND removed IS NOT NULL")
        if (filterSensitive) append(" AND sensitive=0")
        if (filter.query.isNotBlank()) {
            val query = filter.query.foldForHistory()
            // instr is literal even for quotes, %, underscores and one-character Korean queries.
            append(" AND (instr(searchTitle,?) OR instr(coalesce(searchBody, body),?)")
            args.add(query)
            args.add(query)
            if (filter.packageName == null && query.all { it in 'a'..'z' || it in '0'..'9' || it == '.' || it == '_' }) {
                append(" OR instr(lower(app),?)")
                args.add(query)
            }
            append(')')
        }
        append(" ORDER BY ts DESC, id DESC LIMIT ?")
        args.add((limit + 1).toString())
    }
    val rows = mutableListOf<SavedAlert>()
    rawQuery(sql, args.toTypedArray()).use { c ->
        while (c.moveToNext()) {
            ensureActive()
            if (rows.size == limit) return AlertPage(rows, true)
            rows += SavedAlert(c.getLong(0), c.getLong(1), if (c.isNull(2)) null else c.getLong(2),
                c.getString(3), c.getString(4), c.getString(5), c.getString(6))
        }
    }
    return AlertPage(rows, false)
}
