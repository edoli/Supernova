package com.supernova.agent

import org.junit.Assert.*
import org.junit.Rule as JunitRule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SharedDiskTest {
    @get:JunitRule val temp = TemporaryFolder()
    private val root get() = temp.root.canonicalFile
    private val disk get() = SharedDisk(mapOf("" to root))
    private fun create(name: String, value: String) = root.resolve(name).apply {
        parentFile.mkdirs()
        writeText(value)
    }
    private fun change(kind: String, item: String, dest: String = "", text: String = ""): Int {
        val plan = disk.preview(kind, item, dest, text)
        return disk.apply(kind, item, dest, text, plan.getString("fingerprint")).getInt("changed")
    }

    @Test fun livePorterTakesPriorityWithOrWithoutSpecialAccess() {
        assertEquals(StorageRoute.PORTER, storageRoute(true, false))
        assertEquals(StorageRoute.PORTER, storageRoute(true, true))
        assertEquals(StorageRoute.ALL, storageRoute(false, true))
        assertEquals(StorageRoute.PICK, storageRoute(false, false))
    }

    @Test fun porterStatusRequiresNoPreviousFileOperation() {
        for (route in StorageRoute.entries) {
            val status = org.json.JSONObject().put("fileAccess", route.name)
            for (tool in listOf(DeviceTool.PORTER_STATUS, DeviceTool.PORTER_START, DeviceTool.PORTER_STOP))
                assertNull(tool.receiptStorage(status))
            for (tool in listOf(DeviceTool.FILE_READ, DeviceTool.FILE_WRITE, DeviceTool.FILE_DELETE))
                assertEquals(route, tool.receiptStorage(status))
        }
    }

    @Test fun onlySharedUserPathsAreAccepted() {
        for (path in listOf("../escape", "/sdcard/X", "a/../b", "content://test", "file:///etc",
            "Android/data/pkg/x", "android/OBB/a", "Android", "Android/media", "a\\b", "@unknown/t")) {
            assertTrue(path, runCatching { disk.preview("file_write", path, "", "test") }.isFailure)
        }
        assertTrue(runCatching { disk.preview("file_organize", "type", "", "") }.isFailure)
        assertTrue(runCatching { disk.preview("command", "test", "", "test") }.isFailure)
        create("Android/data/x.txt", "hidden")
        create("Android/media/x.txt", "visible")
        val files = disk.search("", "x.txt", "", 50).getJSONArray("items")
        assertEquals(1, files.length())
        assertEquals("Android/media/x.txt", files.getJSONObject(0).getString("path"))
    }

    @Test fun searchKeepsOnlyTopMatchesAndMarksClipping() {
        create("folder/two.txt", "22")
        create("folder/deeper/one.txt", "1")
        create("folder/three.txt", "333")
        val r = disk.search("", ".TXT", "largest", 2)
        assertTrue(r.getBoolean("truncated"))
        assertTrue(r.getBoolean("scanComplete"))
        val items = r.getJSONArray("items")
        assertEquals(2, items.length())
        assertEquals("folder/three.txt", items.getJSONObject(0).getString("path"))
        assertEquals("folder/two.txt", items.getJSONObject(1).getString("path"))
        assertEquals(2, disk.search("folder", ".txt", "children", 10).getJSONArray("items").length())
        assertTrue(runCatching { disk.search("", "", "largest", 51) }.isFailure)
    }

    @Test fun stalePlanCannotDeleteChangedFileOrBeUsedForAnotherOperation() {
        val f = create("data.txt", "abc")
        val token = disk.preview("file_delete", f.name, "", "").getString("fingerprint")
        assertTrue(disk.apply("file_rename", f.name, "other.txt", "", token).getBoolean("stale"))
        f.writeText("changed")
        assertTrue(disk.apply("file_delete", f.name, "", "", token).getBoolean("stale"))
        assertEquals("changed", f.readText())
    }

    @Test fun createCopyMoveRenameOrganizeAndDeleteWithoutOverwriting() {
        change("folder_create", "Download")
        change("file_write", "hello.txt", text = "sample")
        change("file_copy", "hello.txt", "Download")
        assertTrue(runCatching { change("file_move", "hello.txt", "Download") }.isFailure)
        assertEquals("sample", disk.read("hello.txt").getString("text"))
        change("file_rename", "hello.txt", "other.txt")
        change("file_move", "other.txt", "Download")
        assertEquals(1, change("file_organize", "duplicates", "Download"))
        val matches = disk.search("Download/Duplicates", "", "", 2).getJSONArray("items")
        assertEquals(1, matches.length())
        change("file_delete", matches.getJSONObject(0).getString("path"))
        assertEquals(1, disk.search("Download", ".txt", "", 2).getJSONArray("items").length())
    }

    @Test fun cancelledCopyDoesNotLeavePartialFileOrRemoveOriginal() {
        val file = create("big.txt", "abc".repeat(200000))
        change("folder_create", "dest")
        val token = disk.preview("file_copy", file.name, "dest", "").getString("fingerprint")
        var checks = 0
        val cancellable = SharedDisk(mapOf("" to root)) { check(++checks < 4) }
        assertThrows(IllegalStateException::class.java) { cancellable.apply("file_copy", file.name, "dest", "", token) }
        assertTrue(file.exists())
        assertFalse(root.resolve("dest/big.txt").exists())
        val r = disk.read(file.name)
        assertTrue(r.getBoolean("truncated"))
        assertEquals(5000, r.getString("text").length)
    }
}
