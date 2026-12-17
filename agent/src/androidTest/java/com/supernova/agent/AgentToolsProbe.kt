package com.supernova.agent

import android.app.Instrumentation
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Process
import android.provider.CalendarContract
import android.provider.CalendarContract.Calendars
import android.provider.DocumentsContract
import android.provider.MediaStore
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.time.LocalDate
import java.util.UUID

/** Local, disposable emulator data only. No ChatGPT account is used by these probes. */
internal object AgentToolsProbe {
    fun verify(test: Instrumentation, kind: String): String = runBlocking {
        val context = test.targetContext
        check(BuildConfig.DEBUG && android.os.Build.MODEL.startsWith("sdk_gphone"))
        val marker = "SupernovaProbe" + UUID.randomUUID().toString().take(8)
        withTimeout(120000) {
            when {
                kind == "media" -> media(context, marker)
                kind == "calendar" -> calendar(context, marker)
                kind == "notifications" -> notifications(context, marker)
                kind.startsWith("folder-") -> folder(test, kind.removePrefix("folder-"), marker)
                else -> error("Unknown tool probe")
            }
        }
    }

    private suspend fun media(context: Context, marker: String): String {
        val db = context.contentResolver
        val id = checkNotNull(db.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put("_display_name", "$marker.jpg")
            put("relative_path", "Pictures/$marker")
            put("mime_type", "image/jpeg")
            put("is_pending", 1)
        }))
        try {
            val image = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888)
            checkNotNull(db.openOutputStream(id)).use { check(image.compress(Bitmap.CompressFormat.JPEG, 90, it)) }
            image.recycle()
            check(db.update(id, ContentValues().apply { put("is_pending", 0) }, null, null) == 1)
            for (kind in listOf("image", "video", "audio")) {
                val call = ToolCall(DeviceTool.MEDIA_COUNT, marker, kind)
                val result = MediaQuery(call).read(context)
                check(result.getInt("count") == (if (kind == "image") 1 else 0))
                check(!result.has("items"))
                val list = MediaQuery(call.copy(tool = DeviceTool.MEDIA_LIST)).read(context).getJSONArray("items")
                val albums = MediaQuery(call.copy(tool = DeviceTool.MEDIA_ALBUMS)).read(context).getJSONArray("items")
                if (kind == "image") {
                    check(list.getJSONObject(0).getString("name") == "$marker.jpg")
                    check(albums.getJSONObject(0).getInt("count") == 1)
                } else check(list.length() == 0 && albums.length() == 0)
            }
        } finally { db.delete(id, null, null) }
        return "OK. Local MediaStore counts, lists, albums, filters, synthetic image removed."
    }

    private suspend fun calendar(context: Context, marker: String): String {
        val db = context.contentResolver
        val target = Calendars.CONTENT_URI.buildUpon().appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
            .appendQueryParameter(Calendars.ACCOUNT_NAME, marker)
            .appendQueryParameter(Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL).build()
        val uri = checkNotNull(db.insert(target, ContentValues().apply {
            put(Calendars.ACCOUNT_NAME, marker)
            put(Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL)
            put(Calendars.NAME, marker)
            put(Calendars.CALENDAR_DISPLAY_NAME, marker)
            put(Calendars.CALENDAR_COLOR, 0xff223344.toInt())
            put(Calendars.CALENDAR_ACCESS_LEVEL, Calendars.CAL_ACCESS_OWNER)
            put(Calendars.OWNER_ACCOUNT, marker)
            put(Calendars.VISIBLE, 1)
            put(Calendars.SYNC_EVENTS, 1)
            put(Calendars.CALENDAR_TIME_ZONE, "UTC")
        }))
        try {
            val test = AgentCalendar(context)
            val list = test.list().getJSONArray("items")
            val handle = (0 until list.length()).map { list.getJSONObject(it) }
                .single { it.getString("name") == marker }.getString("calendar")
            val day = LocalDate.now().plusDays(1)
            val add = ToolCall(DeviceTool.EVENT_ADD, marker, handle, from = "${day}T10:00", until = "${day}T11:00")
            val chosen = test.choices(add).single()
            check(chosen.id == ContentUris.parseId(uri))
            check(test.plan(add, chosen).execute().getBoolean("success"))
            val read = ToolCall(DeviceTool.EVENTS, marker, from = "${day}T00:00")
            val event = test.search(read).getJSONArray("items").getJSONObject(0)
            val rename = ToolCall(DeviceTool.EVENT_UPDATE, marker + " changed", event.getString("event"))
            val stale = test.plan(rename, null)
            check(test.plan(rename, null).execute().getBoolean("success"))
            check(runCatching { stale.execute() }.exceptionOrNull() is ToolStopped)
            val updated = test.search(read).getJSONArray("items").getJSONObject(0)
            check(updated.getString("title") == rename.query)
            val remove = ToolCall(DeviceTool.EVENT_DELETE, item = updated.getString("event"))
            check(test.plan(remove, null).execute().getBoolean("success"))
            check(test.search(read).getJSONArray("items").length() == 0)
        } finally {
            db.delete(ContentUris.withAppendedId(target, ContentUris.parseId(uri)), null, null)
        }
        return "OK. Disposable local calendar, event created, read, updated, stale write rejected and deleted."
    }

    private suspend fun notifications(context: Context, marker: String): String {
        val source = context.createPackageContext(context.packageName, 0)
        val manager = source.getSystemService(NotificationManager::class.java)
        val id = "testProbes"
        manager.createNotificationChannel(NotificationChannel(id, "Probe", NotificationManager.IMPORTANCE_LOW))
        try {
            manager.notify(845, Notification.Builder(source, id).setContentTitle(marker)
                .setSmallIcon(android.R.drawable.ic_dialog_info).build())
            withTimeout(45000) { while (AgentNotifications.current == null) delay(250) }
            delay(400)
            val service = checkNotNull(AgentNotifications.current)
            fun notices(pkg: String?, query: String) =
                service.list(NotificationFilter(pkg, query), 20).getJSONArray("items")
            check(notices(null, marker).length() == 0)
            val other = notices(null, "SupernovaNoticeFixture")
            check(other.length() == 1)
            check(other.getJSONObject(0).getString("title").contains("SupernovaNoticeFixture"))
            val actual = other.getJSONObject(0).getString("package")
            check(notices(actual, "SupernovaNoticeFixture").length() == 1)
            check(notices("$actual.other", "SupernovaNoticeFixture").length() == 0)
            check(SkillStore(context).list().single { it.skill.name == "read-messages" }.enabled)
            check(context.launchableApps().isNotEmpty())
        } finally { manager.cancel(845) }
        return "OK. Inbox skill, app discovery, exact package filter, own and sensitive notification exclusion."
    }

    private suspend fun folder(test: Instrumentation, directory: String, marker: String): String {
        require(directory.matches(Regex("SupernovaTest[0-9a-zA-Z]+")))
        val ctx = test.targetContext
        val host = test.startActivitySync(Intent(ctx, AgentActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        val authority = "com.android.externalstorage.documents"
        val id = "primary:Documents/$directory"
        val tree = DocumentsContract.buildTreeDocumentUri(authority, id)
        val target = DocumentsContract.buildDocumentUri(authority, id)
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        test.runOnMainSync {
            host.startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                .putExtra(DocumentsContract.EXTRA_INITIAL_URI, target), 903)
        }
        while (ctx.checkUriPermission(tree, Process.myPid(), Process.myUid(), flags) != PackageManager.PERMISSION_GRANTED)
            delay(250)
        val files = AgentFiles(ctx, tree)
        suspend fun change(tool: DeviceTool, item: String, dest: String = "", query: String = "") =
            files.plan(ToolCall(tool, query, item, dest)).execute()
        change(DeviceTool.FOLDER_CREATE, "out")
        change(DeviceTool.FILE_WRITE, "one.txt", query = marker)
        check(files.read(ToolCall(DeviceTool.FILE_READ, item = "one.txt")).getString("text") == marker)
        check(runCatching { change(DeviceTool.FILE_WRITE, "one.txt", query = "collision") }.isFailure)
        change(DeviceTool.FILE_COPY, "one.txt", "out")
        change(DeviceTool.FILE_RENAME, "one.txt", "two.txt")
        change(DeviceTool.FILE_MOVE, "two.txt", "out")
        check(files.search(ToolCall(DeviceTool.FILE_SEARCH, ".txt")).getJSONArray("items").length() == 2)
        check(files.read(ToolCall(DeviceTool.FILE_READ, item = "out/two.txt")).getString("text") == marker)
        change(DeviceTool.FILE_DELETE, "out/one.txt")
        check(files.search(ToolCall(DeviceTool.FILE_SEARCH, ".txt")).getJSONArray("items").length() == 1)
        change(DeviceTool.FILE_WRITE, "three.txt", query = marker)
        check(change(DeviceTool.FILE_ORGANIZE, "type").getInt("changed") == 1)
        check(files.read(ToolCall(DeviceTool.FILE_READ, item = "Documents/three.txt")).getString("text") == marker)
        return "OK. Selected tree search, read, create, copy, rename, move, delete, organization and collision rejection."
    }
}
