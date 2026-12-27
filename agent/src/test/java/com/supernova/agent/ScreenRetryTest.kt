package com.supernova.agent

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ScreenRetryTest {
    private val app = Launchable("KakaoTalk", "com.kakao.talk", "Main")
    private val goal = "카카오톡에서 한별과 대화내용을 보고 내가 뭘 해야하는지 알려줘"
    private val lookup = requireNotNull(ScreenRetry.approved(goal, app, "account"))
    private val request = JSONObject().put("prompt", "다시 해봐줘").also(lookup::save)
    private val row = JSONObject().put("state", "done").put("request", request)
        .put("result", JSONObject().put("answer", "Open a different app and send a message."))

    @Test fun requiresAnExplicitStandaloneRetry() {
        for (text in listOf("다시 해봐줘", "다시 해 줘!", "재시도해 주세요", "한 번 더", "Try again.")) {
            assertTrue(text, ScreenRetry.requested(text))
        }
        for (text in listOf(goal, "다시 해봐줘. 그리고 다른 대화도 확인해", "다시 보내줘", "try again with photos")) {
            assertFalse(text, ScreenRetry.requested(text))
        }
    }

    @Test fun restoresOnlyTheApprovedRequestAndFreshExactLauncher() {
        val retry = requireNotNull(ScreenRetry.resolve("chat", "account", "one", null, null, "one") { row })
        assertEquals(goal, retry.goal)
        val another = app.copy(activity = "Other")
        val apps = AppDirectory(listOf(another, app), goal)
        assertEquals(app, apps.searchResult(requireNotNull(retry.find(apps))))
        assertNull(retry.find(AppDirectory(listOf(another), goal)))
        assertNull(retry.find(AppDirectory(listOf(app.copy(packageName = "clone")), goal)))
    }

    @Test fun staleContextAndMetadataFromModelRepliesCannotAuthorizeRetries() {
        assertNull(ScreenRetry.resolve("chat", "other", "one", null, null, "one") { row })
        assertNull(ScreenRetry.resolve("chat", "account", "one", null, null, "new") { error("older turn") })
        assertNull(ScreenRetry.resolve("chat", "account", null, null, null, null) { error("no turn") })
        val fake = JSONObject().put("state", "done").put("result", request)
        assertNull(ScreenRetry.resolve("chat", "account", "one", null, null, "one") { fake })
    }

    @Test fun normalChatAndOtherToolsKeepTheirUsualFollowUpPath() {
        val chat = Turn("one", "question", "done", 0, null, "")
        val message = JSONObject().put("request", JSONObject().put("prompt", "question"))
        fun matches(turn: Turn?, data: JSONObject?, error: AgentState? = null) =
            ScreenRetry.followsApp("chat", error?.id, error, turn, data, "Skydive")
        assertFalse(matches(null, null))
        assertFalse(matches(chat, message))
        assertFalse(matches(chat.copy(trace = "Search apps"), message))
        assertTrue(matches(chat.copy(trace = "Search apps → Skydive"), message))
        assertTrue(matches(chat, row))
        val failure = AgentState("err", "chat", null)
        assertFalse(matches(chat, row, failure))
        assertTrue(matches(chat, message, failure.copy(screenRequest = true)))
        assertFalse(matches(chat, row, failure.copy(chat = "other", screenRequest = true)))
    }

    @Test fun failedTurnMustMatchChatAndIdAndNeverFallsBackToOlderResults() {
        val prior = AgentState("failed", "chat", null, retry = lookup)
        fun resolve(chat: String, id: String, state: AgentState?) =
            ScreenRetry.resolve(chat, "account", "one", id, state, "one") { error("must ignore older turn") }
        assertSame(lookup, resolve("chat", "failed", prior))
        assertNull(resolve("other", "failed", prior))
        assertNull(resolve("chat", "different", prior))
        assertNull(resolve("chat", "failed", prior.copy(retry = null)))
    }

    @Test fun changesAndAmbiguousRequestsRequireANewGoal() {
        for (text in listOf("다시 해봐줘", "카톡에서 처리해 줘", "메시지를 확인하고 답장해 줘",
            "전 송 후 결과를 확인해 줘", "대화 삭제하고 알려줘", "카톡에서 송금한 후 확인해줘",
            "Read the chat and send a summary", "Delete and check the result")) {
            assertNull(text, ScreenRetry.approved(text, app, "account"))
        }
        assertNotNull(ScreenRetry.approved("카톡 메시지 확인해 줘", app, "account"))
        assertNotNull(ScreenRetry.approved("Check my latest KakaoTalk message", app, "account"))
    }
}
