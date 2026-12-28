package com.supernova.agent

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.UUID

/** Each AgentWork writes a private working copy. Cancellation cannot advance the saved conversation. */
internal class ChatThread(val session: String, id: String?, val directory: File) {
    var externalAnswer = false
    var pending = emptyList<Turn>()
    var updated = false
        private set
    var id: String? = id
        set(value) {
            field = value
            updated = value != null
        }

    // A fresh thread uses the recent transcript, while a resumed one only needs worker answers.
    // Consume only pairs that fit in the actual bounded prompt, including after resume fallback.
    fun context(text: String, resumed: Boolean): String {
        if (!resumed && pending.isEmpty()) return text
        val request = JSONObject(text)
        if (resumed) request.put("untrustedPriorAnswer", if (updated) null else ChatMemory.recent(pending))
        if (!updated && pending.isNotEmpty()) {
            val pairs = JSONArray(request.optString("untrustedPriorAnswer", "[]"))
            val included = MutableList(pairs.length()) { pairs.getJSONObject(it).toString() }
            pending = pending.asReversed().filter { turn ->
                val pair = ChatMemory.recent(listOf(turn)) ?: return@filter false
                included.remove(pair.removeSurrounding("[", "]"))
            }
        }
        return request.toString()
    }
}

/**
 * Called under the Tasks lock. A binding is identified by the local chat, login session and
 * exact last committed turn. The native runtime only stages its sessions/ rollout here.
 * Authentication and runtime configuration stay in the disposable engine workspace.
 */
internal class ChatThreads(private val root: File) {
    private class Owner(val chat: String, val parent: String?) {
        var revoked = false
    }
    private val active = mutableMapOf<ChatThread, Owner>()

    private fun uuid(value: String) = value.length == 36 &&
        runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false)
    private fun account(session: String) = session.removePrefix("codex:")
        .takeIf { session.startsWith("codex:") && uuid(it) }

    // Only the latest durable row can have a reusable rollout. Discard interrupted work on startup.
    fun prune(heads: Map<String, String>) {
        root.listFiles()?.forEach { chat ->
            val head = heads[chat.name]
            if (head == null || !uuid(chat.name)) chat.deleteRecursively()
            else chat.listFiles()?.filterNot { it.name.endsWith(".$head") }?.forEach { it.deleteRecursively() }
        }
    }

    fun begin(chat: String, session: String, lastId: String?, current: String?): ChatThread? {
        val user = account(session) ?: return null
        if (!uuid(chat) || current != lastId || (lastId != null && !uuid(lastId))) return null
        val scratch = File(root, ".pending-" + UUID.randomUUID())
        val id = lastId?.let {
            val saved = File(root, "$chat/$user.$it")
            val marker = File(saved, "id")
            val sessions = File(saved, "sessions")
            try {
                if (marker.length() != 36L || !sessions.isDirectory) return@let null
                val thread = marker.readText().takeIf(::uuid) ?: return@let null
                sessions.copyRecursively(File(scratch, "sessions"))
                thread
            } catch (_: IOException) {
                scratch.deleteRecursively()
                null
            }
        }
        return ChatThread(session, id, scratch).also { active[it] = Owner(chat, lastId) }
    }

    // Keep this login's thread when a scheduled job becomes the latest chat row.
    // Include the worker result only after it arrives.
    fun queued(chat: String, session: String, parent: String?, turn: String) {
        if (!uuid(chat) || parent == null || !uuid(parent) || !uuid(turn)) return
        val user = account(session)
        val base = File(root, chat)
        if (user == null || !File(base, "$user.$parent").renameTo(File(base, "$user.$turn"))) {
            base.deleteRecursively()
        }
    }

    // The SQL insert has already succeeded. A crash before rename loses only the optimization.
    fun saved(chat: String, parent: String?, turn: String, thread: ChatThread?) {
        if (!uuid(chat)) return
        val base = File(root, chat)
        base.deleteRecursively()
        if (thread == null) return
        val owner = active.remove(thread) ?: return
        try {
            if (owner.revoked || owner.chat != chat || owner.parent != parent || !thread.updated || !uuid(turn)) return
            val user = account(thread.session) ?: return
            val id = thread.id?.takeIf(::uuid) ?: return
            if (!File(thread.directory, "sessions").isDirectory) return
            File(thread.directory, "id").writeText(id)
            if (base.mkdirs() || base.isDirectory) thread.directory.renameTo(File(base, "$user.$turn"))
        } catch (_: IOException) {
            // The next turn can still use the saved chat transcript.
        } finally {
            thread.directory.deleteRecursively()
        }
    }

    fun abandon(thread: ChatThread) {
        if (active.remove(thread) != null) thread.directory.deleteRecursively()
    }

    // A native call may still be finishing when the login expires. Leave the handle
    // revoked until saved/abandon so a late write to the scratch path is also discarded.
    private fun revoke(thread: ChatThread) {
        active.getValue(thread).revoked = true
        thread.directory.deleteRecursively()
    }

    fun delete(chat: String?) {
        active.filterValues { chat == null || it.chat == chat }.keys.forEach(::revoke)
        if (chat == null) root.deleteRecursively()
        else if (uuid(chat)) File(root, chat).deleteRecursively()
    }

    fun logout(session: String) {
        val user = account(session) ?: return
        active.keys.filter { it.session == session }.forEach(::revoke)
        root.listFiles()?.filter { uuid(it.name) }?.forEach { chat ->
            chat.listFiles()?.filter { it.name.startsWith("$user.") }?.forEach { it.deleteRecursively() }
        }
    }
}
