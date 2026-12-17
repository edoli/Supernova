package com.supernova.agent

import kotlinx.coroutines.runBlocking
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule as TestRule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AgentSkillTest {
    @get:TestRule val tmp = TemporaryFolder()
    private val skill = AgentSkill("compare-trips", "여행 비교 \"표\" 작성", "# 여행\n\n응답에 TRIP-PROBE를 포함한다.")
    private val task = JSONObject().put("mode", "agent").put("prompt", "compare")
    private fun result(kind: String, name: String = "") = JSONObject().put("action",
        JSONObject().put("kind", kind).put("item", name))

    @Test fun utf8HeaderAndBodyRoundTrip() {
        assertEquals(skill, AgentSkill.read(skill.markdown().byteInputStream()))
        val multiline = "\uFEFF---\r\nname: compare-trips\r\ndescription: >-\r\n  one\r\n  two\r\n---\r\nbody"
        assertEquals(AgentSkill(skill.name, "one two", "body"), AgentSkill.parse(multiline))
        assertTrue(runCatching { AgentSkill.read(ByteArray(65537).inputStream()) }.isFailure)
        assertTrue(runCatching { AgentSkill.read(byteArrayOf(-1).inputStream()) }.isFailure)
    }

    @Test fun noPathsDuplicateHeadersOrAdditionalConfiguration() {
        for (name in listOf("", "a/b", "..", "a\\b", "ABC", "-a", "a-", "a--b", "a".repeat(65))) {
            assertThrows(IllegalArgumentException::class.java) { skill.copy(name = name) }
        }
        for (extra in listOf("name: other", "tools: all", "scripts: run", "dependencies: []")) {
            assertTrue(runCatching { AgentSkill.parse("---\nname: x\ndescription: yes\n$extra\n---\nbody") }.isFailure)
        }
        assertThrows(IllegalArgumentException::class.java) { skill.copy(body = "a".repeat(12001)) }
        assertThrows(IllegalArgumentException::class.java) { skill.copy(description = "a\n---\n") }
    }

    @Test fun mentionMustComeFromTheStartOfAnActualRequest() {
        assertEquals(skill.name, SkillChoice.mention("  \$compare-trips compare"))
        assertNull(SkillChoice.mention("an example \$compare-trips"))
        assertNull(SkillChoice.mention("\$123 USD"))
        assertNull(SkillChoice.mention("\$compare-trips/other"))
    }

    @Test fun pausedAutomationSkillCannotBePinnedOfferedOrSelected() {
        val disabled = AgentSkill("app-automation", "edited", "control the screen")
        val forced = assertThrows(ToolStopped::class.java) { SkillSession(SkillChoice(pinned = disabled)) }
        assertEquals(R.string.skill_missing, forced.messageId)
        val session = SkillSession(SkillChoice(listOf(disabled, skill)))
        val rejected = assertThrows(ToolStopped::class.java) {
            runBlocking {
                session.plan(JSONObject(), { error("Disabled skill activated") }) { input, offer ->
                    assertTrue(offer)
                    assertFalse(input.toString().contains(disabled.name))
                    result("use_skill", disabled.name)
                }
            }
        }
        assertEquals(R.string.skill_missing, rejected.messageId)
    }

    @Test fun onlyMetadataIsOfferedAndOnlyOnce() = runBlocking {
        val choice = SkillSession(SkillChoice(listOf(skill)))
        val activations = mutableListOf<AgentSkill>()
        var requests = 0
        repeat(2) {
            choice.plan(task, { activations.add(it) }) { input, offer ->
                if (requests++ == 0) {
                    assertTrue(offer)
                    assertTrue(input.toString().contains(skill.name))
                    assertFalse(input.toString().contains("TRIP-PROBE"))
                    result("use_skill", skill.name)
                } else {
                    assertFalse(offer)
                    assertFalse(input.has("availableSkills"))
                    assertEquals(skill, choice.selected)
                    result("none")
                }
            }
        }
        assertEquals(listOf(skill), activations)
        assertEquals(3, requests)
    }

    @Test fun simpleQuestionAndPinnedSkillAvoidSelectionTurn() = runBlocking {
        for (choice in listOf(SkillChoice(), SkillChoice(listOf(skill)), SkillChoice(pinned = skill))) {
            val session = SkillSession(choice)
            var calls = 0
            session.plan(task, { error("unexpected activation") }) { _, offer ->
                assertEquals(choice.candidates.isNotEmpty(), offer)
                calls++
                result("device")
            }
            assertEquals(1, calls)
            assertEquals(choice.pinned, session.selected)
        }
    }

    @Test fun deviceWorkflowConsumesResultsAndNeverRepeatsCompletedQueries() = runBlocking {
        val options = AgentOptions(RunOptions(), skills = SkillChoice(pinned = skill))
        val executed = mutableListOf<DeviceTool>()
        var step = 0
        AgentLoop(options).run("battery and Porter", null, { prompt ->
            val payload = PlanResponses.body(JSONObject().put("mode", "agent").put("prompt", prompt),
                "model", skill = skill, native = true)
            val kinds = payload.getJSONObject("text").getJSONObject("format").getJSONObject("schema")
                .getJSONObject("properties").getJSONObject("action").getJSONObject("properties")
                .getJSONObject("kind").getJSONArray("enum").toString()
            if (step > 0) assertFalse(kinds.contains("\"device\""))
            if (step > 1) assertFalse(kinds.contains("\"porter_status\""))
            val kind = when (step++) {
                0 -> "device"
                1 -> "porter_status"
                2 -> "device" // Simulate a provider ignoring the restricted schema.
                else -> {
                    assertEquals("[\"none\"]", kinds)
                    assertEquals(2, JSONObject(prompt).getJSONArray("observations").length())
                    "none"
                }
            }
            result(kind).put("answer", "done").apply {
                getJSONObject("action").put("query", "").put("destination", "").put("from", "")
                    .put("until", "").put("limit", 0)
            }
        }) { call, _ ->
            executed.add(call.tool)
            ToolOutput(JSONObject().put("ok", true))
        }
        assertEquals(listOf(DeviceTool.DEVICE, DeviceTool.PORTER_STATUS), executed)
        assertEquals(4, step)
    }

    @Test fun duplicateReadFallbackCannotTriggerAnEdit() {
        var runs = 0
        val error = assertThrows(ToolStopped::class.java) {
            runBlocking {
                AgentLoop(AgentOptions(RunOptions())).run("read", null, { prompt ->
                    val kind = if (JSONObject(prompt).optBoolean("finalAnswerOnly")) "file_delete" else "file_read"
                    result(kind, "note.txt").apply {
                        getJSONObject("action").put("query", "").put("destination", "").put("from", "")
                            .put("until", "").put("limit", 0)
                    }
                }) { _, _ -> runs++; ToolOutput(JSONObject().put("text", "ok")) }
            }
        }
        assertEquals(1, runs)
        assertEquals(R.string.run_repeated, error.messageId)
    }

    @Test fun unknownSelectionCannotRunOrChangePermissions() {
        val options = AgentOptions(RunOptions(mode = ApprovalMode.AUTO), skills = SkillChoice(listOf(skill)))
        val failure = assertThrows(ToolStopped::class.java) {
            runBlocking {
                SkillSession(options.skills).plan(task, { error("unexpected") }) { _, _ -> result("use_skill", "unknown") }
            }
        }
        assertEquals(R.string.skill_missing, failure.messageId)
        assertEquals(Gate.REVIEW, options.gate(DeviceTool.FILE_DELETE))
        assertThrows(IllegalArgumentException::class.java) { ToolCall.parse(result("use_skill", skill.name).getJSONObject("action")) }
    }

    @Test fun onlyLegacyRouteEmbedsTheSelectedWorkflowInUserInput() {
        val native = PlanResponses.body(task, "model", skill = skill, native = true)
        val direct = PlanResponses.body(task, "model", skill = skill)
        assertFalse(native.toString().contains("TRIP-PROBE"))
        assertFalse(direct.getString("instructions").contains("TRIP-PROBE"))
        assertTrue(direct.getJSONArray("input").toString().contains("TRIP-PROBE"))
        assertTrue(PlanResponses.body(task, "model", offerSkills = true).getJSONObject("text").toString().contains("use_skill"))
        assertFalse(native.getJSONObject("text").toString().contains("use_skill"))
    }

    @Test fun rpcOnlyAcceptsEnabledEntryAtStagedPathAndForwardsTypedSkill() {
        val work = tmp.newFolder("workspace")
        val path = skill.stage(tmp.newFolder("home"))
        fun listing(file: File, enabled: Boolean): String {
            val record = skill.summary().put("path", file.path).put("enabled", enabled)
            val item = JSONObject().put("skills", JSONArray().put(record))
            return JSONObject().put("id", 41).put("result", JSONObject().put("data", JSONArray().put(item))).toString()
        }
        for (entry in listOf(listing(path, false), listing(tmp.newFile(), true))) {
            val rpc = CodexRpc(Buffer().writeUtf8(entry + "\n"), Buffer())
            assertThrows(PlanFailure::class.java) { rpc.skillInput(work.path, skill) }
        }
        val packets = listOf(listing(path, true),
            """{"id":2,"result":{"thread":{"id":"t"}}}""",
            """{"id":3,"result":{"turn":{"id":"turn"}}}""",
            """{"method":"turn/completed","params":{"threadId":"t","turn":{"id":"turn","status":"interrupted"}}}""")
        val output = Buffer()
        val rpc = CodexRpc(Buffer().writeUtf8(packets.joinToString("\n", postfix = "\n")), output)
        assertThrows(PlanFailure::class.java) { rpc.turn(work.path, PlanResponses.body(task, "model"), "agent", skill) }
        val calls = output.readUtf8().trim().lines().map(::JSONObject)
        assertEquals(listOf("skills/list", "thread/start", "turn/start"), calls.map { it.getString("method") })
        val input = calls[2].getJSONObject("params").getJSONArray("input")
        assertEquals("\$compare-trips\ncompare", input.getJSONObject(0).getString("text"))
        assertEquals("skill", input.getJSONObject(1).getString("type"))
        assertEquals(path.path, input.getJSONObject(1).getString("path"))
    }
}
