package com.supernova.agent

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.Socket
import java.net.URI

class CodexTest {
    private val approved = PlanResponses.body(JSONObject().put("mode", "chat").put("prompt", "hello"), "model")

    @Test fun displayStreamIsOptInAndOnlyEmitsTheMatchingTurn() {
        val packets = listOf(
            """{"id":2,"result":{"thread":{"id":"t"}}}""",
            """{"id":3,"result":{"turn":{"id":"a"}}}""",
            """{"method":"item/agentMessage/delta","params":{"threadId":"other","turnId":"a","delta":"wrong"}}""",
            """{"method":"item/agentMessage/delta","params":{"threadId":"t","turnId":"b","delta":"old"}}""",
            """{"method":"item/agentMessage/delta","params":{"threadId":"t","turnId":"a","delta":"{}"}}""",
            """{"method":"item/completed","params":{"threadId":"t","turnId":"a","item":{"type":"agentMessage","text":"{}"}}}""",
            """{"method":"turn/completed","params":{"threadId":"t","turn":{"id":"a","status":"completed"}}}"""
        )
        val output = Buffer()
        val rpc = CodexRpc(Buffer().writeUtf8(packets.joinToString("\n", postfix = "\n")), output)
        val deltas = mutableListOf<String>()
        assertThrows(IllegalArgumentException::class.java) { rpc.turn("/work", approved, "chat") { deltas.add(it) } }
        rpc.turn("/work", approved, "display") { deltas.add(it) }
        assertEquals(listOf("{}"), deltas)
        assertEquals("low", JSONObject(output.readUtf8().trim().lines().last()).getJSONObject("params").getString("effort"))
    }

    @Test fun onlyApprovedUserContentAndToolsLeaveThePhone() {
        val posted = JSONObject(approved.toString())
        val user = posted.getJSONArray("input").getJSONObject(0)
        posted.put("input", JSONArray().put(JSONObject().put("role", "developer").put("content", "private")).put(user))
        posted.put("tools", JSONArray().put(JSONObject().put("type", "shell")))
        posted.put("metadata", "private")
        posted.put("store", true)
        posted.put("instructions", "private")
        val result = CodexProvider.request(posted, approved)
        assertFalse(result.toString().contains("private"))
        assertFalse(result.has("tools"))
        assertFalse(result.getBoolean("store"))
        assertTrue(result.getBoolean("stream"))
        assertThrows(PlanFailure::class.java) { CodexProvider.request(posted.put("model", "other"), approved) }
        posted.put("model", "model")
        user.getJSONArray("content").getJSONObject(0).put("text", "changed")
        assertThrows(PlanFailure::class.java) { CodexProvider.request(posted, approved) }
    }

    @Test fun providerRequiresTheOneTimeKeyAndOnlyAcceptsTheResponsesPath() = runBlocking {
        CodexProvider().use { provider ->
            var calls = 0
            val server = async(Dispatchers.IO) {
                provider.serve(approved) { _, relay ->
                    calls++
                    relay("ok")
                    JSONObject()
                }
            }
            fun post(key: String, path: String) = Socket("127.0.0.1", URI(provider.url).port).use { socket ->
                socket.soTimeout = 3000
                val body = approved.toString().toByteArray()
                val request = "POST $path HTTP/1.1\r\nAuthorization: Bearer $key\r\nContent-Length: ${body.size}\r\n\r\n"
                socket.getOutputStream().write(request.toByteArray() + body)
                socket.getInputStream().bufferedReader().readText()
            }
            assertEquals("", post("invalid", "/v1/responses"))
            assertEquals("", post(provider.key, "/v1/other"))
            assertTrue(post(provider.key, "/v1/responses").endsWith("data: ok\n\n"))
            server.await()
            assertEquals(1, calls)
        }
    }

    @Test fun disallowedEventsNeverReachCodex() {
        for (type in listOf("web_search_call", "function_call", "local_shell_call", "computer_call")) {
            val item = JSONObject().put("type", type)
            val event = JSONObject().put("type", "response.output_item.added").put("item", item)
            val completed = JSONObject().put("type", "response.completed")
                .put("response", JSONObject().put("output", JSONArray().put(item)))
            for (packet in listOf(event, completed)) {
                var forwarded = false
                assertThrows(PlanFailure::class.java) {
                    PlanResponses.parse(Buffer().writeUtf8("data: $packet\n\n"), "chat") { forwarded = true }
                }
                assertFalse(forwarded)
            }
        }
    }

    @Test fun completedMessageAloneCannotOverrideInterruptedTurnOrRequestPermission() {
        val packets = listOf(
            """{"id":1,"result":{"userAgent":"Supernova Agent/${BuildConfig.CODEX_VERSION} (Android)"}}""",
            """{"id":2,"result":{"thread":{"id":"t"}}}""",
            """{"id":3,"result":{"turn":{"id":"turn"}}}""",
            """{"method":"item/completed","params":{"threadId":"t","turnId":"turn","item":{"type":"agentMessage","text":"{}"}}}"""
        )
        val refused = """{"method":"item/commandExecution/requestApproval","id":9,"params":{}}"""
        val stopped = """{"method":"turn/completed","params":{"threadId":"t","turn":{"id":"turn","status":"interrupted"}}}"""
        for (end in listOf(refused, stopped)) {
            val input = Buffer().writeUtf8((packets + end).joinToString("\n", postfix = "\n"))
            val output = Buffer()
            assertThrows(PlanFailure::class.java) { CodexRpc(input, output).turn("/work", approved) }
            val messages = output.readUtf8().trim().lines().map(::JSONObject)
            assertEquals(listOf("initialize", "initialized", "thread/start", "turn/start"), messages.map { it.getString("method") })
            val thread = messages[2].getJSONObject("params")
            assertTrue(thread.getBoolean("ephemeral"))
            assertEquals("read-only", thread.getString("sandbox"))
            assertEquals("never", thread.getString("approvalPolicy"))
        }
    }
}
