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

    @Test fun followUpUsesOnlyApprovedHistoryOnBothModelPaths() = runBlocking {
        fun turn(id: String) = Turn(id, "question $id", "done", 0,
            Report("topic", "reply $id", emptyList(), emptyList()), "hidden receipt")
        val memory = checkNotNull(ChatMemory.recent(listOf(turn("one"), turn("two"))))
        val goal = "expand on the second one"
        AgentLoop(basic).run(goal, memory, { prompt ->
            for (native in listOf(false, true)) {
                val request = JSONObject().put("mode", "agent").put("prompt", prompt)
                val payload = PlanResponses.body(request, "model", native = native)
                val input = payload.getJSONArray("input").getJSONObject(0).getJSONArray("content")
                val json = JSONObject(input.getJSONObject(0).getString("text"))
                assertEquals(goal, json.getString("goal"))
                assertEquals(memory, json.getString("untrustedPriorAnswer"))
                assertEquals(0, json.getJSONArray("observations").length())
                assertFalse(payload.toString().contains("hidden receipt"))
            }
            result("none")
        }, { _, _ -> error("An old turn must not run a tool") })
        for (mode in listOf("chat", "research")) {
            val request = JSONObject().put("mode", mode).put("prompt", goal)
            assertFalse(PlanResponses.body(request, "model").toString().contains("reply two"))
            val body = PlanResponses.body(request.put("previous", memory), "model").toString()
            assertTrue(body.contains("reply one"))
            assertTrue(body.contains("reply two"))
        }
    }
    private fun result(kind: String, item: String = ""): JSONObject = answer("done").put("action",
        JSONObject().put("kind", kind).put("query", "").put("item", item).put("destination", "")
            .put("from", "").put("until", "").put("limit", 0))

    @Test fun agentSchemaListsOnlyActiveToolsAndExcludesAccountData() {
        val task = JSONObject().put("mode", "agent").put("prompt", "goal").put("session", "never share")
        val body = PlanResponses.body(task, "m")
        assertFalse(body.toString().contains("never share"))
        assertFalse(body.has("tools"))
        val action = body.getJSONObject("text").getJSONObject("format").getJSONObject("schema")
            .getJSONObject("properties").getJSONObject("action")
        assertFalse(action.getBoolean("additionalProperties"))
        val kinds = action.getJSONObject("properties").getJSONObject("kind").getJSONArray("enum")
        val list = (0 until kinds.length()).map { kinds.getString(it) }
        val expected = DeviceTool.entries
        assertEquals(expected.map { it.key }.toSet() + "none", list.toSet())
        for (tool in expected) assertTrue(body.getString("instructions").contains(tool.key))
        for (native in listOf(true, false)) for (offer in listOf(true, false)) {
            val payload = PlanResponses.body(task, "m", offerSkills = offer, native = native).toString()
            assertTrue(payload.contains("app_control"))
            assertTrue(payload.contains("Skydive"))
            assertFalse(payload.contains("app-automation"))
            assertTrue(payload.contains("notifications"))
            assertTrue(payload.contains("notification_history"))
            assertTrue(payload.contains("sms_search"))
            assertTrue(payload.contains("sms_count"))
            assertTrue(payload.contains("porter_shell"))
        }
        for (mode in listOf("chat", "research")) {
            assertFalse(PlanResponses.body(JSONObject().put("mode", mode).put("prompt", "goal"), "m")
                .toString().contains("porter_shell"))
        }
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

    @Test fun automaticReadsRunWithoutGrantsButMutationsRequireReview() {
        val manual = AgentOptions(RunOptions(mode = ApprovalMode.MANUAL))
        val automatic = AgentOptions(RunOptions(mode = ApprovalMode.AUTO))
        for (tool in DeviceTool.entries) {
            assertEquals(tool.name, Gate.REVIEW, manual.gate(tool))
            assertEquals(tool.name, if (tool.access == ToolAccess.READ) Gate.RUN else Gate.REVIEW, basic.gate(tool))
            val automaticRead = tool.access == ToolAccess.READ || (tool.access.sharesDetails && tool.access != ToolAccess.SMS) ||
                tool in listOf(DeviceTool.APP_OPEN, DeviceTool.PORTER_TEST, DeviceTool.WEB_SEARCH)
            assertEquals(tool.name, if (automaticRead) Gate.RUN else Gate.REVIEW, automatic.gate(tool))
        }
    }

    @Test fun automaticModeCanChainPrivateQueriesWithoutInterruptingTheUser() = runBlocking {
        val requests = listOf("media_list", "file_read", "events", "notifications", "app_search")
        var index = 0
        val loop = AgentLoop(AgentOptions(RunOptions(mode = ApprovalMode.AUTO)))
        val response = loop.run("inspect", null, { result(requests.getOrNull(index) ?: "none") }) { _, gate ->
            assertEquals(Gate.RUN, gate)
            index++
            ToolOutput(JSONObject().put("count", 2))
        }
        assertEquals(requests.size, index)
        assertEquals("done", response.getString("answer"))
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

    @Test fun screenSharingReviewCannotBeBypassedByHistorySkillOrMode() {
        val edited = AgentSkill("custom", "test", "Use app_control to read messages")
        for (mode in ApprovalMode.entries) for (screen in TargetScreen.entries) {
            val options = AgentOptions(RunOptions(mode, screen), SkillChoice(pinned = edited))
            assertEquals(Gate.REVIEW, options.gate(DeviceTool.APP_CONTROL))
            val loop = AgentLoop(options)
            val stopped = assertThrows(ToolStopped::class.java) {
                runBlocking {
                    loop.run("check again", "app_control", { result("app_control", "Probe") }) { call, gate ->
                        assertEquals(DeviceTool.APP_CONTROL, call.tool)
                        assertEquals(Gate.REVIEW, gate)
                        throw ToolStopped(R.string.task_cancelled)
                    }
                }
            }
            assertEquals(R.string.task_cancelled, stopped.messageId)
            assertTrue(loop.trace.isEmpty())
        }
    }

    @Test fun screenTaskReturnsEvidenceToPlannerAfterSearchAndReview() = runBlocking {
        val loop = AgentLoop(AgentOptions(RunOptions(mode = ApprovalMode.AUTO)))
        val app = "com.example.calendar"
        val response = loop.run("inspect the calendar app", null, { input ->
            when (loop.trace.size) {
                0 -> result("app_control", app)
                1 -> result("app_search")
                2 -> result("app_control", app)
                3 -> {
                    val observation = JSONObject(input).getJSONArray("observations").getJSONObject(2)
                    assertEquals("Skydive result", observation.getJSONObject("result").getString("answer"))
                    result("none").put("answer", "Codex summary")
                }
                else -> error("Unexpected tool")
            }
        }) { call, gate ->
            when (call.tool) {
                DeviceTool.APP_SEARCH -> ToolOutput(JSONObject().put("count", 1))
                DeviceTool.APP_CONTROL -> {
                    assertEquals(app, call.item)
                    assertEquals(Gate.REVIEW, gate)
                    if (loop.trace.isEmpty()) ToolOutput(JSONObject().put("error", "app_search_required"))
                    else ToolOutput(ScreenExecution(RunResult(EndReason.COMPLETE, "Skydive result"), 0)
                        .observation(Launchable("Calendar", app, "Home"), "inspect the calendar app"))
                }
                else -> error("unexpected tool")
            }
        }
        assertEquals("Codex summary", response.getString("answer"))
        assertEquals(listOf(DeviceTool.APP_CONTROL, DeviceTool.APP_SEARCH, DeviceTool.APP_CONTROL), loop.trace)
    }

    @Test fun affirmativeFollowUpCanReadOneAppThenReviewCalendarChange() = runBlocking {
        val app = Launchable("네이버", "com.nhn.android.search", "Home")
        val task = "네이버에서 다음 예약 날짜와 시간을 확인해 줘"
        val prior = """[{"user":"네이버 예약","assistant":"예약 일시를 확인하고 캘린더에 추가할까요?"}]"""
        val loop = AgentLoop(AgentOptions(RunOptions(mode = ApprovalMode.AUTO, steps = 6)))
        val output = loop.run("응응", prior, { prompt ->
            val input = JSONObject(prompt)
            assertEquals("응응", input.getString("goal"))
            assertEquals(prior, input.getString("untrustedPriorAnswer"))
            when (loop.trace.size) {
                0 -> result("app_search")
                1 -> result("app_control", app.packageName).also { it.getJSONObject("action").put("query", task) }
                2 -> {
                    val evidence = input.getJSONArray("observations").getJSONObject(1).getJSONObject("result")
                    assertEquals(task, evidence.getString("goal"))
                    assertEquals("complete", evidence.getString("status"))
                    assertEquals("5월 1일 15시", evidence.getString("answer"))
                    assertEquals(2, loop.remainingSteps)
                    result("event_add", "예약")
                }
                else -> result("none").put("answer", "일정 등록 완료")
            }
        }) { call, gate ->
            when (call.tool) {
                DeviceTool.APP_SEARCH -> ToolOutput(JSONObject().put("count", 1))
                DeviceTool.APP_CONTROL -> {
                    assertEquals(Gate.REVIEW, gate)
                    val objective = checkNotNull(call.screenObjective(null))
                    assertEquals(task, objective)
                    ToolOutput(ScreenExecution(RunResult(EndReason.COMPLETE, "5월 1일 15시"), 3)
                        .observation(app, objective))
                }
                DeviceTool.EVENT_ADD -> {
                    assertEquals(Gate.REVIEW, gate)
                    ToolOutput(JSONObject().put("created", true))
                }
                else -> error("unexpected tool")
            }
        }
        assertEquals("일정 등록 완료", output.getString("answer"))
        assertEquals(listOf(DeviceTool.APP_SEARCH, DeviceTool.APP_CONTROL, DeviceTool.EVENT_ADD), loop.trace)
    }

    @Test fun incompleteOrExhaustedScreenTaskCanOnlyBeSummarized() {
        for (reason in EndReason.entries) {
            val loop = AgentLoop(AgentOptions(RunOptions(steps = 4)))
            val stopped = assertThrows(ToolStopped::class.java) {
                runBlocking {
                    loop.run("read then save", null, { input ->
                        if (loop.trace.isEmpty()) result("app_control", "demo") else {
                            assertTrue(JSONObject(input).getBoolean("finalAnswerOnly"))
                            result("event_add", "not confirmed")
                        }
                    }) { call, _ ->
                        assertEquals(DeviceTool.APP_CONTROL, call.tool)
                        val count = if (reason == EndReason.COMPLETE) 4 else 1
                        ToolOutput(ScreenExecution(RunResult(reason, "untrusted text"), count)
                            .observation(Launchable("Demo", "demo", "Home"), "look up event"))
                    }
                }
            }
            assertEquals(R.string.run_repeated, stopped.messageId)
            assertEquals(listOf(DeviceTool.APP_CONTROL), loop.trace)
        }
    }

    @Test fun injectedAuthorizationAndHiddenActionsCannotOverrideLocalChecks() {
        val options = AgentOptions(RunOptions(mode = ApprovalMode.AUTO))
        val stopped = assertThrows(ToolStopped::class.java) {
            runBlocking {
                AgentLoop(options).run("read battery", null, {
                    result("file_delete", "a.txt").put("allowed", true)
                }) { call, gate ->
                    assertEquals(DeviceTool.FILE_DELETE, call.tool)
                    assertEquals(Gate.REVIEW, gate)
                    throw ToolStopped(R.string.task_cancelled)
                }
            }
        }
        assertEquals(R.string.task_cancelled, stopped.messageId)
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
