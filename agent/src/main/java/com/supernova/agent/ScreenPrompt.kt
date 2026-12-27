package com.supernova.agent

import org.json.JSONObject

/**
 * Bound the serialized observation, including JSON escaping and UTF-8. Only screen
 * rows may be omitted. Never truncate the goal, capabilities or prior actions.
 */
internal fun boundedObservation(data: JSONObject, budget: Int): String {
    val original = data.toString()
    if (original.toByteArray().size <= budget) return original
    val lines = data.getString("untrustedScreen").lines().filter { it.isNotBlank() }
    val goal = data.getString("userGoal").lowercase()
    val words = Regex("""[\p{L}\p{N}]{2,}""")
    val terms = words.findAll(goal).map { it.value }.toList()
    data.put("untrustedScreen", "").put("screenExcerpt", true)
    val overhead = data.toString().toByteArray().size
    var remaining = budget - overhead
    if (remaining < 0) throw PlanFailure("skydive_size")
    fun priority(i: Int): Int {
        val line = lines[i]
        val label = line.substringAfter('"', "").substringBeforeLast('"').trim().lowercase()
        return when {
            label.length >= 2 && label in goal -> 0
            " input focused" in line || "검색" in label || "search" in label -> 1
            label.isNotBlank() && words.findAll(label).any { word ->
                terms.any { it.startsWith(word.value) }
            } -> 2
            i < 3 || i >= lines.size - 3 -> 3
            label.isNotEmpty() -> 4
            else -> 5
        }
    }
    // Prefer named items and the newest visible content. Preserve screen order and
    // the original control numbers so references still point at the same locations.
    val keep = BooleanArray(lines.size)
    for (i in lines.indices.reversed().sortedBy(::priority)) {
        val cost = JSONObject.quote(lines[i] + "\n").toByteArray().size - 2
        if (cost <= remaining) {
            remaining -= cost
            keep[i] = true
        }
    }
    val excerpt = buildString { for (i in lines.indices) if (keep[i]) appendLine(lines[i]) }
    if (excerpt.isEmpty() && data.optBoolean("numberedControls")) throw PlanFailure("skydive_size")
    return data.put("untrustedScreen", excerpt).toString()
}
