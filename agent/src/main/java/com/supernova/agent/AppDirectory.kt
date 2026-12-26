package com.supernova.agent

import com.supernova.shared.KoreanAppNames
import org.json.JSONArray
import org.json.JSONObject

private fun String.appKey() = filterNot(Char::isWhitespace).lowercase()

internal data class Launchable(val name: String, val packageName: String, val activity: String) {
    val names = buildSet {
        add(name.appKey())
        KoreanAppNames[packageName]?.let { entry ->
            add(entry.english.appKey())
            entry.korean.forEach { add(it.appKey()) }
        }
        remove("")
    }
}

/** Only installed launcher entries from this request can be selected. No model-provided intents. */
internal class AppDirectory(private val apps: List<Launchable>, goal: String) {
    private var pickedApp: Launchable? = null
    private val results = mutableMapOf<String, Launchable>()
    private val entriesPerPackage = apps.groupingBy { it.packageName }.eachCount()
    private val mentioned = buildSet {
        val text = goal.lowercase()
        val compact = text.appKey()
        // Only unambiguous names count. A partial search hit or another app with the same
        // label cannot silently acquire the right to open a screen.
        val owners = mutableMapOf<String, MutableSet<String>>()
        for (app in apps) {
            val pkg = app.packageName.lowercase()
            if (pkg in text && Regex("(?<![a-z0-9_.])${Regex.escape(pkg)}(?![a-z0-9_.])").containsMatchIn(text)) {
                add(app.packageName)
            }
            for (key in app.names) {
                if (!compact.contains(key)) continue
                // "online" is not a request for LINE. Allow spaces and Korean particles after a brand.
                if (key.first() in 'a'..'z' || key.length == 1) {
                    val pattern = key.toList().joinToString("\\s*") { Regex.escape(it.toString()) }
                    if (!Regex("(?<![a-z0-9])$pattern(?![a-z0-9])").containsMatchIn(text)) continue
                }
                owners.getOrPut(key) { mutableSetOf() }.add(app.packageName)
            }
        }
        // A longer brand can contain another installed app's entire name (e.g. 네이버 지도).
        for ((key, packages) in owners) {
            if (owners.keys.any { it != key && key in it }) continue
            packages.singleOrNull()?.let(::add)
        }
    }

    fun named(app: Launchable) = app.packageName in mentioned

    // A force-stop must use an entry actually offered by app_search during this request.
    fun searchResult(item: String): Launchable? = results[item]

    private fun exact(key: String): List<Launchable> {
        if (key.isEmpty()) return emptyList()
        return apps.filter { it.packageName.equals(key, true) }.ifEmpty { apps.filter { key in it.names } }
    }

    suspend fun resolve(item: String, gate: Gate, packageOnly: Boolean = false,
        pick: suspend (List<Launchable>) -> Launchable): Launchable? {
        if (gate == Gate.STOP) return null
        results[item.trim()]?.let { return it }
        val key = item.appKey()
        if (key.isEmpty()) return null
        val exact = exact(key)
        val candidates = exact.ifEmpty { search(key) }
        if (candidates.isEmpty()) return null
        pickedApp?.takeIf { it in candidates }?.let { return it }
        val choices = if (packageOnly) candidates.distinctBy { it.packageName } else candidates
        val single = choices.singleOrNull()
        if (gate == Gate.RUN) {
            // Never launch the first fuzzy hit or interrupt AUTO with a picker. The planner
            // can search and select a concrete result even when the goal omits the app name.
            return single?.takeIf { named(it) || (exact.isNotEmpty() && it in results.values) }
        }
        if (single != null) return single
        val picked = pick(choices)
        require(picked in choices)
        if (!packageOnly || candidates.count { it.packageName == picked.packageName } == 1) pickedApp = picked
        return picked
    }

    private fun search(key: String) = apps.filter { app ->
        app.packageName.contains(key, true) || app.names.any { it.contains(key) }
    }.sortedBy { app -> when {
        app.packageName.equals(key, true) || key in app.names -> 0
        named(app) -> 1
        else -> 2
    } }

    fun lookup(call: ToolCall): JSONObject {
        val matches = search(call.query.appKey())
        val items = JSONArray()
        for (app in matches.take(call.limit)) {
            // A package can expose several launchers. Only accept a specific entry we actually returned.
            val item = if (entriesPerPackage[app.packageName] == 1) app.packageName
                else "${app.packageName}/${app.activity}"
            results[item] = app
            items.put(JSONObject().put("name", app.name).put("package", app.packageName)
                .put("item", item).put("namedInGoal", named(app)))
        }
        return JSONObject().put("count", matches.size).put("items", items)
    }

    fun unresolved(key: String, gate: Gate): JSONObject {
        val searchNeeded = gate == Gate.RUN && (key.isBlank() || search(key.appKey()).isNotEmpty())
        return JSONObject().put("error", if (searchNeeded) "app_search_required" else "app_not_found")
    }

    // Older prompts use query for both an app and free text. Resolve an exact app first.
    suspend fun notifications(call: ToolCall, gate: Gate,
        pick: suspend (List<Launchable>) -> Launchable): NotificationFilter? {
        val key = call.item.takeIf { it.isNotBlank() }
            ?: call.query.takeIf { exact(it.appKey()).isNotEmpty() }
            ?: mentioned.singleOrNull()
            ?: return NotificationFilter(null, call.query)
        val target = resolve(key, gate, packageOnly = true, pick = pick) ?: return null
        val query = call.query.takeUnless { it.appKey() in target.names || it.equals(target.packageName, true) }
        return NotificationFilter(target.packageName, query.orEmpty())
    }
}

internal data class NotificationFilter(val packageName: String?, val query: String) {
    fun accepts(source: String) = packageName == null || source == packageName
    fun matches(source: String, title: String, body: String) = query.isBlank() ||
        (packageName == null && source.contains(query, true)) ||
        title.contains(query, true) || body.contains(query, true)
}
