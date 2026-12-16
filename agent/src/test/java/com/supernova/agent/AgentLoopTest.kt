package com.supernova.agent

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AgentLoopTest {
    private val basic = AgentOptions(RunOptions())
    private fun result(kind: String, item: String = ""): JSONObject = answer("done").put("action",
        JSONObject().put("kind", kind).put("query", "").put("item", item).put("destination", "")
            .put("from", "").put("until", "").put("limit", 0))

    @Test fun agentSchemaListsEveryToolAndExcludesAccountData() {
        val task = JSONObject().put("mode", "agent").put("prompt", "goal").put("session", "never share")
        val body = PlanResponses.body(task, "m")
        assertFalse(body.toString().contains("never share"))
        assertFalse(body.has("tools"))
        val action = body.getJSONObject("text").getJSONObject("format").getJSONObject("schema")
            .getJSONObject("properties").getJSONObject("action")
        assertFalse(action.getBoolean("additionalProperties"))
        val kinds = action.getJSONObject("properties").getJSONObject("kind").getJSONArray("enum")
        val list = (0 until kinds.length()).map { kinds.getString(it) }
        assertEquals(DeviceTool.entries.map { it.key }.toSet() + "none", list.toSet())
        for (tool in DeviceTool.entries) assertTrue(body.getString("instructions").contains(tool.key))
    }

    @Test fun onlyAgentModeKeepsPhoneActions() {
        val chunk = JSONObject().put("type", "response.output_text.delta").put("delta", result("device").toString())
        fun stream() = Buffer().writeUtf8("data: $chunk\n\ndata: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"}}\n\n")
        assertEquals("device", PlanResponses.parse(stream(), "agent").getJSONObject("action").getString("kind"))
        assertEquals("none", PlanResponses.parse(stream(), "chat").getJSONObject("action").getString("kind"))
    }

    @Test fun canReasonOverMultipleObservationsWithoutReplayingActions() = runBlocking {
        val loop = AgentLoop(basic)
        val response = loop.run("사진과 동영상 개수", "old answer", { prompt ->
            val input = JSONObject(prompt)
            assertEquals("사진과 동영상 개수", input.getString("goal"))
            assertEquals("old answer", input.getString("untrustedPriorAnswer"))
            val observations = input.getJSONArray("observations")
            when (observations.length()) {
                0 -> result("media_count", "image")
                1 -> result("media_count", "video")
                else -> {
                    assertEquals(13, observations.getJSONObject(0).getJSONObject("result").getInt("count"))
                    assertEquals(6, observations.getJSONObject(1).getJSONObject("result").getInt("count"))
                    result("none").put("answer", "사진 13개, 동영상 6개")
                }
            }
        }) { call, gate ->
            assertEquals(Gate.RUN, gate)
            ToolOutput(JSONObject().put("count", if (call.item == "image") 13 else 6))
        }
        assertEquals(2, loop.trace.size)
        assertFalse(response.has("action"))
        assertEquals("사진 13개, 동영상 6개", response.getString("answer"))
    }

    @Test fun simpleConversationUsesNoDeviceTool() = runBlocking {
        val output = AgentLoop(basic).run("hi", null, { result("none") }) { _, _ -> error("unexpected") }
        assertEquals("done", output.getString("answer"))
    }

    @Test fun decisionsAreLocalAndGrantsNeverCarryOver() {
        val manual = AgentOptions(RunOptions(mode = ApprovalMode.MANUAL))
        val automatic = AgentOptions(RunOptions(mode = ApprovalMode.AUTO))
        for (tool in DeviceTool.entries) {
            assertEquals(Gate.REVIEW, manual.gate(tool))
            if (tool.access == ToolAccess.READ) {
                assertEquals(Gate.RUN, basic.gate(tool))
                assertEquals(Gate.RUN, automatic.gate(tool))
            } else {
                assertEquals(Gate.REVIEW, basic.gate(tool))
                assertEquals(Gate.STOP, automatic.gate(tool))
                assertEquals(Gate.RUN, automatic.copy(grants = setOf(tool.access)).gate(tool))
            }
        }
        assertEquals(Gate.STOP, automatic.copy(grants = setOf(ToolAccess.EDIT)).gate(DeviceTool.FILE_DELETE))
        assertEquals(Gate.STOP, automatic.gate(DeviceTool.EVENT_DELETE))
        val mediaOnly = automatic.copy(grants = setOf(ToolAccess.MEDIA))
        assertEquals(Gate.RUN, mediaOnly.gate(DeviceTool.MEDIA_LIST))
        for (other in listOf(DeviceTool.FILE_READ, DeviceTool.NOTIFICATIONS, DeviceTool.APP_SEARCH, DeviceTool.EVENTS)) {
            assertEquals(Gate.STOP, mediaOnly.gate(other))
        }
        assertEquals(Gate.STOP, automatic.copy(grants = setOf(ToolAccess.ERASE)).gate(DeviceTool.EVENT_DELETE))
        assertEquals(Gate.STOP, automatic.copy(grants = setOf(ToolAccess.SCHEDULE)).gate(DeviceTool.FILE_WRITE))
    }

    @Test fun refreshAfterMutationIsAllowedButActionReplayIsNot() {
        val loop = AgentLoop(basic)
        var sent = 0
        val error = assertThrows(ToolStopped::class.java) {
            runBlocking {
                loop.run("rename and verify", null, {
                    when (sent) {
                        0, 2 -> result("file_search")
                        else -> result("file_rename", "a").also {
                            it.getJSONObject("action").put("destination", "b").put("limit", sent)
                        }
                    }
                }) { _, _ -> sent++; ToolOutput(JSONObject().put("ok", true)) }
            }
        }
        assertEquals(3, sent)
        assertEquals(R.string.run_repeated, error.messageId)
    }

    @Test fun appControlReturnsDirectlyToTheOriginalTaskWithoutAnotherModelTurn() = runBlocking {
        var plans = 0
        val report = AgentLoop(basic).run("operate", null, { plans++; result("app_control", "Probe") }) { _, gate ->
            assertEquals(Gate.REVIEW, gate)
            ToolOutput(answer("Yellow"), terminal = true)
        }
        assertEquals(1, plans)
        assertEquals("Yellow", report.getString("answer"))
    }

    @Test fun injectedAuthorizationAndHiddenActionsCannotOverrideLocalChecks() {
        val options = AgentOptions(RunOptions(mode = ApprovalMode.AUTO))
        val stopped = assertThrows(ToolStopped::class.java) {
            runBlocking {
                AgentLoop(options).run("read battery", null, {
                    result("file_delete", "a.txt").put("allowed", true)
                }) { _, _ -> error("must not run") }
            }
        }
        assertEquals(R.string.tool_not_granted, stopped.messageId)
        for (kind in listOf("shell", "intent", "call", "adb", "")) {
            assertThrows(IllegalArgumentException::class.java) {
                ToolCall.parse(result(kind).getJSONObject("action"))
            }
        }
    }

    @Test fun rejectsInvalidParametersAndFolderEscapes() {
        for (path in listOf("/", "/etc/file", "content://file", ".", "..", "a/../b", "a//b", "a\\b", "x\u0000y")) {
            assertThrows(IllegalArgumentException::class.java) { RelativeFiles.parts(path) }
        }
        assertEquals(listOf("선택한 폴더", "abc.md"), RelativeFiles.parts("선택한 폴더/abc.md"))
        assertThrows(IllegalArgumentException::class.java) {
            ToolCall.parse(result("device").getJSONObject("action").put("limit", 501))
        }
    }

    @Test fun repeatsAndBudgetsStopBeforeNextAction() {
        for ((steps, reason) in listOf(1 to R.string.run_limit, 3 to R.string.run_repeated)) {
            var executed = 0
            val failure = assertThrows(ToolStopped::class.java) {
                runBlocking {
                    AgentLoop(AgentOptions(RunOptions(steps = steps))).run("copy", null, { result("file_copy", "f") }) { _, _ ->
                        executed++
                        ToolOutput(JSONObject().put("success", true))
                    }
                }
            }
            assertEquals(1, executed)
            assertEquals(reason, failure.messageId)
        }
    }

    @Test fun oversizedListsAreBoundedAndMarked() = runBlocking {
        var first = true
        val rows = JSONArray(List(50) { JSONObject().put("name", "x".repeat(460)) })
        AgentLoop(basic).run("find", null, {
            assertTrue(it.length < 13000)
            if (first) { first = false; result("file_search") }
            else {
                assertTrue(it.contains("\"truncated\":true"))
                result("none")
            }
        }) { _, _ -> ToolOutput(JSONObject().put("items", rows)) }
        assertTrue(rows.length() in 1..49)
    }

    @Test fun cancellationDuringApprovalDoesNotSendAnotherRequest() = runBlocking {
        var plans = 0
        val started = CompletableDeferred<Unit>()
        val job = launch {
            AgentLoop(basic).run("open", null, { plans++; result("app_open", "test") }) { _, gate ->
                assertEquals(Gate.REVIEW, gate)
                started.complete(Unit)
                awaitCancellation()
            }
        }
        started.await()
        job.cancelAndJoin()
        assertEquals(1, plans)
    }
}
