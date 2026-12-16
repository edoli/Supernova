package com.supernova.agent

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.PriorityQueue

/** This code runs on both sides of the Binder boundary. Roots come from Android, never the caller. */
internal class SharedDisk(
    private val roots: Map<String, File>,
    private val mime: (String) -> String? = { java.net.URLConnection.guessContentTypeFromName(it) },
    private val active: () -> Unit = {}
) {
    private data class Stamp(val id: String, val bytes: Long, val modified: Long, val folder: Boolean)
    private data class Edit(val from: String, val to: String, val stamp: Stamp?, val hash: String? = null)
    private data class Plan(val edits: List<Edit>, val preview: JSONObject)
    private data class Hit(val path: String, val file: Stamp)

    private fun join(parent: String, name: String) = if (parent.isEmpty()) name else "$parent/$name"
    private fun volume(path: String) = path.substringBefore('/').takeIf { it.startsWith('@') }.orEmpty()
    private fun permitted(parts: List<String>): Boolean {
        if (!parts.firstOrNull().equals("Android", true)) return true
        return parts.size == 1 || parts[1].equals("media", true)
    }

    private fun resolve(path: String, change: Boolean = false): File {
        require(path.length <= 500)
        val volume = volume(path)
        val root = requireNotNull(roots[volume])
        val parts = RelativeFiles.parts(path).drop(if (volume.isEmpty()) 0 else 1)
        require(permitted(parts))
        if (change) require(parts.isNotEmpty() && !(parts[0].equals("Android", true) && parts.size <= 2))
        var file = root
        for (name in parts) {
            file = File(file, name)
            require(!Files.isSymbolicLink(file.toPath()))
        }
        require(file.canonicalFile == file.absoluteFile)
        return file
    }

    private fun stamp(file: File): Stamp {
        val attr = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        require(attr.isRegularFile || attr.isDirectory)
        val key: Any? = attr.fileKey()
        return Stamp((key ?: attr.creationTime()).toString(), attr.size(), attr.lastModifiedTime().toMillis(), attr.isDirectory)
    }

    private fun checkedFile(path: String, edit: Boolean = false): File {
        val file = resolve(path, edit)
        require(!stamp(file).folder)
        return file
    }

    private fun directory(path: String) = resolve(path).also { require(stamp(it).folder) }

    private fun safeName(name: String) = runCatching { RelativeFiles.parts(name).size == 1 }.getOrDefault(false)

    /** Walk in place and only keep the best N matches. Do not resolve or open every photo in a name search. */
    fun search(path: String, query: String, order: String, limit: Int): JSONObject {
        require(query.length <= 300 && limit in 1..50 && order in setOf("", "largest", "newest", "children"))
        val sorted = order == "largest" || order == "newest"
        val hits = PriorityQueue(compareBy<Hit> { if (order == "largest") it.file.bytes else it.file.modified }
            .thenBy { it.path })
        val found = mutableListOf<Hit>()
        val pending = ArrayDeque<Pair<String, File>>()
        pending.add(path to directory(path))
        if (path.isEmpty() && order != "children") roots.filterKeys { it.isNotEmpty() }.forEach { (id, root) ->
            pending.add(id to root)
        }
        var scanned = 0
        var skipped = 0
        var matches = 0
        var truncated = false
        scan@ while (pending.isNotEmpty()) {
            active()
            val (prefix, parent) = pending.removeFirst()
            val names = parent.list()
            if (names == null) {
                if (prefix == path) throw IOException("Directory unavailable")
                skipped++
                continue
            }
            for (name in names) {
                if (++scanned % 128 == 0) active()
                if (scanned > 250000) { truncated = true; break@scan }
                val relative = join(prefix, name)
                if (relative.length > 500 || relative.count { it == '/' } >= 32 || !safeName(name) ||
                    (prefix.isEmpty() && name.startsWith('@'))) { skipped++; continue }
                if (parent.name.equals("Android", true) && !name.equals("media", true) &&
                    roots.values.any { it == parent.parentFile }) continue
                val file = File(parent, name)
                val info = try { stamp(file) } catch (_: IOException) {
                    skipped++
                    continue
                } catch (_: IllegalArgumentException) { skipped++; continue }
                if (info.folder && order != "children") pending.add(relative to file)
                if (!name.contains(query, true) || sorted && info.folder) continue
                matches++
                val hit = Hit(relative, info)
                if (sorted) {
                    hits.add(hit)
                    if (hits.size > limit) hits.remove()
                } else if (found.size < limit) found.add(hit)
                else { truncated = true; break@scan }
            }
        }
        if (sorted) {
            while (hits.isNotEmpty()) found.add(hits.remove())
            found.reverse()
        }
        val items = JSONArray()
        for ((name, file) in found) items.put(JSONObject().put("path", name).put("directory", file.folder)
            .put("bytes", file.bytes).put("modifiedMs", file.modified))
        return JSONObject().put("items", items).put("truncated", truncated || matches > limit || skipped > 0)
            .put("scanComplete", !truncated && skipped == 0).put("skipped", skipped)
            .put("storage", "shared user files excluding protected app directories")
            .also { if (path.isEmpty()) it.put("removable", JSONArray(roots.keys.filter(String::isNotEmpty))) }
    }

    private fun type(file: File): String = mime(file.name.lowercase()) ?: "application/octet-stream"

    fun read(path: String): JSONObject {
        val file = checkedFile(path)
        val type = type(file)
        require(type.startsWith("text/") || type in setOf("application/json", "application/xml") ||
            file.extension.lowercase() in setOf("txt", "csv", "json", "xml", "md", "log", "yaml", "yml", "html"))
        val text = Files.newInputStream(file.toPath(), NOFOLLOW_LINKS).bufferedReader(Charsets.UTF_8).use {
            val buffer = CharArray(5001)
            var count = 0
            while (count < buffer.size) {
                val size = it.read(buffer, count, buffer.size - count)
                if (size < 0) break
                count += size
            }
            String(buffer, 0, count)
        }
        require('\u0000' !in text)
        return JSONObject().put("text", text.take(5000)).put("truncated", text.length > 5000)
    }

    private fun digest(file: File): String {
        val hash = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(file.toPath(), NOFOLLOW_LINKS).use { input ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                active()
                val n = input.read(buffer)
                if (n == -1) break
                hash.update(buffer, 0, n)
            }
        }
        return java.util.Base64.getEncoder().encodeToString(hash.digest())
    }

    private fun organize(path: String, rule: Rule, prefix: String): List<Edit> {
        val parent = directory(path)
        require(parent !in roots.values && !parent.name.equals("Android", true))
        val stamps = mutableMapOf<String, Stamp>()
        val files = mutableListOf<Entry>()
        for (name in checkNotNull(parent.list())) {
            active()
            if (!safeName(name)) continue
            val id = join(path, name)
            val file = resolve(id, true)
            val info = stamp(file)
            if (info.folder) continue
            if (files.size == 2000) throw TooManyFiles()
            stamps[id] = info
            files.add(Entry(id, name, type(file), info.bytes, info.modified, true, true))
        }
        return Organizer.plan(files, rule, prefix) { digest(checkedFile(it.id)) }.map { change ->
            val dir = if (change.folder.isEmpty()) path else join(path, change.folder)
            val target = join(dir, change.name)
            resolve(target, true)
            Edit(change.entry.id, target, stamps.getValue(change.entry.id), change.hash)
        }
    }

    private fun build(kind: String, item: String, destination: String, text: String): Plan {
        active()
        require(text.length <= 6000 && '\u0000' !in text)
        val edits = when (kind) {
            "file_organize" -> organize(destination, Rule.entries.single { it.name.equals(item, true) }, text)
            "file_write", "folder_create" -> {
                val target = resolve(item, true)
                require(target.parentFile?.isDirectory == true && Files.notExists(target.toPath(), NOFOLLOW_LINKS))
                listOf(Edit("", item, null))
            }
            "file_move", "file_copy", "file_delete", "file_rename" -> {
                val file = checkedFile(item, true)
                val target = when (kind) {
                    "file_delete" -> ""
                    "file_rename" -> {
                        require(safeName(destination))
                        join(item.substringBeforeLast('/', ""), destination)
                    }
                    else -> {
                        directory(destination)
                        join(destination, file.name)
                    }
                }
                if (target.isNotEmpty()) {
                    require(Files.notExists(resolve(target, true).toPath(), NOFOLLOW_LINKS))
                    if (kind != "file_copy") require(volume(item) == volume(target))
                }
                listOf(Edit(item, target, stamp(file)))
            }
            else -> throw IllegalArgumentException("Unknown file action")
        }
        val summary = StringBuilder()
        val sha = MessageDigest.getInstance("SHA-256")
        fun include(value: String) {
            sha.update(value.toByteArray())
            sha.update(0.toByte())
        }
        listOf(kind, item, destination, text).forEach(::include)
        for ((from, to, version, hash) in edits) {
            include(from)
            include(to)
            include(version.toString())
            include(hash.orEmpty())
            if (from.isNotEmpty()) summary.append(from)
            if (from.isNotEmpty() && to.isNotEmpty()) summary.append("  →  ")
            summary.append(to)
            if (version != null) summary.append(" (").append(version.bytes).append(" bytes)")
            summary.append('\n')
            if (summary.length > 110000) throw TooManyFiles()
        }
        if (kind == "file_write") summary.append('\n').append(text)
        val fingerprint = java.util.Base64.getEncoder().encodeToString(sha.digest())
        return Plan(edits, JSONObject().put("fingerprint", fingerprint).put("count", edits.size)
            .put("summary", summary.toString().trimEnd()))
    }

    fun preview(kind: String, item: String, destination: String, text: String) =
        build(kind, item, destination, text).preview

    private fun create(target: File, write: (java.io.OutputStream) -> Unit) {
        val stream = Files.newOutputStream(target.toPath(), CREATE_NEW, WRITE, NOFOLLOW_LINKS)
        try {
            stream.use(write)
        } catch (failure: Exception) {
            runCatching { Files.deleteIfExists(target.toPath()) }
            throw failure
        }
    }

    private fun applyOne(kind: String, edit: Edit, text: String) {
        active()
        val source = if (edit.from.isNotEmpty()) checkedFile(edit.from, true).also {
            check(stamp(it) == edit.stamp)
        } else null
        if (kind == "file_delete") {
            Files.delete(checkNotNull(source).toPath())
            return
        }
        val target = resolve(edit.to, true)
        require(Files.notExists(target.toPath(), NOFOLLOW_LINKS))
        when (kind) {
            "folder_create" -> Files.createDirectory(target.toPath())
            "file_write" -> create(target) { it.write(text.toByteArray()) }
            "file_copy" -> Files.newInputStream(checkNotNull(source).toPath(), NOFOLLOW_LINKS).use { input ->
                create(target) { output ->
                    val buffer = ByteArray(128 * 1024)
                    var count = 0L
                    while (true) {
                        active()
                        val n = input.read(buffer)
                        if (n < 0) break
                        output.write(buffer, 0, n)
                        count += n
                    }
                    check(count == edit.stamp!!.bytes && stamp(source) == edit.stamp)
                }
            }
            "file_move", "file_rename", "file_organize" -> {
                val parent = requireNotNull(target.parentFile)
                if (kind == "file_organize" && !parent.isDirectory) Files.createDirectory(parent.toPath())
                // Both paths are on one volume. Never overwrite an existing name.
                Files.move(checkNotNull(source).toPath(), target.toPath())
            }
            else -> error("Unknown file action")
        }
    }

    /** Rebuild the plan in the actual filesystem process and compare it with the reviewed one. */
    fun apply(kind: String, item: String, destination: String, text: String, fingerprint: String): JSONObject {
        val plan = build(kind, item, destination, text)
        if (plan.preview.getString("fingerprint") != fingerprint) return JSONObject().put("stale", true)
        var done = 0
        for (edit in plan.edits) {
            if (kind == "file_organize" && resolve(edit.to, true).exists()) continue
            applyOne(kind, edit, text)
            done++
        }
        return JSONObject().put("changed", done).put("skipped", plan.edits.size - done)
    }
}
