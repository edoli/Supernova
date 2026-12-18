package com.supernova.agent

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

// The internal row id is only used as a local tie-breaker. Never send it to the model.
internal data class SavedAlert(
    val id: Long, val time: Long, val removed: Long?, val pkg: String,
    val title: String, val sender: String, val text: String
) {
    val heading get() = listOf(title, sender).filter(String::isNotBlank).distinct().joinToString(" · ")

    fun json() = JSONObject().put("package", pkg).put("title", title).put("text", text)
        .put("time", localTimeString(time)).apply {
            if (sender.isNotBlank()) put("sender", sender)
            if (removed != null) put("removedAt", localTimeString(removed))
        }

    fun date(zone: ZoneId): LocalDate = Instant.ofEpochMilli(time).atZone(zone).toLocalDate()
}

internal data class AlertPage(val rows: List<SavedAlert>, val more: Boolean)

internal fun alertWindow(day: LocalDate?, removed: Boolean, zone: ZoneId = ZoneId.systemDefault()): HistoryWindow {
    fun LocalDate.millis() = atStartOfDay(zone).toInstant().toEpochMilli()
    return HistoryWindow(day?.millis() ?: 0L, day?.plusDays(1)?.millis() ?: Long.MAX_VALUE, removed)
}

// A one-off text request. The chat stores the user's question and answer, never the raw input array.
internal fun alertRequest(question: String, selected: List<SavedAlert>): JSONObject? {
    if (selected.isEmpty() || question.isBlank()) return null
    val input = JSONObject().put("question", question)
        .put("notificationPreviews", JSONArray(selected.map { it.json() })).toString()
    if (input.length > 16000) return null
    return JSONObject().put("mode", "chat").put("prompt", input).put("notificationReview", true)
}
