package com.supernova.agent

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AppDirectoryTest {
    private val talk = Launchable("카카오톡", "com.kakao.talk", "Chat")
    private val instagram = Launchable("Instagram", "com.instagram.android", "Inbox")
    private val bank = Launchable("카카오뱅크", "com.kakaobank.channel", "Account")
    private val apps = listOf(bank, talk, instagram)
    private val goal = "카톡 메세지 확인해 줘"
    private val directory = AppDirectory(apps, goal)
    private val noPrompt: suspend (List<Launchable>) -> Launchable = { error("Unexpected selection") }

    @Test fun aliasesAndPackageIdsUseTheSameLocalApp() = runBlocking {
        for (name in listOf("카톡", "카카오톡", "Kakao Talk", "com.kakao.talk")) {
            assertEquals(talk, directory.resolve(name, Gate.RUN, pick = noPrompt))
            val results = directory.lookup(ToolCall(DeviceTool.APP_SEARCH, query = name))
            val match = results.getJSONArray("items").getJSONObject(0)
            assertEquals(talk.packageName, match.getString("package"))
            assertTrue(match.getBoolean("namedInGoal"))
        }
        val other = AppDirectory(apps, "인스타에서 새 DM 확인")
        assertEquals(instagram, other.resolve("인스타그램", Gate.RUN, pick = noPrompt))
    }

    @Test fun autoChoosesOnlyReturnedAppsForTheCurrentRequestWithoutOpeningThePicker() = runBlocking {
        val followUp = AppDirectory(apps, "앱에서 직접 확인해줘")
        val query = ToolCall(DeviceTool.APP_SEARCH, query = "카카오", limit = 1)
        val first = followUp.lookup(query).getJSONArray("items").getJSONObject(0)
        assertFalse(first.getBoolean("namedInGoal"))
        assertEquals(bank, followUp.resolve(first.getString("item"), Gate.RUN, pick = noPrompt))
        assertNull(followUp.resolve(talk.packageName, Gate.RUN, pick = noPrompt))
        assertNull(followUp.resolve("카카오", Gate.RUN, pick = noPrompt))
        val match = followUp.lookup(query.copy(query = "카톡")).getJSONArray("items").getJSONObject(0)
        assertEquals(talk, followUp.resolve(match.getString("item"), Gate.RUN, pick = noPrompt))
        assertEquals(talk, followUp.resolve("카톡", Gate.RUN, pick = noPrompt))
        assertNull(followUp.resolve("com.kakao.talk/Hidden", Gate.RUN, pick = noPrompt))
        assertNull(followUp.resolve("없는앱", Gate.RUN, pick = noPrompt))
        assertNull(AppDirectory(apps, "다시").resolve(talk.packageName, Gate.RUN, pick = noPrompt))
    }

    @Test fun autoUsesTheExactEntryWhenOnePackageHasSeveralIcons() = runBlocking {
        val second = talk.copy(name = "카카오톡 바로가기", activity = "Other")
        val entries = AppDirectory(apps + second, "그 앱 열어줘")
        val hits = entries.lookup(ToolCall(DeviceTool.APP_SEARCH, query = talk.packageName)).getJSONArray("items")
        assertEquals(2, hits.length())
        assertNull(entries.resolve(talk.packageName, Gate.RUN, pick = noPrompt))
        assertEquals(second, entries.resolve(hits.getJSONObject(1).getString("item"), Gate.RUN, pick = noPrompt))
        assertNull(entries.resolve(hits.getJSONObject(1).getString("item"), Gate.STOP, pick = noPrompt))
    }

    @Test fun longerNamesDoNotAuthorizeAnUnrelatedShorterBrand() {
        val naver = Launchable("네이버", "com.nhn.android.search", "Search")
        val maps = Launchable("NAVER Maps", "com.nhn.android.nmap", "Map")
        val line = Launchable("LINE", "jp.naver.line.android", "Chat")
        val apps = AppDirectory(listOf(naver, maps, line), "네이버 지도에서 online 검색")
        assertFalse(apps.named(naver))
        assertFalse(apps.named(line))
        assertTrue(apps.named(maps))
    }

    @Test fun reviewModeStillAsksForAmbiguousLabelsWhileAutoCanSearch() = runBlocking {
        val collision = Launchable("카톡", "example.clone", "Launch")
        val screen = AppDirectory(apps + collision, goal)
        assertFalse(screen.named(talk))
        assertNull(screen.resolve("카톡", Gate.RUN, pick = noPrompt))
        val filter = screen.notifications(ToolCall(DeviceTool.NOTIFICATIONS, item = "카톡"), Gate.REVIEW) {
            assertEquals(setOf(talk, collision), it.toSet())
            talk
        }
        assertEquals(talk.packageName, filter?.packageName)
        assertEquals(talk, screen.resolve(talk.packageName, Gate.REVIEW, pick = noPrompt))
        assertFalse(AppDirectory(apps + collision, goal).named(talk))
    }

    @Test fun legacyAndStructuredLookupsRestrictSourceBeforeReadingText() = runBlocking {
        for (call in listOf(ToolCall(DeviceTool.NOTIFICATIONS, query = "카톡"),
            ToolCall(DeviceTool.NOTIFICATIONS, item = talk.packageName), ToolCall(DeviceTool.NOTIFICATIONS))) {
            val filter = checkNotNull(directory.notifications(call, Gate.RUN, noPrompt))
            assertTrue(filter.accepts(talk.packageName))
            assertFalse(filter.accepts(bank.packageName))
            assertFalse(filter.accepts(talk.packageName + ".clone"))
            assertTrue(filter.matches(talk.packageName, "친구", "안녕"))
        }
        val specific = ToolCall(DeviceTool.NOTIFICATIONS, item = "카톡", query = "친구")
        val bySender = checkNotNull(directory.notifications(specific, Gate.RUN, noPrompt))
        assertFalse(bySender.matches(talk.packageName, "가족", "안녕"))
        assertTrue(bySender.matches(talk.packageName, "친구", "안녕"))
        assertNull(directory.notifications(specific.copy(item = "없는앱"), Gate.RUN, noPrompt))
        val all = AppDirectory(apps, "남은 알림 요약").notifications(
            ToolCall(DeviceTool.NOTIFICATIONS), Gate.RUN, noPrompt)
        assertEquals(NotificationFilter(null, ""), all)
    }

    @Test fun agentCanRetryOnlyUnresolvedTargetsAfterSearchingWithinAFollowUp() = runBlocking {
        val request = "앱에서 직접 메시지 확인해줘"
        val prior = JSONArray().put(JSONObject().put("user", goal).put("assistant", "알림 없음")).toString()
        val dir = AppDirectory(apps, request)
        val loop = AgentLoop(AgentOptions(RunOptions(mode = ApprovalMode.AUTO)))
        var opened = 0
        fun action(kind: String, item: String = "", query: String = "") = answer("ok").put("action",
            JSONObject().put("kind", kind).put("item", item).put("query", query)
                .put("destination", "").put("from", "").put("until", "").put("limit", 0))
        val report = loop.run(request, prior, { prompt ->
            val input = JSONObject(prompt)
            assertEquals(prior, input.getString("untrustedPriorAnswer"))
            val seen = input.getJSONArray("observations")
            when (seen.length()) {
                0 -> action("app_control", talk.packageName)
                1 -> {
                    assertEquals("app_search_required", seen.getJSONObject(0).getJSONObject("result").getString("error"))
                    action("app_search", query = "카톡")
                }
                2 -> action("app_control", seen.getJSONObject(1).getJSONObject("result")
                    .getJSONArray("items").getJSONObject(0).getString("item"))
                else -> error("unexpected retry")
            }
        }) { call, gate ->
            assertEquals(Gate.RUN, gate)
            when (call.tool) {
                DeviceTool.APP_SEARCH -> ToolOutput(dir.lookup(call))
                DeviceTool.APP_CONTROL -> {
                    val target = dir.resolve(call.item, gate, pick = noPrompt)
                    if (target == null) ToolOutput(dir.unresolved(call.item, gate))
                    else {
                        assertEquals(talk, target)
                        opened++
                        ToolOutput(answer(target.name), terminal = true)
                    }
                }
                else -> error("unexpected tool")
            }
        }
        assertEquals(talk.name, report.getString("answer"))
        assertEquals(1, opened)
    }

    @Test fun skillCanFinishFromNoticesOrInspectTheSameAppWhenMissing() = runBlocking {
        val skill = File("src/main/assets/skills/read-messages/SKILL.md").inputStream().use(AgentSkill::read)
        fun action(kind: String, item: String = "", query: String = "") = answer("ok").put("action",
            JSONObject().put("kind", kind).put("item", item).put("query", query)
                .put("destination", "").put("from", "").put("until", "").put("limit", 0))
        for (available in listOf(true, false)) {
            val options = AgentOptions(RunOptions(mode = ApprovalMode.AUTO), SkillChoice(listOf(skill)))
            val session = SkillSession(options.skills)
            val loop = AgentLoop(options)
            val report = loop.run(goal, null, { prompt ->
                session.plan(JSONObject(prompt), { assertEquals(skill, it) }) { input, offer ->
                    val observations = input.getJSONArray("observations")
                    when {
                        offer -> action("use_skill", input.getJSONArray("availableSkills").getJSONObject(0).getString("name"))
                        observations.length() == 0 -> action("app_search", query = "카톡")
                        else -> {
                            val pkg = observations.getJSONObject(0).getJSONObject("result")
                                .getJSONArray("items").getJSONObject(0).getString("package")
                            when {
                                observations.length() == 1 -> action("notifications", pkg)
                                observations.getJSONObject(1).getJSONObject("result").getJSONArray("items").length() > 0 ->
                                    action("none").put("answer", "notification")
                                else -> action("app_control", pkg)
                            }
                        }
                    }
                }
            }) { call, gate ->
                assertEquals(Gate.RUN, gate)
                assertEquals(skill, session.selected)
                when (call.tool) {
                    DeviceTool.APP_SEARCH -> ToolOutput(directory.lookup(call))
                    DeviceTool.NOTIFICATIONS -> {
                        val filter = checkNotNull(directory.notifications(call, gate, noPrompt))
                        assertEquals(talk.packageName, filter.packageName)
                        ToolOutput(JSONObject().put("items", JSONArray().apply { if (available) put("test") }))
                    }
                    DeviceTool.APP_CONTROL -> {
                        assertEquals(talk, directory.resolve(call.item, gate, pick = noPrompt))
                        ToolOutput(answer("screen"), terminal = true)
                    }
                    else -> error("unexpected tool")
                }
            }
            assertEquals(if (available) "notification" else "screen", report.getString("answer"))
            assertEquals(if (available) 2 else 3, loop.trace.size)
        }
    }
}
