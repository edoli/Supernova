package com.supernova.agent

import android.Manifest
import android.content.Context
import android.provider.Telephony.Sms
import androidx.core.content.PermissionChecker
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject

internal data class SmsRow(val time: Long, val type: Int, val read: Boolean, val address: String, val body: String)

// Only inbox and successfully sent SMS. No drafts, queued messages or writes to the provider.
internal class SmsQuery private constructor(
    private val call: ToolCall,
    private val from: Long,
    private val until: Long,
    private val address: String
) {
    private val countOnly = call.tool == DeviceTool.SMS_COUNT
    private val unread = call.destination == "unread"
    private val types = when (call.destination) {
        "both" -> listOf(Sms.MESSAGE_TYPE_INBOX, Sms.MESSAGE_TYPE_SENT)
        "sent" -> listOf(Sms.MESSAGE_TYPE_SENT)
        else -> listOf(Sms.MESSAGE_TYPE_INBOX)
    }

    // Bind time and mailbox arguments. Exact number normalization and literal Unicode
    // text matching happen locally, independent of the provider's SQL dialect.
    internal val selection = buildList {
        add(types.joinToString(" OR ", "(", ")") { Sms.TYPE + "=?" })
        if (unread) add(Sms.READ + "=0")
        if (from > 0L) add(Sms.DATE + ">=?")
        if (until < Long.MAX_VALUE) add(Sms.DATE + "<?")
    }.joinToString(" AND ")

    internal val arguments = buildList {
        types.forEach { add(it.toString()) }
        if (from > 0L) add(from.toString())
        if (until < Long.MAX_VALUE) add(until.toString())
    }

    suspend fun read(context: Context): JSONObject {
        if (PermissionChecker.checkSelfPermission(context, Manifest.permission.READ_SMS) !=
            PermissionChecker.PERMISSION_GRANTED) throw ToolStopped(R.string.sms_access_denied)
        val job = currentCoroutineContext()
        val projection = arrayOf(Sms.DATE, Sms.TYPE, Sms.READ, Sms.ADDRESS, Sms.BODY)
        try {
            val cursor = context.contentResolver.query(Sms.CONTENT_URI, projection, selection,
                arguments.toTypedArray(), Sms.DATE + " DESC, " + Sms._ID + " DESC")
                ?: throw ToolStopped(R.string.tool_unavailable)
            return cursor.use {
                val rows = sequence {
                    while (cursor.moveToNext()) {
                        job.ensureActive()
                        yield(SmsRow(cursor.getLong(0), cursor.getInt(1), cursor.getInt(2) != 0,
                            cursor.getString(3).orEmpty(), cursor.getString(4).orEmpty()))
                    }
                }
                results(rows)
            }
        } catch (_: SecurityException) {
            throw ToolStopped(R.string.sms_access_denied)
        }
    }

    // Stream in date order, keeping just the requested previews. Count-only reads
    // never materialize a result containing a message or address.
    internal fun results(rows: Sequence<SmsRow>): JSONObject {
        val items = JSONArray()
        var count = 0
        var remaining = RESULT_BUDGET
        var truncated = false
        for (row in rows) {
            if (row.type !in types || (unread && row.read) || row.time < from || row.time >= until) continue
            if (address.isNotEmpty() && address != normalize(row.address)) continue
            if (row.body.isBlank()) continue
            val hit = row.body.indexOf(call.query, ignoreCase = true)
            if (hit < 0 || protectedText.containsMatchIn(row.body)) continue
            if (!countOnly) {
                if (count >= call.limit) {
                    truncated = true
                    break
                }
                val entry = preview(row, hit)
                remaining -= entry.toString().length + 1
                if (remaining < 0) {
                    truncated = true
                    break
                }
                items.put(entry)
            }
            count++
        }
        return JSONObject().put("count", count).put("truncated", truncated)
            .put("scope", "Visible SMS only. Sensitive messages filtered. No MMS or RCS.")
            .apply { if (!countOnly) put("items", items) }
    }

    private fun preview(row: SmsRow, hit: Int): JSONObject {
        val body = row.body
        val room = PREVIEW_LENGTH - call.query.length
        var start = (hit - room / 2).coerceIn(0, (body.length - PREVIEW_LENGTH).coerceAtLeast(0))
        var end = (start + PREVIEW_LENGTH).coerceAtMost(body.length)
        if (start > 0 && body[start].isLowSurrogate()) start--
        if (end < body.length && body[end].isLowSurrogate()) end++
        val digits = row.address.filter(Char::isDigit)
        return JSONObject().put("localTime", localTimeString(row.time))
            .put("direction", if (row.type == Sms.MESSAGE_TYPE_SENT) "sent" else "inbox")
            .put("read", row.read).put("text", body.substring(start, end))
            .put("textTruncated", start > 0 || end < body.length)
            .apply { if (digits.length > 4) put("numberEnding", digits.takeLast(4)) }
    }

    companion object {
        private const val PREVIEW_LENGTH = 360
        private const val RESULT_BUDGET = 9000
        // Avoid treating ordinary prices, card suffixes and shipment numbers as OTPs.
        // Filter before excerpting so a code cannot be separated from its warning.
        private val protectedText = Regex(
            """인\s*증|비밀\s*번호|로그인|보안\s*(?:코드|번호|문자)|일회용|본인\s*확인|""" +
                """password|passcode|verif(?:y|ication)|authentication|sign[\s-]?in|login|security code|one[\s-]?time|(?<![a-z])OTP(?![a-z])|""" +
                """\b(?:code|PIN)\b.{0,20}\d|\d.{0,20}\b(?:code|PIN)\b|^\s*(?:\[Web발신]\s*)?\p{Nd}{4,8}\s*$""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE)
        )

        private fun normalize(raw: String): String {
            val value = raw.trim()
            val phone = value.filterNot { it in " -()." }
            if (phone.isEmpty()) return ""
            if (!phone.removePrefix("+").all(Char::isDigit)) return value.lowercase()
            return when {
                phone == "+" || phone == "+82" -> ""
                phone.startsWith("+82") -> "0" + phone.drop(3).removePrefix("0")
                else -> phone
            }
        }

        fun parse(call: ToolCall): SmsQuery? {
            if (call.tool.access != ToolAccess.SMS || call.limit !in 1..50 || call.query.length > 300 ||
                call.destination !in setOf("", "inbox", "sent", "both", "unread")) return null
            val address = normalize(call.item)
            if (call.item.isNotEmpty() && address.isEmpty()) return null
            return runCatching {
                val from = call.from.localBoundary(0)
                val until = call.until.localBoundary(Long.MAX_VALUE)
                require(from >= 0 && from < until)
                SmsQuery(call, from, until, address)
            }.getOrNull()
        }
    }
}

internal fun Context.smsReview(result: JSONObject): String = buildString {
    append(getString(R.string.sms_matches, result.getInt("count")))
    if (result.getBoolean("truncated")) append(" · ").append(getString(R.string.sms_partial))
    val items = result.optJSONArray("items") ?: return@buildString
    if (items.length() > 0) append("\n").append(getString(R.string.sms_review_warning))
    for (i in 0 until items.length()) {
        val item = items.getJSONObject(i)
        val direction = if (item.getString("direction") == "sent") R.string.sms_sent else R.string.sms_received
        val status = if (item.getBoolean("read")) R.string.sms_read else R.string.sms_unread
        append("\n\n").append(getString(direction)).append(" · ").append(getString(status))
        if (item.has("numberEnding")) append(" · •••• ").append(item.getString("numberEnding"))
        append("\n").append(item.getString("localTime"))
        if (item.getBoolean("textTruncated")) append(" · ").append(getString(R.string.sms_partial))
        append("\n").append(item.getString("text"))
    }
}
