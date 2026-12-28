package com.supernova.agent

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.os.RemoteException
import android.os.storage.StorageManager
import android.provider.Settings
import android.webkit.MimeTypeMap
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import org.json.JSONObject
import java.io.File

internal fun Context.storageSettings(): Intent {
    val specific = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName"))
    return if (specific.resolveActivity(packageManager) != null) specific
        else Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
}

internal enum class StorageRoute(val title: Int) {
    PORTER(R.string.storage_porter), ALL(R.string.storage_all), PICK(R.string.storage_pick)
}

// Porter status reports available access even if the task never touched a file.
internal fun DeviceTool.receiptStorage(result: JSONObject): StorageRoute? = when (access) {
    ToolAccess.FILES, ToolAccess.EDIT, ToolAccess.ERASE ->
        StorageRoute.entries.find { it.name == result.optString("fileAccess") }
    else -> null
}

internal fun storageRoute(porter: Boolean, all: Boolean) = when {
    porter -> StorageRoute.PORTER
    all -> StorageRoute.ALL
    else -> StorageRoute.PICK
}

internal fun currentStorage() = storageRoute(SessionProvider.connectedSession() != null, Environment.isExternalStorageManager())

internal fun Context.storageDescription(): String = getString(when (currentStorage()) {
    StorageRoute.PORTER -> R.string.storage_porter_info
    StorageRoute.ALL -> R.string.storage_all_info
    StorageRoute.PICK -> R.string.storage_pick_info
})

internal fun Context.diskForUser(active: () -> Unit): SharedDisk {
    val roots = mutableMapOf<String, File>()
    // A standalone app_process has no application package for Environment's volume query.
    // Porter is bound to the primary user only. Never accept a mount path from the manager.
    val removable = if (android.os.Process.myUid() == SessionContract.SHELL_UID) {
        roots[""] = File("/storage/emulated/0").canonicalFile
        File("/storage").listFiles().orEmpty().toList()
    } else {
        roots[""] = Environment.getExternalStorageDirectory().canonicalFile
        getSystemService(StorageManager::class.java).storageVolumes.filter {
            it.isRemovable && !it.isPrimary && it.state == Environment.MEDIA_MOUNTED
        }.mapNotNull { it.directory }
    }
    for (root in removable) {
        if (root.parent == "/storage" && root.name.matches(Regex("[0-9A-Fa-f-]{4,64}")) &&
            root.canonicalFile == root && root.isDirectory) roots["@" + root.name] = root
    }
    return SharedDisk(roots, { MimeTypeMap.getSingleton().getMimeTypeFromExtension(it.substringAfterLast('.', "")) }, active)
}

/** A reviewed background command or file operation belongs to this job and this exact Porter session. */
internal suspend fun IPorterSession.taskCheck(): IFileCheck {
    val job = currentCoroutineContext()
    return object : IFileCheck.Stub() {
        override fun active() = job.isActive && SessionProvider.connectedSession() === this@taskCheck
    }
}

/** A change always finishes on the reviewed backend. Never replay an ambiguous Binder failure. */
internal class SharedStorage(private val context: Context, private val remote: IPorterSession?) {
    val route = if (remote != null) StorageRoute.PORTER else StorageRoute.ALL

    private suspend fun invoke(
        local: (SharedDisk) -> JSONObject,
        porter: IPorterSession.(IFileCheck) -> String
    ): JSONObject {
        val job = currentCoroutineContext()
        job.ensureActive()
        if (remote == null) {
            if (!Environment.isExternalStorageManager()) throw ToolStopped(R.string.tool_permission_denied)
            return local(context.diskForUser { job.ensureActive() })
        }
        if (SessionProvider.connectedSession() !== remote) throw ToolStopped(R.string.storage_disconnected)
        val check = remote.taskCheck()
        val result = try { JSONObject(remote.porter(check)) } catch (_: RemoteException) {
            throw ToolStopped(R.string.storage_disconnected)
        }
        job.ensureActive()
        if (result.optBoolean("tooLarge")) throw TooManyFiles()
        return result
    }

    suspend fun query(call: ToolCall): JSONObject = when (call.tool) {
        DeviceTool.FILE_SEARCH -> invoke({ it.search(call.item, call.query, call.destination, call.limit) }) {
            findSharedFiles(call.item, call.query, call.destination, call.limit, it)
        }
        DeviceTool.FILE_READ -> invoke({ it.read(call.item) }) { readSharedText(call.item) }
        else -> error("File query expected")
    }

    suspend fun plan(call: ToolCall): AgentFiles.Mutation {
        val kind = call.tool.key
        val preview = invoke({ it.preview(kind, call.item, call.destination, call.query) }) {
            previewSharedEdit(kind, call.item, call.destination, call.query, it)
        }
        val fingerprint = preview.getString("fingerprint")
        val count = if (call.tool == DeviceTool.FILE_ORGANIZE)
            context.getString(R.string.tool_batch, preview.getInt("count")) + "\n" else ""
        return AgentFiles.Mutation(count + preview.getString("summary")) {
            val result = invoke({ it.apply(kind, call.item, call.destination, call.query, fingerprint) }) {
                applySharedEdit(kind, call.item, call.destination, call.query, fingerprint, it)
            }
            if (result.optBoolean("stale")) throw ToolStopped(R.string.tool_stale)
            result
        }
    }
}
