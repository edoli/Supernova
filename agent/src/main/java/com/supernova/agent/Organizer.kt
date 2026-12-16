package com.supernova.agent

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal enum class Rule { MONTH, TYPE, DUPLICATES, RENAME }
internal data class Entry(val id: String, val name: String, val mime: String,
    val size: Long, val modified: Long, val movable: Boolean, val renameable: Boolean)
internal data class Change(val entry: Entry, val folder: String, val name: String, val hash: String? = null) {
    override fun toString() = entry.name + "  →  " + (if (folder.isEmpty()) "" else "$folder/") + name
}

internal object Organizer {
    fun plan(files: List<Entry>, rule: Rule, prefix: String, digest: (Entry) -> String?): List<Change> {
        val months = SimpleDateFormat("yyyy-MM", Locale.US)
        val groups = files.groupingBy { it.size }.eachCount()
        val seen = mutableSetOf<String>()
        val reserved = files.mapTo(mutableSetOf()) { it.name.lowercase() }
        var index = 0
        return files.sortedWith(compareBy({ it.modified }, { it.name }, { it.id })).mapNotNull { e ->
            val kind = e.mime.substringBefore('/')
            if (e.name.isBlank() || e.name.any { it.isISOControl() || it in "/\\" }) return@mapNotNull null
            if (!e.movable && rule != Rule.RENAME) return@mapNotNull null
            when (rule) {
                Rule.MONTH -> if (kind in setOf("image", "video") && e.modified > 0)
                    Change(e, months.format(Date(e.modified)), e.name) else null
                Rule.TYPE -> Change(e, when (kind) {
                    "image" -> "Images"
                    "video" -> "Videos"
                    "audio" -> "Audio"
                    "text" -> "Documents"
                    else -> if (e.mime == "application/pdf") "Documents" else "Other"
                }, e.name)
                Rule.DUPLICATES -> {
                    if (e.size <= 0 || groups[e.size] == 1) return@mapNotNull null
                    val hash = digest(e) ?: return@mapNotNull null
                    if (seen.add(hash)) null else Change(e, "Duplicates", e.name, hash)
                }
                Rule.RENAME -> {
                    if (!e.renameable) return@mapNotNull null
                    val stem = prefix.filter { it.isLetterOrDigit() || it in "_-" }.take(40).ifEmpty { "File" }
                    val ext = e.name.substringAfterLast('.', "").takeIf { it.length in 1..15 && it.all(Char::isLetterOrDigit) }
                    var name: String
                    do {
                        name = stem + "_" + (++index).toString().padStart(4, '0') + (ext?.let { ".$it" } ?: "")
                    } while (!reserved.add(name.lowercase()))
                    Change(e, "", name)
                }
            }
        }
    }
}
