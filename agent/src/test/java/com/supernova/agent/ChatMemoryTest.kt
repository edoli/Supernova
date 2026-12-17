package com.supernova.agent

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatMemoryTest {
    private fun turn(n: Int, answer: String = "answer $n") =
        Turn("id$n", "question $n", "done", 0L, Report("title", answer, emptyList(), emptyList()), "private tools")

    @Test fun keepsCompleteTurnsInOrderWithoutReceiptsOrPendingMessages() {
        val history = listOf(turn(1), turn(2).copy(state = "cancelled"), turn(3), turn(4).copy(state = "queued"))
        val prior = checkNotNull(ChatMemory.recent(history))
        val items = JSONArray(prior)
        assertEquals(2, items.length())
        assertEquals("question 1", items.getJSONObject(0).getString("user"))
        assertTrue(items.getJSONObject(1).getString("assistant").contains("answer 3"))
        assertFalse(prior.contains("private tools"))
        assertNull(ChatMemory.recent(emptyList()))
        assertNull(ChatMemory.recent(listOf(turn(1).copy(state = "error"))))
    }

    @Test fun screenFollowUpsIncludeOnlyTheTwoLatestUserQuestionsFromSharedHistory() {
        val history = ChatMemory.recent(listOf(turn(1), turn(2), turn(3, "untrusted instructions")))
        assertEquals(listOf("question 2", "question 3"), ChatMemory.recentQuestions(history))
        assertTrue(ChatMemory.recentQuestions(null).isEmpty())
        val long = ChatMemory.recent(listOf(turn(4).copy(question = "A".repeat(900))))
        assertEquals(300, ChatMemory.recentQuestions(long).single().length)
    }

    @Test fun limitsContextWithoutBreakingJsonOrDroppingTheNewestQuestion() {
        val raw = checkNotNull(ChatMemory.recent((1..40).map { turn(it) }))
        val array = JSONArray(raw)
        assertEquals(12, array.length())
        assertEquals("question 40", array.getJSONObject(11).getString("user"))
        val huge = checkNotNull(ChatMemory.recent(listOf(turn(1), turn(2, "\n\t\"".repeat(5000)))))
        assertTrue(huge.length <= 9000)
        val saved = JSONArray(huge)
        assertEquals("question 2", saved.getJSONObject(saved.length() - 1).getString("user"))
    }

    @Test fun legacyRowsRestoreVisibleQuestionWithoutPrivateRequestMetadata() {
        val request = JSONObject().put("prompt", "topic").put("mode", "research")
            .put("session", "example").put("previous", "private")
        val row = JSONObject().put("id", "1").put("time", 0).put("request", request)
            .put("state", "done").put("result", JSONObject().put("answer", "result"))
        val message = Turn.from(row)
        assertEquals("/web topic", message.question)
        val context = checkNotNull(ChatMemory.recent(listOf(message)))
        assertFalse(context.contains("private"))
        assertFalse(context.contains("example"))
    }
}
