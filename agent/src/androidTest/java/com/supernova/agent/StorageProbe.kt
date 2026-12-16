package com.supernova.agent

import android.content.Context
import android.os.Build
import android.os.Environment
import kotlinx.coroutines.runBlocking
import java.util.UUID

/** Exercise the same dispatcher with and without Android all-files access on a disposable AVD. */
internal object StorageProbe {
    fun verify(context: Context, session: IPorterSession?): String = runBlocking {
        check(BuildConfig.DEBUG && Build.MODEL.startsWith("sdk_gphone"))
        val storage = SharedStorage(context, session)
        check(storage.route == currentStorage())
        if (session == null) check(Environment.isExternalStorageManager())
        else check(session.serverUid == 2000)
        val path = "Documents/Supernova-" + UUID.randomUUID().toString().take(9)
        suspend fun edit(tool: DeviceTool, item: String, destination: String = "", text: String = "") {
            val change = storage.plan(ToolCall(tool, text, item, destination))
            check(change.execute().getInt("changed") == 1)
        }
        suspend fun read(item: String) = storage.query(ToolCall(DeviceTool.FILE_READ, item = item)).getString("text")
        val first = "$path/first.txt"
        val next = "$path/second.txt"
        edit(DeviceTool.FOLDER_CREATE, path)
        edit(DeviceTool.FOLDER_CREATE, "$path/sub")
        edit(DeviceTool.FILE_WRITE, first, text = "storage-test")
        check(read(first) == "storage-test")
        check(runCatching { edit(DeviceTool.FILE_WRITE, first, text = "collision") }.isFailure)
        val stale = storage.plan(ToolCall(DeviceTool.FILE_DELETE, item = first))
        edit(DeviceTool.FILE_COPY, first, "$path/sub")
        edit(DeviceTool.FILE_RENAME, first, "second.txt")
        edit(DeviceTool.FILE_WRITE, first, text = "different length")
        check(runCatching { stale.execute() }.isFailure)
        check(read(first) == "different length")
        edit(DeviceTool.FILE_DELETE, first)
        edit(DeviceTool.FILE_MOVE, next, "$path/sub")
        val found = storage.query(ToolCall(DeviceTool.FILE_SEARCH, ".txt", path, "largest"))
        check(found.getJSONArray("items").length() == 2)
        edit(DeviceTool.FILE_ORGANIZE, "duplicates", "$path/sub")
        val sorted = storage.query(ToolCall(DeviceTool.FILE_SEARCH, ".txt", path))
        val items = sorted.getJSONArray("items")
        check(items.length() == 2 && items.toString().contains("Duplicates"))
        repeat(2) {
            val file = items.getJSONObject(it).getString("path")
            check(file.startsWith("$path/sub/") && read(file) == "storage-test")
            edit(DeviceTool.FILE_DELETE, file)
        }
        for (bad in listOf("$path/../secret.txt", "Android/data/test.txt", "/data/local/tmp/test.txt")) {
            check(runCatching { storage.plan(ToolCall(DeviceTool.FILE_WRITE, "blocked", bad)) }.isFailure)
        }
        "OK. " + storage.route + " allFiles=" + Environment.isExternalStorageManager() +
            " create, search, read, copy, rename, move, organize, delete, stale, bounds and collisions."
    }
}
