package com.supernova.agent

import android.app.Notification
import android.service.notification.StatusBarNotification
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.TimeUnit

internal data class HistoryRules(
    val enabled: Boolean = false,
    val days: Int = 30,
    val onlySelected: Boolean = false,
    val packages: Set<String> = emptySet(),
    val filterSensitive: Boolean = true
) {
    init { require(days in periods) }

    fun accepts(pkg: String) = enabled && (pkg in packages) == onlySelected

    fun oldest(now: Long) = now - TimeUnit.DAYS.toMillis(days.toLong())

    companion object {
        val periods = listOf(1, 7, 30, 90)
    }
}

internal data class HistoryWindow(val from: Long, val until: Long, val removed: Boolean) {
    companion object {
        fun parse(call: ToolCall): HistoryWindow? {
            fun String.boundary(default: Long) = when {
                isBlank() -> default
                length == 10 -> (this + "T00:00").localMillis()
                else -> localMillis()
            }
            return runCatching {
                val from = call.from.boundary(0)
                val until = call.until.boundary(Long.MAX_VALUE)
                require(from < until && call.destination in listOf("", "removed"))
                HistoryWindow(from, until, call.destination == "removed")
            }.getOrNull()
        }
    }
}

internal fun localTimeString(time: Long): String =
    Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()).toOffsetDateTime().toString()

private val sensitive = Regex("인증|비밀번호|로그인|보안.?코드|일회용|password|verify|verification|OTP|passcode|sign.?in|login|one.time|\\b[0-9]{4,8}\\b", RegexOption.IGNORE_CASE)

internal fun sensitiveAlert(title: String, body: String) = sensitive.containsMatchIn("$title $body")

internal fun Notification.previewText(): Pair<String, String> {
    val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
    val body = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
        ?: extras.getCharSequence(Notification.EXTRA_TEXT))?.toString().orEmpty()
    return title to body
}

internal data class HistoryItem(
    val time: Long, val title: String, val text: String, val sender: String = "", val message: Boolean = false
)

// Only process the delivered post. Never enumerate active notifications or EXTRA_HISTORIC_MESSAGES.
@Suppress("DEPRECATION")
internal fun StatusBarNotification.historyItems(since: Long, filterSensitive: Boolean): List<HistoryItem> {
    val n = notification
    if (postTime < since || n.visibility == Notification.VISIBILITY_SECRET ||
        n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return emptyList()
    val (title, body) = n.previewText()
    val extras = n.extras
    val messages = extras.getParcelableArray(Notification.EXTRA_MESSAGES)
    if (!messages.isNullOrEmpty()) {
        val room = extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString().orEmpty()
        // Do not fall back to a summary if all messages were filtered or predate collection.
        return Notification.MessagingStyle.Message.getMessagesFromBundleArray(messages).mapNotNull { m ->
            val time = m.timestamp.takeIf { it in 1..postTime } ?: postTime
            val sender = m.senderPerson?.name?.toString() ?: m.sender?.toString().orEmpty()
            val text = m.text?.toString().orEmpty()
            val heading = room.ifBlank { sender.ifBlank { title } }
            if (time < since || text.isBlank() ||
                (filterSensitive && sensitiveAlert("$heading $sender", text))) return@mapNotNull null
            HistoryItem(time, heading.take(160), text.take(1000), sender.take(120), message = true)
        }
    }
    val text = body.ifBlank {
        extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.joinToString("\n").orEmpty()
    }
    if ((title.isBlank() && text.isBlank()) || (filterSensitive && sensitiveAlert(title, text))) return emptyList()
    return listOf(HistoryItem(postTime, title.take(160), text.take(1000)))
}
