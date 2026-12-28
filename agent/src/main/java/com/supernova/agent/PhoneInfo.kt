package com.supernova.agent

import android.Manifest.permission
import android.app.ActivityManager
import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDateTime
import java.time.ZoneId

internal fun Context.granted(name: String) = checkSelfPermission(name) == PackageManager.PERMISSION_GRANTED
internal fun String.localMillis() = LocalDateTime.parse(this).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

internal fun String.localBoundary(default: Long): Long = when {
    isBlank() -> default
    length == 10 -> (this + "T00:00").localMillis()
    else -> localMillis()
}

internal fun Context.deviceInfo(): JSONObject {
    val memory = ActivityManager.MemoryInfo()
    getSystemService(ActivityManager::class.java).getMemoryInfo(memory)
    val storage = StatFs(Environment.getDataDirectory().absolutePath)
    val battery = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
    val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
    return JSONObject().put("model", Build.MODEL).put("brand", Build.MANUFACTURER)
        .put("android", Build.VERSION.RELEASE).put("sdk", Build.VERSION.SDK_INT)
        .put("batteryPercent", if (level >= 0 && scale > 0) level * 100 / scale else JSONObject.NULL)
        .put("charging", getSystemService(BatteryManager::class.java).isCharging)
        .put("dataPartitionBytes", storage.totalBytes).put("availableStorageBytes", storage.availableBytes)
        .put("totalRamBytes", memory.totalMem).put("availableRamBytes", memory.availMem)
}

internal class MediaQuery(private val call: ToolCall) {
    val permissionName: String
    val partialPossible: Boolean
    private val collection: android.net.Uri
    init {
        val kind = call.item.ifBlank { "image" }
        collection = when (kind) {
            "image" -> MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
            "video" -> MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
            "audio" -> MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
            else -> error("Unsupported media kind")
        }
        permissionName = if (Build.VERSION.SDK_INT < 33) permission.READ_EXTERNAL_STORAGE else when (kind) {
            "image" -> permission.READ_MEDIA_IMAGES
            "video" -> permission.READ_MEDIA_VIDEO
            else -> permission.READ_MEDIA_AUDIO
        }
        partialPossible = kind != "audio" && Build.VERSION.SDK_INT >= 34
    }

    private fun full(ctx: Context) = Environment.isExternalStorageManager() || ctx.granted(permissionName)

    fun allowed(ctx: Context) = full(ctx) ||
        (Build.VERSION.SDK_INT >= 34 && partialPossible && ctx.granted(permission.READ_MEDIA_VISUAL_USER_SELECTED))

    suspend fun read(ctx: Context): JSONObject {
        if (!allowed(ctx)) throw ToolStopped(R.string.tool_permission_denied)
        val aggregate = call.tool == DeviceTool.MEDIA_COUNT
        val albums = call.tool == DeviceTool.MEDIA_ALBUMS
        val projection = when {
            aggregate -> arrayOf("_id")
            albums -> arrayOf("relative_path")
            else -> arrayOf("_display_name", "relative_path", "mime_type", "_size", "date_added")
        }
        val selection = mutableListOf("is_trashed=0", "is_pending=0")
        val args = mutableListOf<String>()
        if (call.query.isNotBlank()) {
            selection.add("(instr(lower(relative_path),lower(?))>0 OR instr(lower(_display_name),lower(?))>0)")
            args.add(call.query)
            args.add(call.query)
        }
        if (call.from.isNotEmpty()) {
            selection.add("date_added>=?")
            args.add((call.from.localMillis() / 1000).toString())
        }
        if (call.until.isNotEmpty()) {
            selection.add("date_added<?")
            args.add((call.until.localMillis() / 1000).toString())
        }
        val entries = JSONArray()
        val folders = mutableMapOf<String, Int>()
        val out = JSONObject().put("kind", call.item.ifBlank { "image" })
            .put("scope", if (full(ctx)) "local shared storage" else "selected items only, NOT a library total")
            .put("dateField", "added to device").put("filter", call.query)
        if (call.item in listOf("", "image")) out.put("includesScreenshotsAndOtherImages", true)
        val result = ctx.contentResolver.query(collection, projection, selection.joinToString(" AND "),
            args.toTypedArray(), if (aggregate || albums) null else "date_added DESC")
            ?: throw ToolStopped(R.string.tool_unavailable)
        result.use { cursor ->
            out.put("count", cursor.count)
            if (aggregate) return out
            while (cursor.moveToNext()) {
                currentCoroutineContext().ensureActive()
                if (albums) {
                    val folder = cursor.getString(0).orEmpty()
                    folders[folder] = (folders[folder] ?: 0) + 1
                } else {
                    entries.put(JSONObject().put("name", cursor.getString(0)).put("folder", cursor.getString(1))
                        .put("mime", cursor.getString(2)).put("bytes", cursor.getLong(3))
                        .put("addedEpochSeconds", cursor.getLong(4)))
                    if (entries.length() == call.limit) break
                }
            }
        }
        if (albums) {
            folders.entries.sortedByDescending { it.value }.take(call.limit).forEach {
                entries.put(JSONObject().put("folder", it.key).put("count", it.value))
            }
            out.put("folderCount", folders.size)
        }
        return out.put("items", entries)
    }
}

internal val Launchable.app get() = ComponentName(packageName, activity)
internal fun Context.launchableApps(): List<Launchable> {
    val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    return packageManager.queryIntentActivities(intent, 0).asSequence()
        .filter { it.activityInfo.exported && it.activityInfo.enabled && it.activityInfo.permission.isNullOrEmpty() &&
            it.activityInfo.packageName != packageName }
        .map { Launchable(it.loadLabel(packageManager).toString(), it.activityInfo.packageName, it.activityInfo.name) }
        .distinctBy { it.app }.sortedBy { it.name }.toList()
}

/** Live queries are independent of the optional local history. */
class AgentNotifications : NotificationListenerService() {
    override fun onNotificationPosted(sbn: StatusBarNotification) {
        NotificationHistory.get(this).enqueue(sbn, removed = false)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        NotificationHistory.get(this).enqueue(sbn, removed = true)
    }

    override fun onListenerConnected() { current = this }
    override fun onListenerDisconnected() {
        if (current === this) current = null
    }
    override fun onDestroy() {
        if (current === this) current = null
        super.onDestroy()
    }

    internal fun list(filter: NotificationFilter, limit: Int): JSONObject {
        if (current !== this || !hasAlertAccess()) throw ToolStopped(R.string.tool_permission_denied)
        val items = JSONArray()
        for (entry in activeNotifications.orEmpty().sortedByDescending { it.postTime }) {
            val n = entry.notification
            if (!filter.accepts(entry.packageName) || entry.packageName == packageName || n.visibility == Notification.VISIBILITY_SECRET ||
                n.flags and Notification.FLAG_GROUP_SUMMARY != 0) continue
            val (title, body) = n.previewText()
            if (sensitiveAlert(title, body)) continue
            if (!filter.matches(entry.packageName, title, body)) continue
            items.put(JSONObject().put("package", entry.packageName).put("timeMs", entry.postTime)
                .put("title", title.take(100)).put("text", body.take(350)))
            if (items.length() >= limit) break
        }
        return JSONObject().put("items", items).put("package", filter.packageName)
            .put("coverage", "active notifications only, protected content excluded, unread total unknown")
    }

    companion object {
        @Volatile internal var current: AgentNotifications? = null
            private set
    }
}
