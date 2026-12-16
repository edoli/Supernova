package com.supernova.agent

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract as Docs
import android.provider.DocumentsContract.Document as Doc
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import kotlin.coroutines.CoroutineContext

internal class FolderStore(context: Context, val tree: Uri, private val job: CoroutineContext) {
    private val resolver = context.contentResolver
    private val prefs = context.getSharedPreferences("folder", Context.MODE_PRIVATE)
    private val root = Docs.getTreeDocumentId(tree)
    private fun doc(id: String) = Docs.buildDocumentUriUsingTree(tree, id)
    private val projection = arrayOf(Doc.COLUMN_DOCUMENT_ID, Doc.COLUMN_DISPLAY_NAME, Doc.COLUMN_MIME_TYPE,
        Doc.COLUMN_SIZE, Doc.COLUMN_LAST_MODIFIED, Doc.COLUMN_FLAGS)

    private fun query(uri: Uri): List<Entry> = buildList {
        checkNotNull(resolver.query(uri, projection, null, null, null)).use { rows ->
            while (rows.moveToNext()) {
                job.ensureActive()
                if (size >= 2000) throw TooManyFiles()
                val flags = rows.getInt(5)
                add(Entry(rows.getString(0), rows.getString(1), rows.getString(2),
                    if (rows.isNull(3)) -1 else rows.getLong(3), rows.getLong(4),
                    flags and Doc.FLAG_SUPPORTS_MOVE != 0, flags and Doc.FLAG_SUPPORTS_RENAME != 0))
            }
        }
    }

    private fun children(id: String) = query(Docs.buildChildDocumentsUriUsingTree(tree, id))
    private fun digest(file: Entry): String? = try {
        val sha = MessageDigest.getInstance("SHA-256")
        checkNotNull(resolver.openInputStream(doc(file.id))).use { stream ->
            val bytes = ByteArray(65536)
            while (true) {
                job.ensureActive()
                val length = stream.read(bytes)
                if (length < 0) break
                sha.update(bytes, 0, length)
            }
        }
        android.util.Base64.encodeToString(sha.digest(), android.util.Base64.NO_WRAP)
    } catch (_: java.io.IOException) { null }

    fun plan(rule: Rule, prefix: String): Pair<Int, List<Change>> {
        val files = children(root).filter { it.mime != Doc.MIME_TYPE_DIR }
        return files.size to Organizer.plan(files, rule, prefix, ::digest)
    }

    private fun save(records: JSONArray) {
        check(prefs.edit().putString("tree", tree.toString()).putString("records", records.toString()).commit())
    }

    // Provider-native moves only. Never emulate a failed move by deleting the original.
    fun apply(plan: List<Change>): Int {
        val records = JSONArray()
        val existing = children(root).associateBy { it.name.lowercase() }
        val groups = mutableMapOf<String, String>()
        val occupied = mutableMapOf<String, MutableSet<String>>()
        occupied[root] = existing.keys.toMutableSet()
        for (change in plan) {
            job.ensureActive()
            val file = change.entry
            if (existing[file.name.lowercase()] != file) continue
            val moved = runCatching {
                val from = doc(file.id)
                if (query(from).single() != file) return@runCatching null
                if (change.hash != null && digest(file) != change.hash) return@runCatching null
                val parent = if (change.folder.isEmpty()) root else groups.getOrPut(change.folder) {
                    val folder = existing[change.folder.lowercase()]
                    if (folder != null) {
                        check(folder.mime == Doc.MIME_TYPE_DIR)
                        folder.id
                    } else Docs.getDocumentId(checkNotNull(
                        Docs.createDocument(resolver, doc(root), Doc.MIME_TYPE_DIR, change.folder)))
                }
                val names = occupied.getOrPut(parent) { children(parent).mapTo(mutableSetOf()) { it.name.lowercase() } }
                if (change.name.lowercase() in names) return@runCatching null
                job.ensureActive()
                val to = if (parent == root) Docs.renameDocument(resolver, from, change.name)
                    else Docs.moveDocument(resolver, from, doc(root), doc(parent))
                if (to == null) return@runCatching null
                names.add(change.name.lowercase())
                JSONObject().put("parent", parent).put("id", Docs.getDocumentId(to))
                    .put("name", change.name).put("old", file.name).put("size", file.size)
                    .put("label", change.toString())
            }.getOrNull()
            if (moved != null) {
                records.put(moved)
                save(records)
            }
        }
        return records.length()
    }

    fun undo(records: JSONArray): Int {
        val names = children(root).mapTo(mutableSetOf()) { it.name.lowercase() }
        var done = 0
        for (i in records.length() - 1 downTo 0) {
            job.ensureActive()
            val record = records.getJSONObject(i)
            val old = record.getString("old")
            if (old.lowercase() in names) continue
            val ok = runCatching {
                val from = doc(record.getString("id"))
                val current = query(from).single()
                check(current.name == record.getString("name") && current.size == record.getLong("size"))
                val parent = record.getString("parent")
                if (parent == root) Docs.renameDocument(resolver, from, old) != null
                else Docs.moveDocument(resolver, from, doc(parent), doc(root)) != null
            }.getOrDefault(false)
            if (ok) {
                names.add(old.lowercase())
                records.remove(i)
                save(records)
                done++
            }
        }
        return done
    }
}

internal class TooManyFiles : Exception()
