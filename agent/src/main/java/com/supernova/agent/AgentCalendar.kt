package com.supernova.agent

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.Instances
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** Provider IDs and account identifiers never enter the model context. Handles expire with the chat task. */
internal class AgentCalendar(context: Context) {
    private val db = context.contentResolver
    private val zone = ZoneId.systemDefault()
    data class Book(val id: Long, val name: String, val writable: Boolean)
    data class Event(val id: Long, val book: Long, val title: String, val start: Long, val end: Long, val repeating: Boolean)
    private val books = mutableMapOf<String, Book>()
    private val events = mutableMapOf<String, Event>()

    fun calendars(): List<Book> {
        val projection = arrayOf(Calendars._ID, Calendars.CALENDAR_DISPLAY_NAME, Calendars.CALENDAR_ACCESS_LEVEL)
        val found = mutableListOf<Book>()
        checkNotNull(db.query(Calendars.CONTENT_URI, projection, "${Calendars.VISIBLE}=1", null, null)).use {
            while (it.moveToNext()) {
                found += Book(it.getLong(0), it.getString(1).orEmpty(), it.getInt(2) >= Calendars.CAL_ACCESS_CONTRIBUTOR)
            }
        }
        return found
    }

    private fun bookHandle(book: Book) = books.entries.find { it.value == book }?.key
        ?: "C${books.size + 1}".also { books[it] = book }

    fun list(): JSONObject {
        val items = JSONArray()
        calendars().forEach {
            items.put(JSONObject().put("calendar", bookHandle(it)).put("name", it.name).put("writable", it.writable))
        }
        return JSONObject().put("items", items)
    }

    private fun format(ms: Long) = Instant.ofEpochMilli(ms).atZone(zone).toLocalDateTime().toString()

    fun search(call: ToolCall): JSONObject {
        val from = if (call.from.isBlank()) LocalDate.now(zone).atStartOfDay(zone).toInstant().toEpochMilli()
            else call.from.localMillis()
        val until = if (call.until.isBlank()) Instant.ofEpochMilli(from).atZone(zone).plusDays(1).toInstant().toEpochMilli()
            else call.until.localMillis()
        require(until > from && until - from <= 366L * 86400000)
        val projection = arrayOf(Instances.EVENT_ID, Instances.CALENDAR_ID, Instances.TITLE, Instances.BEGIN,
            Instances.END, Instances.RRULE, Instances.RDATE, Instances.ALL_DAY, Instances.ORIGINAL_ID)
        val items = JSONArray()
        val visible = calendars().associateBy { it.id }
        checkNotNull(Instances.query(db, projection, from, until)).use { cursor ->
            while (cursor.moveToNext() && items.length() < call.limit) {
                val book = visible[cursor.getLong(1)] ?: continue
                val title = cursor.getString(2).orEmpty()
                if (!title.contains(call.query, true)) continue
                val event = Event(cursor.getLong(0), book.id, title, cursor.getLong(3), cursor.getLong(4),
                    !cursor.isNull(5) || !cursor.isNull(6) || !cursor.isNull(8))
                val allDay = cursor.getInt(7) != 0
                val data = JSONObject().put("title", title.take(250)).put("calendar", bookHandle(book))
                    .put("allDay", allDay).put("recurring", event.repeating)
                for ((key, ms) in listOf("from" to event.start, "until" to event.end)) {
                    data.put(key, if (allDay) Instant.ofEpochMilli(ms).atZone(ZoneId.of("UTC")).toLocalDate().toString()
                        else format(ms))
                }
                if (book.writable && !event.repeating && !allDay) {
                    val handle = "E${events.size + 1}"
                    events[handle] = event
                    data.put("event", handle)
                }
                items.put(data)
            }
        }
        return JSONObject().put("items", items).put("from", format(from)).put("until", format(until))
    }

    fun choices(call: ToolCall): List<Book> {
        val available = calendars().filter { it.writable }
        if (call.item.isBlank()) return available
        val saved = books[call.item] ?: throw ToolStopped(R.string.tool_stale)
        return available.filter { it == saved }
    }

    data class Mutation(val summary: String, val execute: () -> JSONObject)

    fun plan(call: ToolCall, selected: Book?): Mutation {
        val creating = call.tool == DeviceTool.EVENT_ADD
        val deleting = call.tool == DeviceTool.EVENT_DELETE
        val existing = if (creating) null else events[call.item] ?: throw ToolStopped(R.string.tool_stale)
        val book = selected ?: calendars().firstOrNull { it.id == existing?.book && it.writable }
            ?: throw ToolStopped(R.string.tool_no_calendar)
        val title = call.query.ifBlank { existing?.title.orEmpty() }
        val start = if (call.from.isNotBlank()) call.from.localMillis() else existing?.start
        val end = if (call.until.isNotBlank()) call.until.localMillis() else existing?.end
        require(deleting || (title.isNotBlank() && start != null && end != null && end > start))
        val summary = buildString {
            appendLine(book.name)
            if (existing != null) appendLine("${existing.title} · ${format(existing.start)} – ${format(existing.end)}")
            if (!deleting) append("$title · ${format(checkNotNull(start))} – ${format(checkNotNull(end))}")
        }
        return Mutation(summary) {
            if (book !in calendars()) throw ToolStopped(R.string.tool_stale)
            val values = ContentValues().apply {
                put(Events.TITLE, title)
                put(Events.DTSTART, start)
                put(Events.DTEND, end)
                put(Events.EVENT_TIMEZONE, zone.id)
            }
            if (existing == null) {
                values.put(Events.CALENDAR_ID, book.id)
                checkNotNull(db.insert(Events.CONTENT_URI, values))
            } else {
                val uri = ContentUris.withAppendedId(Events.CONTENT_URI, existing.id)
                val projection = arrayOf(Events.CALENDAR_ID, Events.TITLE, Events.DTSTART, Events.DTEND,
                    Events.RRULE, Events.RDATE, Events.ALL_DAY, Events.ORIGINAL_ID, Events.DELETED)
                val matches = db.query(uri, projection, null, null, null)?.use { row ->
                    row.moveToFirst() && row.getLong(0) == existing.book && row.getString(1) == existing.title &&
                        row.getLong(2) == existing.start && row.getLong(3) == existing.end && row.isNull(4) &&
                        row.isNull(5) && row.getInt(6) == 0 && row.isNull(7) && row.getInt(8) == 0
                } == true
                if (!matches) throw ToolStopped(R.string.tool_stale)
                if (deleting) check(db.delete(uri, null, null) == 1)
                else check(db.update(uri, values, null, null) == 1)
                events.remove(call.item)
            }
            JSONObject().put("success", true)
        }
    }
}
