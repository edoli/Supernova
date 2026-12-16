package com.supernova.agent

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract as Docs
import android.provider.DocumentsContract.Document as Doc
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import kotlin.coroutines.CoroutineContext

internal object RelativeFiles {
    fun parts(path: String): List<String> {
        if (path.isEmpty()) return emptyList()
        return path.split('/').also { names ->
            require(names.size <= 32 && names.all { name ->
                name.isNotBlank() && name != "." && name != ".." && name.length <= 255 &&
                    name.none { it.isISOControl() || it == '\\' || it == ':' || it in '\u202a'..'\u202e' }
            })
        }
    }
}

/** Resolve by enumerating real children of the folder chosen for this request. No caller-provided URI or provider ID. */
internal class AgentFiles(private val context: Context, private val tree: Uri) {
    private val db = context.contentResolver
    private val rootId = Docs.getTreeDocumentId(tree)
    private fun uri(id: String) = Docs.buildDocumentUriUsingTree(tree, id)
    private val projection = arrayOf(Doc.COLUMN_DOCUMENT_ID, Doc.COLUMN_DISPLAY_NAME, Doc.COLUMN_MIME_TYPE,
        Doc.COLUMN_SIZE, Doc.COLUMN_LAST_MODIFIED)
    private data class Node(val id: String, val name: String, val mime: String, val size: Long, val modified: Long) {
        val folder get() = mime == Doc.MIME_TYPE_DIR
    }

    private fun children(id: String, job: CoroutineContext): List<Node> = buildList {
        val target = Docs.buildChildDocumentsUriUsingTree(tree, id)
        checkNotNull(db.query(target, projection, null, null, null)).use { rows ->
            while (rows.moveToNext()) {
                job.ensureActive()
                if (size >= 20000) throw TooManyFiles()
                val name = rows.getString(1) ?: continue
                if (runCatching { RelativeFiles.parts(name).size == 1 }.getOrDefault(false)) {
                    add(Node(rows.getString(0), name, rows.getString(2), if (rows.isNull(3)) -1 else rows.getLong(3),
                        rows.getLong(4)))
                }
            }
        }
    }

    private fun folder(names: List<String>, job: CoroutineContext): String = names.fold(rootId) { id, name ->
        children(id, job).singleOrNull { it.folder && it.name == name }?.id ?: throw ToolStopped(R.string.tool_stale)
    }

    private fun find(path: String, job: CoroutineContext): Pair<String, Node> {
        val parts = RelativeFiles.parts(path)
        require(parts.isNotEmpty())
        val parent = folder(parts.dropLast(1), job)
        val node = children(parent, job).singleOrNull { !it.folder && it.name == parts.last() }
            ?: throw ToolStopped(R.string.tool_stale)
        return parent to node
    }

    suspend fun search(call: ToolCall): JSONObject {
        val job = currentCoroutineContext()
        val queue = ArrayDeque<Pair<String, String>>()
        val seen = mutableSetOf<String>()
        queue.add(folder(RelativeFiles.parts(call.item), job) to call.item)
        val items = JSONArray()
        var scanned = 0
        var truncated = false
        scan@ while (queue.isNotEmpty()) {
            val (id, prefix) = queue.removeFirst()
            if (!seen.add(id)) continue
            if (seen.size > 300) { truncated = true; break }
            for (node in children(id, job)) {
                if (++scanned > 20000) { truncated = true; break@scan }
                val path = if (prefix.isBlank()) node.name else "$prefix/${node.name}"
                if (path.length > 500 || path.count { it == '/' } >= 32) { truncated = true; continue }
                if (node.folder) queue.add(node.id to path)
                if (!node.name.contains(call.query, true)) continue
                if (items.length() == call.limit) { truncated = true; break@scan }
                items.put(JSONObject().put("path", path).put("directory", node.folder)
                    .put("bytes", node.size).put("modifiedMs", node.modified))
            }
        }
        return JSONObject().put("items", items).put("truncated", truncated)
    }

    suspend fun read(call: ToolCall): JSONObject {
        val node = find(call.item, currentCoroutineContext()).second
        require(node.mime.startsWith("text/") || node.mime in setOf("application/json", "application/xml"))
        val content = checkNotNull(db.openInputStream(uri(node.id))).bufferedReader(Charsets.UTF_8).use {
            val buffer = CharArray(5001)
            var length = 0
            while (length < buffer.size) {
                val n = it.read(buffer, length, buffer.size - length)
                if (n <= 0) break
                length += n
            }
            String(buffer, 0, length)
        }
        return JSONObject().put("text", content.take(5000)).put("truncated", content.length > 5000)
    }

    data class Mutation(val summary: String, val execute: suspend () -> JSONObject)
    suspend fun plan(call: ToolCall): Mutation {
        val job = currentCoroutineContext()
        if (call.tool == DeviceTool.FILE_ORGANIZE) {
            val rule = Rule.entries.single { it.name.equals(call.item, true) }
            val (_, plan) = FolderStore(context, tree, job).plan(rule, call.query)
            val summary = context.getString(R.string.tool_batch, plan.size) + "\n" + plan.joinToString("\n")
            return Mutation(summary) {
                val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                val prefs = context.getSharedPreferences("folder", Context.MODE_PRIVATE)
                val previous = prefs.getString("tree", null)
                db.takePersistableUriPermission(tree, flags)
                try {
                    val done = FolderStore(context, tree, currentCoroutineContext()).apply(plan)
                    JSONObject().put("changed", done).put("skipped", plan.size - done)
                } finally {
                    val keep = prefs.getString("tree", null)
                    db.persistedUriPermissions.filter {
                        (it.uri == tree || it.uri.toString() == previous) && it.uri.toString() != keep
                    }.forEach { runCatching { db.releasePersistableUriPermission(it.uri, flags) } }
                }
            }
        }
        val names = RelativeFiles.parts(call.item)
        require(names.isNotEmpty())
        if (call.tool == DeviceTool.FILE_WRITE || call.tool == DeviceTool.FOLDER_CREATE) {
            val parent = folder(names.dropLast(1), job)
            val directory = call.tool == DeviceTool.FOLDER_CREATE
            return Mutation(call.arguments()) {
                val active = currentCoroutineContext()
                check(parent == folder(names.dropLast(1), active))
                require(children(parent, active).none { it.name.equals(names.last(), true) })
                active.ensureActive()
                val target = checkNotNull(Docs.createDocument(db, uri(parent),
                    if (directory) Doc.MIME_TYPE_DIR else "text/plain", names.last()))
                if (!directory) checkNotNull(db.openOutputStream(target, "wt")).use { it.write(call.query.toByteArray()) }
                val created = children(parent, active).single { it.id == Docs.getDocumentId(target) }
                JSONObject().put("created", created.name)
            }
        }
        val (parent, file) = find(call.item, job)
        val moving = call.tool == DeviceTool.FILE_MOVE || call.tool == DeviceTool.FILE_COPY
        val destination = if (moving) folder(RelativeFiles.parts(call.destination), job) else parent
        if (moving) require(destination != parent)
        val name = if (call.tool == DeviceTool.FILE_RENAME) RelativeFiles.parts(call.destination).single() else file.name
        val to = when {
            moving -> (if (call.destination.isEmpty()) "" else call.destination + "/") + file.name
            call.tool == DeviceTool.FILE_RENAME -> (names.dropLast(1) + name).joinToString("/")
            else -> null
        }
        val summary = call.item + (to?.let { "\n→ $it" } ?: "") +
            if (file.size >= 0) "\n${file.size} bytes" else ""
        return Mutation(summary) {
            val active = currentCoroutineContext()
            if (find(call.item, active) != (parent to file)) throw ToolStopped(R.string.tool_stale)
            if (moving && destination != folder(RelativeFiles.parts(call.destination), active)) throw ToolStopped(R.string.tool_stale)
            if (call.tool != DeviceTool.FILE_DELETE) require(children(destination, active).none { it.name.equals(name, true) })
            val source = uri(file.id)
            active.ensureActive()
            when (call.tool) {
                DeviceTool.FILE_RENAME -> checkNotNull(Docs.renameDocument(db, source, name))
                DeviceTool.FILE_MOVE -> checkNotNull(Docs.moveDocument(db, source, uri(parent), uri(destination)))
                DeviceTool.FILE_COPY -> {
                    val target = checkNotNull(Docs.createDocument(db, uri(destination), file.mime, name))
                    try {
                        checkNotNull(db.openInputStream(source)).use { input ->
                            checkNotNull(db.openOutputStream(target, "wt")).use { output ->
                                val bytes = ByteArray(65536)
                                var total = 0L
                                while (true) {
                                    active.ensureActive()
                                    val n = input.read(bytes)
                                    if (n < 0) break
                                    output.write(bytes, 0, n)
                                    total += n
                                }
                                check(file.size < 0 || file.size == total)
                            }
                        }
                    } catch (failure: Exception) {
                        runCatching { Docs.deleteDocument(db, target) }
                        throw failure
                    }
                }
                DeviceTool.FILE_DELETE -> check(Docs.deleteDocument(db, source))
                else -> error("Unsupported file operation")
            }
            JSONObject().put("success", true).put("file", name)
        }
    }
}
