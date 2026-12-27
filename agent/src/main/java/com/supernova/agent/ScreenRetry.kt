package com.supernova.agent

import org.json.JSONObject

/** Local approval provenance only. No model replies, observations, gestures or approvals are replayed. */
internal class ScreenRetry private constructor(
    val goal: String, private val pkg: String, private val activity: String, private val session: String
) {
    fun save(request: JSONObject) {
        request.put(KEY, JSONObject().put("goal", goal).put("package", pkg)
            .put("activity", activity).put("session", session))
    }

    val search get() = ToolCall(DeviceTool.APP_SEARCH, query = pkg, limit = 50)

    /** Search the current launcher list again. Another activity in the same package is not equivalent. */
    fun find(directory: AppDirectory): String? {
        directory.lookup(search)
        return listOf(pkg, "$pkg/$activity").firstOrNull { item ->
            val app = directory.searchResult(item)
            app?.packageName == pkg && app.activity == activity
        }
    }

    companion object {
        private const val KEY = "approvedAppLookup"
        private val again = Regex(
            """(?:(?:다시|다시한번|한번만?더)(?:시도|확인|조회)?|재시도)(?:해)?(?:봐|봐요)?(?:줘요?|주세요|줄래요?)?|(?:please)?(?:retry|tryagain|doitagain)(?:please)?"""
        )
        private val lookup = Regex(
            """(?:조회|확인|검색|찾아|읽어|알려|보여|요약|살펴)(?:해)?(?:봐|봐요)?(?:줘요?|주세요|줄래요?)?[.!?~]*$|^(?:please )?(?:check|look up|find|read|show|summarize|tell me)\b""",
            RegexOption.IGNORE_CASE
        )
        private val mutation = Regex(
            """전송|보내|발송|답장|회신|작성|입력|등록|추가|수정|변경|저장|삭제|제거|지워|지우|비워|비우|취소|신청|예약|확정|승인|동의|허용|차단|결제|구매|송금|이체|주문해|주문하|구독|공유|게시|업로드|다운로드|설치|실행|설정|눌러|클릭|탭해|켜줘|꺼줘|로그인|로그아웃|탈퇴|참여|나가|전화해|전화걸|""" +
                """\b(?:send|reply|forward|post|publish|write|type|enter|add|create|edit|change|save|delete|remove|clear|cancel|book|confirm|approve|accept|allow|block|pay|buy|transfer|order|subscribe|share|upload|download|install|run|set|click|tap|enable|disable|sign|join|leave|call)\b""",
            RegexOption.IGNORE_CASE
        )

        fun requested(text: String) = again.matches(text.trim().trimEnd('.', '!', '?', '~', '。', '！', '？')
            .filterNot(Char::isWhitespace).lowercase())

        fun approved(goal: String, target: Launchable, session: String): ScreenRetry? {
            if (session.isBlank() || target.packageName.isBlank() || target.activity.isBlank()) return null
            val compact = goal.filterNot(Char::isWhitespace)
            if (requested(goal) || (!lookup.containsMatchIn(compact) && !lookup.containsMatchIn(goal)) ||
                mutation.containsMatchIn(goal) || mutation.containsMatchIn(compact)) return null
            return ScreenRetry(goal, target.packageName, target.activity, session)
        }

        fun followsApp(chat: String, errorId: String?, prior: AgentState?, latest: Turn?,
                       row: JSONObject?, controlTitle: String): Boolean {
            if (errorId != null) return prior?.chat == chat && prior.id == errorId && prior.screenRequest
            if (latest?.state != "done") return false
            val request = row?.optJSONObject("request")
            // A legacy receipt can prompt for clarification, but cannot supply an approved goal.
            return request?.optBoolean("appControl") == true || request?.has(KEY) == true ||
                latest.trace.substringAfterLast(" → ") == controlTitle
        }

        // A visible transient failure takes precedence. Never scan past a different turn.
        fun resolve(chat: String, session: String, lastId: String?, errorId: String?, prior: AgentState?,
                    currentId: String?, read: (String) -> JSONObject?): ScreenRetry? {
            if (lastId != currentId) return null
            val lookup = if (errorId != null) prior?.takeIf { it.chat == chat && it.id == errorId }?.retry
                else lastId?.let { stored(read(it)) }
            return lookup?.takeIf { it.session == session }
        }

        private fun stored(row: JSONObject?): ScreenRetry? {
            if (row?.optString("state") != "done") return null
            val data = row.optJSONObject("request")?.optJSONObject(KEY) ?: return null
            val target = Launchable("", data.optString("package"), data.optString("activity"))
            return approved(data.optString("goal"), target, data.optString("session"))
        }
    }
}
