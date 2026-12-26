package com.supernova.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Proxy

class PorterActionTest {
    private val stop = ToolCall(DeviceTool.PORTER_FORCE_STOP, item = "org.example.player")
    private val change = ToolCall(DeviceTool.PORTER_SET_SETTING, item = "screen_off_timeout", query = "30000")
    private val app = Launchable("Player", stop.item, "Main")

    private fun server(answer: (String, List<Any?>) -> Any?): IPorterSession {
        val type = IPorterSession::class.java
        return Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args ->
            answer(method.name, args.orEmpty().toList())
        } as IPorterSession
    }

    @Test fun onlySpecificToolsAndValuesAreOffered() {
        val exposed = DeviceTool.availableTools.map { it.key }
        assertTrue(exposed.containsAll(listOf("porter_diagnostics", "porter_running_apps",
            "porter_get_setting", "porter_set_setting", "porter_force_stop")))
        assertEquals(listOf("porter_shell"), exposed.filter { it.contains("shell") || it.contains("exec") })
        for (mode in ApprovalMode.entries) {
            val options = AgentOptions(RunOptions(mode))
            assertEquals(Gate.REVIEW, options.gate(stop.tool))
            assertEquals(Gate.REVIEW, options.gate(change.tool))
        }
        for (call in listOf(change.copy(item = "unknown"), change.copy(query = "0"), change.copy(query = "+30000"),
            change.copy(query = "30000 extra"), change.copy(query = "3000000"), change.copy(destination = "other"),
            change.copy(item = "screen_brightness_mode", query = "2"), stop.copy(from = "2026-01-01"),
            ToolCall(DeviceTool.PORTER_DIAGNOSTICS, item = "other"), ToolCall(DeviceTool.PORTER_GET_SETTING, item = ""),
            ToolCall(DeviceTool.PORTER_RUNNING_APPS, limit = 51), ToolCall(DeviceTool.PORTER_START))) {
            assertThrows(ToolStopped::class.java) { PorterAction(call) }
        }
        assertTrue(DisplaySetting.BRIGHTNESS.accepts(255))
        assertFalse(DisplaySetting.BRIGHTNESS.accepts(256))
        assertFalse(DisplaySetting.BRIGHTNESS.accepts(0))
        assertFalse(DisplaySetting.ROTATION.accepts(-1))
    }

    @Test fun forceStopRequiresAnExactSearchResultInThisTurn() {
        val directory = AppDirectory(listOf(app), "Stop Player")
        assertNull(directory.searchResult(stop.item))
        directory.lookup(ToolCall(DeviceTool.APP_SEARCH, query = "Player"))
        assertNull(directory.searchResult("Player"))
        assertNull(directory.searchResult("org.example"))
        assertEquals(app, directory.searchResult(stop.item))
        assertNull(AppDirectory(listOf(app), "Player").searchResult(stop.item))
    }

    @Test fun noCommandsRunOnInvalidOrChangedTargets() {
        val commands = PorterCommands { error("No process should start") }
        for (pkg in listOf("", "-all", "org.example app", "org.example\nplayer", "org.a;extra", "org.example/Activity")) {
            assertThrows(IllegalArgumentException::class.java) { commands.forceStop(pkg, 10101) { 10101 } }
        }
        for (uid in listOf(-1, 1000, 10102, 110101)) {
            assertThrows(IllegalArgumentException::class.java) { commands.forceStop(stop.item, 10101) { uid } }
        }
        assertThrows(IllegalArgumentException::class.java) { commands.forceStop(stop.item, -1) { -1 } }
        assertThrows(IllegalArgumentException::class.java) { commands.update(DisplaySetting.TIMEOUT, 30000, 0) }
    }

    @Test fun approvalBindsTheCheckedPackageAndUid() = runBlocking {
        var approved = false
        val backend = server { name, args ->
            when (name) {
                "stoppableAppUid" -> { assertEquals(listOf(stop.item), args); 10101 }
                "stopUserApp" -> { assertTrue(approved); assertEquals(listOf(stop.item, 10101), args); true }
                else -> error(name)
            }
        }
        val output = PorterAction(stop).execute(backend, app, { _, _, _ -> error("setting") }) {
            assertEquals(app, it)
            approved = true
        }
        assertTrue(output.getBoolean("stopped"))
        val commands = PorterCommands {
            assertEquals(listOf("/system/bin/cmd", "activity", "force-stop", "--user", "0", stop.item), it)
            ""
        }
        commands.forceStop(stop.item, 10101) { 10101 }
    }

    @Test fun cancelledOrProtectedOperationsNeverReachTheMutation() {
        val backend = server { name, _ -> when (name) {
            "readDisplaySetting" -> 15000
            "stoppableAppUid" -> 10101
            else -> error("Unexpected write")
        } }
        for (call in listOf(change, stop)) {
            assertThrows(CancellationException::class.java) {
                runBlocking {
                    PorterAction(call).execute(backend, app,
                        { _, _, _ -> throw CancellationException() }, { throw CancellationException() })
                }
            }
        }
        val blocked = server { name, _ -> assertEquals("stoppableAppUid", name); -1 }
        assertThrows(ToolStopped::class.java) {
            runBlocking { PorterAction(stop).execute(blocked, app, { _, _, _ -> error("change") }, { error("stop") }) }
        }
    }

    @Test fun screenChangeChecksTheOldValueAndVerifiesTheNewOne() = runBlocking {
        var approved = false
        val calls = mutableListOf<List<String>>()
        var current = 15000
        val backend = PorterCommands { args ->
            calls += args
            assertEquals(listOf("/system/bin/cmd", "settings", "--user", "0"), args.take(4))
            assertEquals(listOf("system", "screen_off_timeout"), args.slice(5..6))
            if (args[4] == "put") {
                assertTrue(approved)
                current = args.last().toInt()
                ""
            } else current.toString()
        }
        val proxy = server { name, args ->
            when (name) {
                "readDisplaySetting" -> backend.get(DisplaySetting.TIMEOUT)
                "updateDisplaySetting" -> backend.update(DisplaySetting.TIMEOUT, args[1] as Int, args[2] as Int)
                else -> error(name)
            }
        }
        val out = PorterAction(change).execute(proxy, null, { setting, before, after ->
            assertEquals(DisplaySetting.TIMEOUT, setting)
            assertEquals(15000, before)
            assertEquals(30000, after)
            approved = true
        }, { error("stop") })
        assertTrue(out.getBoolean("changed"))
        assertEquals(30000, out.getInt("value"))
        assertEquals(listOf("get", "get", "put", "get"), calls.map { it[4] })
        val unchanged = PorterAction(change).execute(proxy, null, { _, _, _ -> error("no change") }, { error("stop") })
        assertFalse(unchanged.getBoolean("changed"))
        assertThrows(IllegalStateException::class.java) { backend.update(DisplaySetting.TIMEOUT, 15000, 60000) }
        assertEquals(1, calls.count { it[4] == "put" })
    }

    @Test fun failedVerificationIsNeverReportedAsSuccess() {
        val proxy = server { name, _ -> when (name) {
            "readDisplaySetting", "updateDisplaySetting" -> 15000
            "stoppableAppUid" -> 10101
            "stopUserApp" -> false
            else -> error(name)
        } }
        for (call in listOf(change, stop)) {
            assertThrows(ToolStopped::class.java) {
                runBlocking { PorterAction(call).execute(proxy, app, { _, _, _ -> }, {}) }
            }
        }
    }

    @Test fun onlyApprovedMeasurementsLeaveTheServer() {
        val battery = PorterCommands {
            assertEquals(listOf("/system/bin/dumpsys", "-t", "4", "battery"), it)
            "  USB powered: true\n  level: 81\n  serial: private\n  health: private\n  temperature: 294"
        }.battery()
        assertEquals(81, battery.getInt("level"))
        assertTrue(battery.getBoolean("USB powered"))
        assertFalse(battery.toString().contains("private"))
        val memory = PorterCommands.memory("MemTotal: 1111 kB\nMemAvailable: 444 kB\nUnknown: 333 kB")
        assertEquals(444, memory.getInt("MemAvailable"))
        assertFalse(memory.has("Unknown"))
        assertThrows(IllegalStateException::class.java) { PorterCommands { "no output" }.battery() }
    }

    @Test fun runningAppsAreSortedAndCachedEntriesAreDistinct() {
        val apps = mapOf("org.example.cached" to 400, "org.example.active" to 100)
        val output = PorterCommands.appReport(apps, 1)
        assertEquals(2, output.getInt("count"))
        assertTrue(output.getBoolean("truncated"))
        assertEquals("org.example.active", output.getJSONArray("items").getJSONObject(0).getString("package"))
        val both = PorterCommands.appReport(apps, 2).getJSONArray("items")
        assertFalse(both.getJSONObject(0).getBoolean("cached"))
        assertTrue(both.getJSONObject(1).getBoolean("cached"))
    }
}
