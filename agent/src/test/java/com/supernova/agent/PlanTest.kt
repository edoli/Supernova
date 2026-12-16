package com.supernova.agent

import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.util.Base64

class PlanTest {
    private fun request(mode: String = "chat") = JSONObject().put("prompt", "안녕").put("mode", mode)

    @Test fun webResearchRequiresAnExplicitPrefixAndSurvivesHistory() {
        val query = "위젯 동향"
        val research = requireNotNull(TaskPrompt.parse(" /WEB  $query "))
        assertEquals("research", research.getString("mode"))
        assertEquals(query, research.getString("prompt"))
        assertEquals("/web $query", TaskPrompt.restore(research))
        assertNull(TaskPrompt.parse("/web  ", "previous answer"))
        for (text in listOf(query, "/website", "explain /web")) {
            val chat = requireNotNull(TaskPrompt.parse(text, "/web previous answer"))
            assertEquals("chat", chat.getString("mode"))
        }
    }

    @Test fun registrationUsesFreshStateAndBindsTheIssuedClient() {
        val first = PlanLogin("urn:uuid:test")
        val link = first.authorize("http://127.0.0.1:53355/auth/callback")
        assertEquals("dynamic_agent_client", link.queryParameter("client_id"))
        assertEquals("Supernova Agent", link.queryParameter("agent_name_hint"))
        assertEquals("S256", link.queryParameter("code_challenge_method"))
        assertNotEquals(link.queryParameter("state"), link.queryParameter("nonce"))
        val query = "/auth/callback?state=${link.queryParameter("state")}&code=a"
        assertNull(first.callback("/auth/callback?state=other&client_id=x&code=bad"))
        assertNull(first.callback("$query&state=x&client_id=x"))
        assertThrows(PlanFailure::class.java) { first.callback(query) }
        assertThrows(PlanFailure::class.java) { first.callback("$query&client_id=dynamic_agent_client") }
        assertEquals("x" to "a", first.callback("$query&client_id=x"))
        val other = PlanLogin("urn:uuid:test", "x")
        val link2 = other.authorize("http://127.0.0.1:4321/auth/callback")
        assertNull(link2.queryParameter("agent_name_hint"))
        assertNotEquals(link.queryParameter("state"), link2.queryParameter("state"))
        val query2 = "/auth/callback?state=${link2.queryParameter("state")}&code=a"
        assertThrows(PlanFailure::class.java) { other.callback("$query2&client_id=other") }
        assertEquals("x" to "a", other.callback(query2))
    }

    @Test fun signedIdentityRequiresCorrectIssuerAudienceNonceAndExpiry() {
        val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val key = pair.public as RSAPublicKey
        fun encode(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        val jwk = JSONObject().put("kid", "test").put("kty", "RSA")
            .put("e", encode(key.publicExponent.toByteArray())).put("n", encode(key.modulus.toByteArray()))
        val keys = JSONObject().put("keys", JSONArray().put(jwk))
        val header = encode("""{"alg":"RS256","kid":"test"}""".toByteArray())
        fun sign(issuer: String): String {
            val claims = JSONObject().put("iss", issuer).put("aud", "app").put("nonce", "valid")
                .put("sub", "user").put("exp", 1000)
            val input = header + "." + encode(claims.toString().toByteArray())
            val signature = Signature.getInstance("SHA256withRSA").run {
                initSign(pair.private); update(input.toByteArray()); sign()
            }
            return input + "." + encode(signature)
        }
        val jwt = sign(PlanHttp.AUTH)
        assertEquals("user", PlanLogin.verify(jwt, keys, "app", "valid", 999).getString("sub"))
        assertThrows(Exception::class.java) { PlanLogin.verify(jwt, keys, "wrong", "valid", 999) }
        assertThrows(Exception::class.java) { PlanLogin.verify(jwt, keys, "app", "other", 999) }
        assertThrows(Exception::class.java) { PlanLogin.verify(jwt, keys, "app", "valid", 1000) }
        assertThrows(Exception::class.java) { PlanLogin.verify(sign("other"), keys, "app", "valid", 999) }
        assertThrows(Exception::class.java) { PlanLogin.verify(jwt.dropLast(8) + "ABCDEFGH", keys, "app", "valid", 999) }
    }

    @Test fun tokensNeedPermissionAndKeepRotatedRefresh() {
        val record = JSONObject()
        val tokens = JSONObject().put("token_type", "Bearer").put("access_token", "test")
            .put("expires_in", 3600).put("refresh_token", "first")
        assertThrows(PlanFailure::class.java) { PlanAccounts.updateTokens(record, tokens) }
        PlanAccounts.updateTokens(record, tokens.put("scope", "openid chatgpt.tokens.use.direct"))
        tokens.remove("scope")
        PlanAccounts.updateTokens(record, tokens.put("refresh_token", "next"))
        assertEquals("next", record.getString("refresh_token"))
        assertThrows(PlanFailure::class.java) { PlanAccounts.updateTokens(record, tokens.put("scope", "openid")) }
    }

    @Test fun requestExcludesLocalSessionAndOnlyDisplayMayIncludeImage() {
        val body = PlanResponses.body(request().put("session", "LOCAL_ONLY"), "my-model")
        assertTrue(body.getBoolean("stream"))
        assertFalse(body.getBoolean("store"))
        assertFalse(body.has("tools"))
        assertFalse(body.toString().contains("LOCAL_ONLY"))
        assertTrue(PlanResponses.body(request("research"), "m").has("tools"))
        assertThrows(IllegalArgumentException::class.java) { PlanResponses.body(request().put("image", "/9j/"), "m") }
        assertTrue(PlanResponses.body(request("display").put("image", "/9j/"), "m")
            .getJSONArray("input").getJSONObject(0).getJSONArray("content").length() == 2)
    }

    @Test fun acceptsOnlyCompletedReportsAndRejectsErrorMidStream() {
        val content = JSONObject().put("answer", "done").put("action", JSONObject().put("kind", "tap"))
        val chunk = JSONObject().put("type", "response.output_text.delta").put("delta", content.toString())
        val stream = "event: response.output_text.delta\r\ndata: $chunk\r\n\r\n"
        val end = """data: {"type":"response.completed","response":{"status":"completed"}}""" + "\n\n"
        val report = PlanResponses.parse(Buffer().writeUtf8(stream + end), "chat")
        assertEquals("done", report.getString("answer"))
        assertEquals("none", report.getJSONObject("action").getString("kind"))
        assertThrows(PlanFailure::class.java) { PlanResponses.parse(Buffer().writeUtf8(stream), "chat") }
        assertThrows(PlanFailure::class.java) { PlanResponses.parse(Buffer().writeUtf8(stream + end), "research") }
        val error = """data: {"type":"response.failed","response":{"error":{"code":"subscription_sharing_usage_limit_exceeded"}}}"""
        val failure = assertThrows(PlanFailure::class.java) {
            PlanResponses.parse(Buffer().writeUtf8(stream + error + "\n\n"), "chat")
        }
        assertEquals("limit", failure.reason)
    }

    @Test fun restrictModelsToVisibleChoicesInServerOrder() {
        val json = JSONObject("""{"models":[{"slug":"hidden"},{"visibility":"list","slug":"b"},{"visibility":"list","slug":"a"}]}""")
        assertEquals(listOf("b", "a"), PlanAccounts.catalog(json).map { it.slug })
    }

    @Test fun researchMatchesTheActualSearchSources() {
        fun run(url: String, status: String = "completed"): JSONObject {
            val source = JSONObject().put("url", "https://example.org/guide")
            val action = JSONObject().put("sources", JSONArray().put(source))
            val search = JSONObject().put("type", "web_search_call").put("status", status).put("action", action)
            val report = JSONObject().put("answer", "summary [1]")
                .put("sources", JSONArray().put(JSONObject().put("url", url).put("title", "Guide")))
            val text = JSONObject().put("type", "output_text").put("text", report.toString())
            val message = JSONObject().put("type", "message").put("content", JSONArray().put(text))
            val response = JSONObject().put("status", "completed").put("output", JSONArray().put(search).put(message))
            val event = JSONObject().put("type", "response.completed").put("response", response)
            return PlanResponses.parse(Buffer().writeUtf8("data: $event\n\n"), "research")
        }
        assertEquals(1, run("https://example.org/guide").report().sources.size)
        assertThrows(PlanFailure::class.java) { run("https://example.org/unverified") }
        assertThrows(PlanFailure::class.java) { run("https://example.org/guide", "failed") }
    }

    @Test fun sessionBindingNeverWritesAccessTokensToApprovedTasks() {
        val model = PlanAccount("client", "private label", "session identifier", "chosen")
        val approved = model.bind(request())
        assertEquals("session identifier", approved.getString("session"))
        val body = PlanResponses.body(approved, approved.getString("model"))
        assertEquals("chosen", body.getString("model"))
        assertFalse(body.toString().contains("private label"))
        assertFalse(body.toString().contains("session identifier"))
        assertFalse(body.has("access_token"))
    }
}
