package com.supernova.agent

import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.UUID

class CodexRolloutTest {
    @get:Rule val tmp = TemporaryFolder()
    private val first = UUID.randomUUID().toString()
    private val second = UUID.randomUUID().toString()
    private fun transcript(root: File, id: String) =
        File(root, "sessions/2026/12/28/rollout-2026-12-28T23-00-00-$id.jsonl")

    private fun write(root: File, id: String, data: String) {
        transcript(root, id).apply { parentFile!!.mkdirs(); writeText(data) }
    }

    private fun agent(goal: String) = PlanResponses.body(JSONObject().put("mode", "agent")
        .put("prompt", JSONObject().put("goal", goal).put("untrustedPriorAnswer", "old context").toString()),
        "model", native = true)

    private fun result(id: String, request: Int, interrupted: Boolean = false) = listOf(
        """{"id":$request,"result":{"thread":{"id":"$id"}}}""",
        """{"id":3,"result":{"turn":{"id":"a"}}}""",
        """{"method":"item/completed","params":{"threadId":"$id","turnId":"a","item":{"type":"agentMessage","text":"{}"}}}""",
        """{"method":"turn/completed","params":{"threadId":"$id","turn":{"id":"a","status":"${if (interrupted) "interrupted" else "completed"}"}}}"""
    )

    private fun invoke(rollout: CodexRollout, packets: List<String>, goal: String): List<JSONObject> {
        val output = Buffer()
        val source = Buffer().writeUtf8(packets.joinToString("\n", postfix = "\n"))
        CodexRpc(source, output, rollout).turn("/work", agent(goal), "agent")
        return output.readUtf8().trim().lines().map(::JSONObject)
    }

    private fun List<JSONObject>.prompt() = JSONObject(last().getJSONObject("params")
        .getJSONArray("input").getJSONObject(0).getString("text"))

    @Test fun transfersOnlyCompletedExternalResponsesOnceIntoAnExistingThread() {
        val thread = ChatThread("codex:test", first, tmp.newFolder())
        write(thread.directory, first, "earlier")
        thread.pending = listOf(Turn("job", "weather", "done", 0L,
            Report("forecast", "Sunny day", emptyList(), emptyList()), "private receipt"))
        val resumed = CodexRollout(thread, tmp.newFolder())
        val context = invoke(resumed, result(first, 4), "follow up").prompt().getString("untrustedPriorAnswer")
        assertTrue(context.contains("Sunny day"))
        assertFalse(context.contains("old context"))
        assertFalse(context.contains("private receipt"))
        resumed.save()
        val next = CodexRollout(thread, tmp.newFolder())
        assertFalse(invoke(next, result(first, 4), "next step").prompt().has("untrustedPriorAnswer"))
    }

    @Test fun cleanHomeResumesOnlyTheCommittedRolloutWithoutDuplicatingChatMemory() {
        val scratch = tmp.newFolder()
        val thread = ChatThread("codex:test", null, scratch)
        val home = tmp.newFolder()
        val fresh = CodexRollout(thread, home)
        val start = invoke(fresh, result(first, 2), "first")
        assertEquals(listOf("thread/start", "turn/start"), start.map { it.getString("method") })
        assertFalse(start[0].getJSONObject("params").getBoolean("ephemeral"))
        assertEquals("old context", start.prompt().getString("untrustedPriorAnswer"))
        assertFalse(thread.updated)
        write(home, first, "one")
        write(home, second, "other")
        File(home, "auth.json").writeText("test credentials")
        assertEquals("started", fresh.save())
        assertEquals(first, thread.id)
        assertEquals(listOf(transcript(scratch, first)), scratch.walk().filter { it.isFile }.toList())

        val newHome = tmp.newFolder()
        val next = CodexRollout(thread, newHome)
        assertEquals("one", transcript(newHome, first).readText())
        val resume = invoke(next, result(first, 4), "follow up")
        assertEquals(listOf("thread/resume", "turn/start"), resume.map { it.getString("method") })
        val opts = resume[0].getJSONObject("params")
        assertEquals(first, opts.getString("threadId"))
        assertTrue(opts.getBoolean("excludeTurns"))
        assertEquals("never", opts.getString("approvalPolicy"))
        assertEquals("read-only", opts.getString("sandbox"))
        assertEquals(agent("follow up").getString("instructions"), opts.getString("baseInstructions"))
        assertFalse(resume.prompt().has("untrustedPriorAnswer"))
        assertEquals("follow up", resume.prompt().getString("goal"))
        transcript(newHome, first).appendText(" two")
        assertEquals("resumed", next.save())
        assertEquals("one two", transcript(scratch, first).readText())
    }

    @Test fun missingHistoryStartsCleanWithFallbackAndOnlyOneTurn() {
        for (onDisk in listOf(true, false)) {
            val scratch = tmp.newFolder()
            val home = tmp.newFolder()
            val thread = ChatThread("codex:test", first, scratch)
            if (onDisk) write(scratch, first, "old")
            val rollout = CodexRollout(thread, home)
            val missing = """{"id":4,"error":{"code":-32600,"message":"no rollout found for thread id $first"}}"""
            val packets = if (onDisk) listOf(missing) else emptyList()
            val calls = invoke(rollout, packets + result(second, 2), "follow up")
            assertEquals(1, calls.count { it.getString("method") == "turn/start" })
            assertEquals("old context", calls.prompt().getString("untrustedPriorAnswer"))
            write(home, second, "new")
            assertEquals("history fallback", rollout.save())
            assertEquals(second, thread.id)
            assertFalse(transcript(scratch, first).exists())
        }
    }

    @Test fun mismatchTransportFailureOrInterruptedTurnCannotAdvanceTheWorkingCopy() {
        for (packets in listOf(result(second, 4), result(first, 4, interrupted = true),
            listOf("""{"id":4,"error":{"message":"network"}}"""))) {
            val thread = ChatThread("codex:test", first, tmp.newFolder())
            write(thread.directory, first, "earlier")
            val rollout = CodexRollout(thread, tmp.newFolder())
            assertThrows(PlanFailure::class.java) { invoke(rollout, packets, "follow up") }
            assertNull(rollout.completedId)
            assertFalse(thread.updated)
            assertEquals("earlier", transcript(thread.directory, first).readText())
        }
    }
}
