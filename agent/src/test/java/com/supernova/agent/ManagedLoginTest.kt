package com.supernova.agent

import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ManagedLoginTest {
    @Test fun restrictTunnelsToExpectedTlsEndpoints() {
        for (host in listOf("auth.openai.com", "chatgpt.com", "api.openai.com")) {
            assertEquals(host, CodexNetwork.destination("CONNECT $host:443 HTTP/1.1"))
        }
        for (target in listOf("127.0.0.1:443", "login.example:443", "chatgpt.com.example:443",
                "auth.openai.com:80", "chatgpt.com@localhost:443", "chatgpt.com:443/")) {
            assertNull(CodexNetwork.destination("CONNECT $target HTTP/1.1"))
        }
        assertNull(CodexNetwork.destination("GET https://chatgpt.com/ HTTP/1.1"))
    }

    @Test fun onlyOpenVerifiedLoginUrls() {
        val good = "https://auth.openai.com/oauth/authorize?state=example"
        assertEquals(good to null, CodexRpc.loginTarget(JSONObject().put("authUrl", good), false))
        val code = JSONObject().put("verificationUrl", "https://auth.openai.com/codex/device").put("userCode", "abc")
        assertEquals("abc", CodexRpc.loginTarget(code, true).second)
        for (url in listOf("http://auth.openai.com/", "https://auth.openai.com.example/",
                "https://chatgpt.com:9000/", "https://evil@chatgpt.com/")) {
            assertThrows(PlanFailure::class.java) { CodexRpc.loginTarget(JSONObject().put("authUrl", url), false) }
        }
    }

    @Test fun waitOnlyForMatchingSignInAndFailOnDeniedSignIn() {
        val input = Buffer().writeUtf8("""
            {"method":"account/login/completed","params":{"loginId":"old","success":true}}
            {"method":"account/updated","params":{}}
            {"method":"account/login/completed","params":{"loginId":"current","success":false,"error":"access_denied"}}
        """.trimIndent() + "\n")
        val failure = assertThrows(PlanFailure::class.java) { CodexRpc(input, Buffer()).finishLogin("current") }
        assertEquals("denied", failure.reason)
    }

    @Test fun expiredSessionsAndProviderFailuresAreNotUserDenials() {
        val cases = mapOf(
            "Session expired" to "timeout",
            "device auth timed out after 15 minutes" to "timeout",
            "Sign-in failed: access_denied" to "denied",
            "Codex is not enabled for your workspace" to "permission",
            "Token exchange failed: invalid_grant" to "timeout",
            "Token exchange failed: error sending request" to "login_exchange",
            "Credentials could not be saved locally" to "login_storage",
            "Login was not completed" to "login_incomplete",
            "Address already in use" to "login_callback",
            "429 Too many requests" to "login_limit",
            "" to "login_incomplete"
        )
        for ((message, reason) in cases) assertEquals(reason, CodexRpc.loginFailure(message))
    }

    @Test fun managedCatalogFollowsCursorAndExcludesHiddenModels() {
        val input = Buffer().writeUtf8("""
            {"id":20,"result":{"data":[{"model":"one"},{"model":"hidden","hidden":true}],"nextCursor":"next"}}
            {"id":21,"result":{"data":[{"model":"two","isDefault":true,"displayName":"Two"}],"nextCursor":null}}
        """.trimIndent() + "\n")
        val requests = Buffer()
        assertEquals(listOf(PlanModel("two","Two"), PlanModel("one","one")), CodexRpc(input, requests).models())
        assertTrue(requests.readUtf8().contains("\"cursor\":\"next\""))
    }

    @Test fun verifiedWebEvidenceMustMatchTheReport() {
        val ref = JSONObject().put("url", "https://example.org/report").put("title", "Title")
        val evidence = JSONArray().put(JSONObject().put("type", "web_search_call").put("status", "completed")
            .put("action", JSONObject().put("type", "open_page").put("url", ref.getString("url"))))
        val report = JSONObject().put("sources", JSONArray().put(ref)).put("answer", "test")
        val parsed = PlanResponses.result(evidence, report.toString(), "research", useFinal = true)
        assertEquals("test", parsed.getString("answer"))
        ref.put("url", "https://example.org/other")
        assertThrows(PlanFailure::class.java) {
            PlanResponses.result(evidence, report.toString(), "research", useFinal = true)
        }
    }
}
