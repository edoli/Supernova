package com.supernova.agent

import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import org.json.JSONObject

internal object ChatProbe {
    fun verify(test: Instrumentation): String {
        val app = test.targetContext
        check(BuildConfig.DEBUG && Build.MODEL.startsWith("sdk_gphone"))
        check(app.getSharedPreferences("tasks", Context.MODE_PRIVATE).all.isEmpty())
        check(!app.getDatabasePath("conversations.db").exists())
        fun request(q: String) = JSONObject().put("prompt", q).put("mode", "chat")
        fun reply(r: String) = JSONObject().put("answer", r)
        val legacy = JSONObject().put("id", "legacy").put("time", 0).put("created", 0)
            .put("request", request("서울 근교 당일치기 여행 코스")).put("state", "done")
            .put("result", reply("강릉에서 바다를 보고 오는 일정입니다."))
        check(app.getSharedPreferences("tasks", Context.MODE_PRIVATE).edit().putString("legacy", legacy.toString()).commit())
        val store = Tasks(app)
        check(store.messages("legacy", 2).single().question.contains("서울"))
        store.completed("a", request("이번 주 회의 정리해 줘"), reply("이번 주에 잡힌 회의는 세 건이에요."))
        store.completed("b", request("다운로드 폴더를 어떻게 정리할까?"),
            reply("먼저 **파일 종류별로** 나누면 찾기 편해요.\n\n• 문서와 영수증\n• 사진과 동영상\n• 설치 파일"))
        store.completed("b", request("그중 문서만 연도별로 나누고 싶어."),
            reply("문서는 수정 날짜를 기준으로 **연도별 폴더**를 만들면 돼요.\n\n같은 이름의 파일은 덮어쓰지 않고 따로 남겨둘게요."))
        check(store.conversations().size == 3)
        check(store.messages("b", 30).size == 2)
        val settings = RunSettings(app)
        val original = settings.read()
        settings.save(original.copy(mode = ApprovalMode.AUTO))
        val activity = test.startActivitySync(Intent(app, AgentActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as TaskActivity
        val root = activity.window.decorView
        fun find(view: View, prefix: String): View? {
            if (view is TextView && view.text.startsWith(prefix)) return view
            if (view is ViewGroup) for (i in 0 until view.childCount) {
                find(view.getChildAt(i), prefix)?.let { return it }
            }
            return null
        }
        fun await(prefix: String): View {
            val deadline = SystemClock.elapsedRealtime() + 6000
            while (SystemClock.elapsedRealtime() < deadline) {
                var match: View? = null
                test.runOnMainSync { match = find(root, prefix)?.takeIf { it.isShown } }
                match?.let { return it }
                SystemClock.sleep(100)
            }
            error("Missing fixture text: $prefix")
        }
        test.runOnMainSync { activity.openHistory() }
        val row = await("다운로드 폴더")
        test.runOnMainSync { (row.parent as View).performClick() }
        await("그중 문서")
        test.runOnMainSync {
            activity.newChat()
        }
        test.waitForIdleSync()
        store.delete("b")
        check(store.messages("b", 1).isEmpty())
        check(store.conversations().size == 2)
        repeat(19) { store.completed("chat$it", request("request $it"), reply("result $it")) }
        check(store.conversations().size == 20)
        check(store.messages("legacy", 1).isEmpty())
        check(store.messages("a", 1).isNotEmpty())
        store.delete(null)
        check(store.conversations().isEmpty())
        // Exercise the same entry point as Send with a local callback. No account or network is used.
        try {
            test.runOnMainSync {
                val account = PlanAccount("", "Test", "local", "")
                var sends = 0
                fun trySend(web: Boolean, review: Boolean) {
                    activity.interaction.review(account, "test", web, emptyList(), null, "[]", review,
                        { error("Unexpected schedule") }) { options, history ->
                        check(!review && history == "[]")
                        if (web) check(options == null) else check(options?.run?.mode == ApprovalMode.AUTO)
                        sends++
                    }
                }
                trySend(web = false, review = false)
                trySend(web = true, review = false)
                check(sends == 2)
                trySend(web = false, review = true)
                check(sends == 2)
            }
        } finally {
            settings.save(original)
        }
        return "Chat import, isolation, drawer, two turns, delete, direct AUTO send, web and manual override verified."
    }
}
