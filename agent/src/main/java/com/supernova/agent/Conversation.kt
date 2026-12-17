package com.supernova.agent

import org.json.JSONArray
import org.json.JSONObject

internal data class ChatSummary(val id: String, val title: String, val preview: String, val time: Long)
internal data class Turn(val id: String, val question: String, val state: String, val time: Long,
    val report: Report?, val trace: String) {
    val pending get() = state == "queued" || state == "running"

    companion object {
        fun from(row: JSONObject): Turn {
            val result = row.optJSONObject("result")
            val steps = result?.optJSONArray("toolsUsed")
            return Turn(row.getString("id"), TaskPrompt.restore(row.getJSONObject("request")),
                row.getString("state"), row.getLong("time"), result?.report(),
                if (steps == null) "" else (0 until steps.length()).joinToString(" → ") { steps.getString(it) })
        }
    }
}

// Keep the current user goal separate. Only complete turns from the chosen chat are context.
// Bound the serialized text too, since quotes, control characters and URLs expand in JSON.
internal object ChatMemory {
    private const val LIMIT = 9000

    // The screen agent receives only a short reference from the history included for this turn.
    fun recentQuestions(previous: String?): List<String> {
        if (previous.isNullOrBlank()) return emptyList()
        val pairs = JSONArray(previous)
        return ((pairs.length() - 2).coerceAtLeast(0) until pairs.length()).mapNotNull { i ->
            pairs.optJSONObject(i)?.optString("user")?.takeIf { it.isNotBlank() }?.take(300)
        }
    }

    fun recent(turns: List<Turn>): String? {
        val pairs = ArrayDeque<JSONObject>()
        var remaining = LIMIT - 2
        for (turn in turns.asReversed()) {
            val report = turn.report ?: continue
            if (turn.state != "done") continue
            val pair = JSONObject().put("user", turn.question.take(3000))
                .put("assistant", report.plain().take(5600))
            if (pairs.isEmpty()) {
                while (pair.toString().length > remaining) {
                    val key = if (pair.getString("assistant").length > pair.getString("user").length) "assistant" else "user"
                    val value = pair.getString(key)
                    pair.put(key, value.take(value.length * 3 / 4))
                }
            }
            val size = pair.toString().length
            if (size > remaining) break
            pairs.addFirst(pair)
            remaining -= size + 1
            if (pairs.size == 12) break
        }
        return if (pairs.isEmpty()) null else JSONArray(pairs.toList()).toString()
    }
}
