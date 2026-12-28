package com.supernova.agent

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ScreenObjectiveTest {
    private val app = "com.example.reservations"
    private val objective = "내일 예약의 시간과 장소를 확인해 주세요."

    private fun control(query: String) = ToolCall.parse(JSONObject()
        .put("kind", "app_control").put("query", query).put("item", app)
        .put("destination", "").put("from", "").put("until", "").put("limit", 0))

    @Test fun resolvedQueryHasOnlyTheSelectedAppsPartOfTheRequest() {
        val call = control("  $objective  ")
        assertEquals(app, call.item)
        assertEquals(objective, call.screenObjective(null))
        assertEquals(objective, call.screenObjective("응응"))
        assertEquals(objective, call.screenObjective("내일 예약을 확인하고 캘린더에 등록해 줘"))
    }

    @Test fun missingOrUnresolvedReferencesCannotLaunchAScreenTask() {
        assertNull(control("").screenObjective(null))
        for (phrase in listOf("응응", "네!", "응 그렇게 해 줘", "다시 해봐줘", "Yes, please.", "Do it", "👍")) {
            assertNull(phrase, control("").screenObjective(phrase))
            // An explicit but unusable planner query must not trigger a broader fallback.
            assertNull(phrase, control(phrase).screenObjective(objective))
        }
        assertNull(control(app).screenObjective(objective))
    }

    @Test fun generatedInstructionsMustFitWithoutSilentTruncation() {
        val full = "가".repeat(ToolCall.SCREEN_QUERY_BYTES / 3)
        assertEquals(full, control(full).screenObjective(null))
        assertNull(control(full + "나").screenObjective(null))
        assertNull(control("첫째 줄\n둘째 줄").screenObjective(objective))
        val original = "예약 앱에서 $full 확인해 줘"
        assertEquals(original, control("").screenObjective(original))
    }

    @Test fun onlyTheAgentQuerySchemaDescribesThePerAppInstruction() {
        for (native in listOf(true, false)) {
            val task = JSONObject().put("mode", "agent").put("prompt", "응응")
            val body = PlanResponses.body(task, "model", native = native)
            val fields = body.getJSONObject("text").getJSONObject("format").getJSONObject("schema")
                .getJSONObject("properties").getJSONObject("action").getJSONObject("properties")
            assertTrue(fields.getJSONObject("query").getString("description").contains("app_control"))
            assertFalse(fields.getJSONObject("item").has("description"))
            assertTrue(body.getString("instructions").contains("app_objective_required"))
        }
    }
}
