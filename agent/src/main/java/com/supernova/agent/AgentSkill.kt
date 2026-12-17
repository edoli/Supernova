package com.supernova.agent

import android.content.Context
import androidx.core.content.edit
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream

/** Portable, text-only subset of SKILL.md. A skill cannot supply paths, scripts, config or grants. */
internal data class AgentSkill(val name: String, val description: String, val body: String) {
    init {
        require(name.length in 1..64 && slug.matches(name) && name.any(Char::isLetter))
        require(description.isNotBlank() && description.length <= 300 && description.none { it.isISOControl() })
        require(body.isNotBlank() && body.length <= 12000 && body.none { it.isISOControl() && it !in "\n\r\t" })
    }

    fun markdown() = "---\nname: $name\ndescription: " + JSONObject.quote(description) + "\n---\n\n" + body + "\n"

    fun stage(home: File): File {
        val directory = File(home, "skills/$name")
        check(directory.mkdirs())
        return File(directory, "SKILL.md").also { it.writeText(markdown()) }
    }

    fun summary() = JSONObject().put("name", name).put("description", description)

    companion object {
        private val slug = Regex("[a-z0-9]+(?:-[a-z0-9]+)*")
        const val MAX_BYTES = 64 * 1024

        fun available(name: String) = SCREEN_AUTOMATION_ENABLED || name != "app-automation"

        fun read(input: InputStream): AgentSkill {
            val buffer = ByteArray(MAX_BYTES + 1)
            var used = 0
            while (used < buffer.size) {
                val n = input.read(buffer, used, buffer.size - used)
                if (n < 0) break
                used += n
            }
            require(used <= MAX_BYTES)
            return parse(buffer.decodeToString(0, used, throwOnInvalidSequence = true))
        }

        fun parse(markdown: String): AgentSkill {
            val lines = markdown.removePrefix("\uFEFF").lines()
            require(lines.first() == "---")
            val end = (1 until lines.size).firstOrNull { lines[it] == "---" } ?: error("Missing header")
            val fields = mutableMapOf<String, String>()
            var i = 1
            while (i < end) {
                val line = lines[i++]
                if (line.isBlank() || line.startsWith('#')) continue
                val key = line.substringBefore(':').trim()
                require(key in setOf("name", "description") && key !in fields && ':' in line)
                val raw = line.substringAfter(':').trim()
                fields[key] = when {
                    raw in listOf(">", ">-", "|", "|-") -> buildList {
                        while (i < end && (lines[i].isBlank() || lines[i].startsWith(" "))) add(lines[i++].trim())
                    }.joinToString(" ").trim()
                    raw.startsWith('"') -> JSONArray("[$raw]").also { require(it.length() == 1) }.getString(0)
                    raw.startsWith('\'') && raw.endsWith('\'') -> raw.removeSurrounding("'").replace("''", "'")
                    else -> raw
                }
            }
            return AgentSkill(fields.getValue("name"), fields.getValue("description"),
                lines.drop(end + 1).joinToString("\n").trim())
        }
    }
}

internal data class SkillEntry(val skill: AgentSkill, val enabled: Boolean, val builtin: Boolean, val edited: Boolean)

internal class SkillStore(context: Context) {
    private val prefs = context.getSharedPreferences("agent-skills", Context.MODE_PRIVATE)
    private val assets = context.assets

    fun list(): List<SkillEntry> {
        val all = prefs.all
        val defaults = assets.list("skills").orEmpty().filter(AgentSkill::available).associateWith { name ->
            assets.open("skills/$name/SKILL.md").use(AgentSkill::read).also { require(it.name == name) }
        }
        val custom = all.keys.filter { it.startsWith("doc.") }.map { it.removePrefix("doc.") }.sorted()
        return (custom + defaults.keys).distinct().mapNotNull { name ->
            // Preserve disabled built-ins and their user edits without offering them as custom skills.
            if (!AgentSkill.available(name)) return@mapNotNull null
            val edit = (all["doc.$name"] as? String)?.let { runCatching { AgentSkill.parse(it) }.getOrNull() }
            val spec = edit ?: defaults[name] ?: return@mapNotNull null
            SkillEntry(spec, all["off.$name"] != true, name in defaults, edit != null)
        }
    }

    fun save(skill: AgentSkill, replace: Boolean) {
        require(AgentSkill.available(skill.name))
        val items = list()
        require(items.any { it.skill.name == skill.name } == replace)
        require(replace || items.size < MAX_COUNT)
        prefs.edit { putString("doc." + skill.name, skill.markdown()) }
    }

    fun enable(name: String, enabled: Boolean) {
        prefs.edit { putBoolean("off.$name", !enabled) }
    }

    fun remove(entry: SkillEntry) {
        prefs.edit {
            remove("doc." + entry.skill.name)
            if (!entry.builtin) remove("off." + entry.skill.name)
        }
    }

    companion object { const val MAX_COUNT = 32 }
}

/** Snapshot at review. Only the initial user goal can choose a workflow, never a tool observation. */
internal data class SkillChoice(val candidates: List<AgentSkill> = emptyList(), val pinned: AgentSkill? = null) {
    companion object {
        fun mention(goal: String) = Regex("""^\s*\$([a-z0-9]+(?:-[a-z0-9]+)*)(?=\s|$)""")
            .find(goal)?.groupValues?.get(1)?.takeIf { name -> name.any(Char::isLetter) }
    }
}

internal class SkillSession(choice: SkillChoice) {
    private val candidates = choice.candidates.filter { AgentSkill.available(it.name) }
    var selected = choice.pinned
        private set
    private var first = true

    init {
        if (choice.pinned != null && !AgentSkill.available(choice.pinned.name)) throw ToolStopped(R.string.skill_missing)
    }

    suspend fun plan(prompt: JSONObject, activated: (AgentSkill) -> Unit,
        send: suspend (JSONObject, Boolean) -> JSONObject): JSONObject {
        val offer = first && selected == null && candidates.isNotEmpty()
        first = false
        if (!offer) return send(prompt, false)
        val input = JSONObject(prompt.toString()).put("availableSkills", JSONArray(candidates.map { it.summary() }))
        val response = send(input, true)
        val action = response.getJSONObject("action")
        if (action.getString("kind") != "use_skill") return response
        val skill = candidates.singleOrNull { it.name == action.getString("item") }
            ?: throw ToolStopped(R.string.skill_missing)
        selected = skill
        activated(skill)
        return send(prompt, false)
    }
}
