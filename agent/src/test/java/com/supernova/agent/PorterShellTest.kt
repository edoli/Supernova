package com.supernova.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

class PorterShellTest {
    private val call = ToolCall(DeviceTool.PORTER_SHELL, query = "printf 'ok'")
    private fun response(query: String?) = answer("ok").put("action", JSONObject()
        .put("kind", if (query == null) "none" else "porter_shell").put("query", query.orEmpty())
        .put("item", "").put("destination", "").put("from", "").put("until", "").put("limit", 0))

    @Test fun normalChatRequiresLocalApprovalInEveryMode() = runBlocking {
        for (mode in ApprovalMode.entries) {
            val events = mutableListOf<String>()
            val options = AgentOptions(RunOptions(mode))
            assertEquals(Gate.REVIEW, options.gate(call.tool))
            AgentLoop(options).run("Check shell output", null, { input ->
                val prior = JSONObject(input).getJSONArray("observations")
                when (prior.length()) {
                    0 -> response(call.query)
                    1 -> {
                        assertEquals(listOf("approve", "run", "share"), events)
                        val result = prior.getJSONObject(0).getJSONObject("result")
                        assertEquals("ok", result.getString("stdout"))
                        assertEquals(call.query, result.getString("command"))
                        response("printf 'second'")
                    }
                    else -> response(null)
                }
            }) { request, gate ->
                ToolOutput(ShellCommand.perform(request, gate, { events += "approve" }, {
                    events += "run"
                    assertEquals(request.query, it)
                    PorterShell.result("ok", "", 0, false)
                }, { events += "share" }))
            }
            assertEquals(listOf("approve", "run", "share", "approve", "run", "share"), events)
        }
    }

    @Test fun rejectingExecutionOrSharingEndsTheTurn() {
        for (cancelBefore in listOf(true, false)) {
            var plans = 0
            var runs = 0
            assertThrows(CancellationException::class.java) {
                runBlocking {
                    AgentLoop(AgentOptions(RunOptions(ApprovalMode.AUTO))).run("Shell", null, {
                        plans++
                        response(call.query)
                    }) { request, gate ->
                        ToolOutput(ShellCommand.perform(request, gate,
                            { if (cancelBefore) throw CancellationException() },
                            { runs++; PorterShell.result("private", "", 0, false) },
                            { throw CancellationException() }))
                    }
                }
            }
            assertEquals(1, plans)
            assertEquals(if (cancelBefore) 0 else 1, runs)
        }
    }

    @Test fun reviewCannotBeBypassedOrHiddenInAnotherField() {
        val rejected = listOf(call.copy(query = ""), call.copy(query = " \n"),
            call.copy(query = "ok\u0000no"), call.copy(query = "ok\rno"), call.copy(query = "a\u202Eb"),
            call.copy(query = "a\u200Bb"), call.copy(query = "x".repeat(2049)), call.copy(item = "extra"),
            call.copy(from = "2026-12-31"), call.copy(destination = "extra"),
            ToolCall(DeviceTool.PORTER_STATUS))
        for ((request, gate) in rejected.map { it to Gate.REVIEW } + listOf(call to Gate.RUN, call to Gate.STOP)) {
            assertThrows(ToolStopped::class.java) {
                runBlocking {
                    ShellCommand.perform(request, gate, { error("prompt") }, { error("run") }, { error("send") })
                }
            }
        }
        val long = "printf '" + "가".repeat(500) + "'\nprintf 'ok'"
        assertTrue(ShellCommand.valid(long))
        assertEquals(long, ToolCall.parse(response(long).getJSONObject("action")).query)
    }

    @Test fun oversizedAndNonprintingOutputIsBoundedBeforeReview() {
        val data = PorterShell.result("\u0000\u202E" + "\"".repeat(10000), "\t".repeat(8192), 3, false)
        assertTrue(data.getBoolean("sanitized"))
        assertTrue(data.getBoolean("truncated"))
        assertFalse(data.getString("stdout").contains('\u202E'))
        assertTrue(data.put("command", "\\".repeat(ShellCommand.MAX_LENGTH)).toString().length < 11500)
        assertEquals(3, data.getInt("exitCode"))
        assertFalse(data.has("timedOut"))
    }

    private fun runner(kill: (Int) -> Unit = {}): PorterShell {
        val bin = if (File("/system/bin/setsid").canExecute()) "/system/bin/" else "/usr/bin/"
        assumeTrue(File(bin + "setsid").canExecute() && File(bin + "sh").canExecute())
        return PorterShell(bin + "sh", bin + "setsid", kill)
    }

    @Test fun realShellHandlesPipesMultilineQuotesAndNonzeroExit() {
        val output = runner().run("printf 'alpha\\nbeta\\n' | grep beta\nprintf '오류' >&2\nexit 7") { true }
        assertEquals("beta\n", output.getString("stdout"))
        assertEquals("오류", output.getString("stderr"))
        assertEquals(7, output.getInt("exitCode"))
        assertFalse(output.getBoolean("truncated"))
    }

    @Test fun largeStreamsDoNotBlockEachOther() {
        val out = runner().run("head -c 100000 /dev/zero; head -c 100000 /dev/zero >&2") { true }
        assertTrue(out.getBoolean("truncated"))
        assertTrue(out.getBoolean("sanitized"))
        assertTrue(out.getString("stdout").isNotEmpty())
        assertTrue(out.getString("stderr").isNotEmpty())
        assertEquals(0, out.getInt("exitCode"))
    }

    @Test fun aQuietCommandCanFinishAfterMultipleCancellationChecks() {
        var checks = 0
        val output = runner().run("sleep 1; printf done") { checks++; true }
        assertTrue(checks > 2)
        assertEquals("done", output.getString("stdout"))
        assertEquals(0, output.getInt("exitCode"))
    }

    @Test fun cancellationStopsTheShell() {
        var group = 0
        val runner = runner { group = it }
        var allowed = true
        assertThrows(IllegalStateException::class.java) {
            runner.run("exec sleep 5") { allowed.also { allowed = false } }
        }
        assertTrue(group > 1)
        assertThrows(IllegalStateException::class.java) {
            runner.run("printf 'never'") { false }
        }
    }
}
