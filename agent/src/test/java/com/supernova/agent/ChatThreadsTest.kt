package com.supernova.agent

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.UUID

class ChatThreadsTest {
    @get:Rule val folder = TemporaryFolder()
    private val root get() = File(folder.root, "threads")
    private val store by lazy { ChatThreads(root) }
    private fun uuid() = UUID.randomUUID().toString()
    private val chat = uuid()
    private val session = "codex:" + uuid()
    private val first = uuid()
    private val threadId = uuid()

    private fun log(thread: ChatThread) = File(thread.directory, "sessions/2026/01/01/rollout-$threadId.jsonl")

    private fun ChatThread.answer(text: String) {
        log(this).parentFile!!.mkdirs()
        log(this).writeText(text)
        id = threadId
    }

    private fun firstAnswer(room: String = chat, login: String = session) {
        val fresh = requireNotNull(store.begin(room, login, null, null))
        assertNull(fresh.id)
        fresh.answer("first")
        store.saved(room, null, first, fresh)
        assertFalse(fresh.directory.exists())
    }

    @Test fun resumesOnlyTheSameChatAccountAndExactLatestCommittedTurn() {
        firstAnswer()
        assertNull(store.begin(chat, session, first, uuid()))
        assertNull(store.begin(chat, session, null, first))
        assertNull(store.begin(chat, session, first, null))
        assertNull(store.begin(chat, uuid(), first, first))
        assertNull(store.begin("../other", session, null, null))
        assertNull(store.begin(chat, "codex:../other", first, first))
        assertNull(requireNotNull(store.begin(uuid(), session, first, first)).id)
        assertNull(requireNotNull(store.begin(chat, "codex:" + uuid(), first, first)).id)

        val afterRestart = ChatThreads(root)
        afterRestart.prune(mapOf(chat to first))
        val resumed = requireNotNull(afterRestart.begin(chat, session, first, first))
        assertEquals(threadId, resumed.id)
        assertEquals("first", log(resumed).readText())
        val next = uuid()
        resumed.answer("second")
        afterRestart.saved(chat, first, next, resumed)
        val opened = requireNotNull(afterRestart.begin(chat, session, next, next))
        assertEquals(threadId, opened.id)
        assertEquals("second", log(opened).readText())
        assertNull(requireNotNull(afterRestart.begin(chat, session, first, first)).id)
    }

    @Test fun cancelledAndInterruptedWorkCannotMutateSavedHistory() {
        firstAnswer()
        val scratch = requireNotNull(store.begin(chat, session, first, first))
        scratch.answer("cancelled")
        store.abandon(scratch)
        assertFalse(scratch.directory.exists())
        val interrupted = requireNotNull(store.begin(chat, session, first, first))
        interrupted.answer("interrupted")
        val reopened = ChatThreads(root)
        reopened.prune(mapOf(chat to first))
        assertFalse(interrupted.directory.exists())
        val resumed = requireNotNull(reopened.begin(chat, session, first, first))
        assertEquals("first", log(resumed).readText())
        reopened.abandon(resumed)
        reopened.prune(emptyMap())
        assertTrue(root.listFiles().isNullOrEmpty())
    }

    @Test fun queueingBackgroundWorkKeepsOnlyTheMatchingSessionAndNewHead() {
        firstAnswer()
        val queued = uuid()
        store.queued(chat, session, first, queued)
        val restarted = ChatThreads(root)
        restarted.prune(mapOf(chat to queued))
        assertNull(restarted.begin(chat, session, first, queued))
        val resumed = requireNotNull(restarted.begin(chat, session, queued, queued))
        assertEquals(threadId, resumed.id)
        assertEquals("first", log(resumed).readText())
        restarted.abandon(resumed)
        val other = "codex:" + uuid()
        val next = uuid()
        restarted.queued(chat, other, queued, next)
        assertNull(requireNotNull(restarted.begin(chat, other, next, next)).id)
        assertNull(requireNotNull(restarted.begin(chat, session, next, next)).id)
    }

    @Test fun oversizedExternalAnswersStayPendingUntilTheyFit() {
        fun item(id: String) = Turn(id, "question $id", "done", 0,
            Report("title", "a".repeat(5300), emptyList(), emptyList()), "")
        val thread = requireNotNull(store.begin(chat, session, null, null))
        thread.pending = listOf(item("old"), item("new"))
        val sent = thread.context("{}", resumed = true)
        assertTrue(sent.contains("question new"))
        assertFalse(sent.contains("question old"))
        assertEquals(listOf("new"), thread.pending.map { it.id })
        thread.pending = listOf(item("late"))
        thread.context(sent, resumed = false)
        assertTrue(thread.pending.isEmpty())
    }

    @Test fun unusedAndStaleTurnsNeverPublishAnOlderBinding() {
        for (scenario in listOf("unused", "stale")) {
            firstAnswer()
            val next = uuid()
            val thread = requireNotNull(store.begin(chat, session, first, first))
            if (scenario == "stale") thread.answer("late")
            store.saved(chat, if (scenario == "stale") uuid() else first, next, thread)
            assertNull(requireNotNull(store.begin(chat, session, next, next)).id)
        }
    }

    @Test fun deletionAndLogoutRemoveOnlyTheirOwnNativeHistory() {
        val other = uuid()
        val differentSession = "codex:" + uuid()
        firstAnswer()
        firstAnswer(other, differentSession)
        val inFlight = requireNotNull(store.begin(chat, session, first, first))
        store.logout(session)
        assertFalse(inFlight.directory.exists())
        inFlight.answer("late native write")
        val after = uuid()
        store.saved(chat, first, after, inFlight)
        assertFalse(inFlight.directory.exists())
        assertNull(requireNotNull(store.begin(chat, session, after, after)).id)
        assertNull(requireNotNull(store.begin(chat, session, first, first)).id)
        assertEquals(threadId, requireNotNull(store.begin(other, differentSession, first, first)).id)
        store.delete(other)
        assertNull(requireNotNull(store.begin(other, differentSession, first, first)).id)
        firstAnswer()
        store.delete(null)
        assertFalse(root.exists())
    }
}
