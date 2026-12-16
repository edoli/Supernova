package com.supernova.agent

import android.content.Context
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Exercises the packaged executable and both transports without a real account or network request. */
object CodexTest {
    fun verifyLogin(context: Context) = runBlocking {
        val steps = StringBuilder("Codex auth")
        try {
            for (device in listOf(false, true)) {
                CodexEngine.managed(context) { rpc, dir ->
                    check(rpc.call("account/read", 6).isNull("account"))
                    val login = rpc.beginLogin(device)
                    val (url, code) = CodexRpc.loginTarget(login, device)
                    check((code != null) == device)
                    steps.append(if (device) " device" else " browser")
                    if (device) {
                        rpc.cancelLogin(login.getString("loginId"))
                    } else {
                        // Exercise the actual callback without signing into an account or exchanging a code.
                        val auth = android.net.Uri.parse(url)
                        steps.append(" url")
                        val redirect = android.net.Uri.parse(checkNotNull(auth.getQueryParameter("redirect_uri")))
                        steps.append(if (redirect.host == "localhost") " localhost" else " redirect")
                        check(redirect.scheme == "http" && redirect.host == "127.0.0.1" && redirect.path == "/auth/callback")
                        val state = checkNotNull(auth.getQueryParameter("state"))
                        steps.append(" state")
                        val path = redirect.buildUpon().appendQueryParameter("state", state)
                            .appendQueryParameter("error", "access_denied").build()
                        java.net.Socket("127.0.0.1", redirect.port).use { socket ->
                            socket.soTimeout = 5000
                            val get = "GET /auth/callback?${path.encodedQuery} HTTP/1.1\r\n" +
                                "Host: 127.0.0.1:${redirect.port}\r\nConnection: close\r\n\r\n"
                            socket.getOutputStream().write(get.toByteArray())
                            steps.append(" sent")
                            check(socket.getInputStream().bufferedReader().readLine()?.startsWith("HTTP/") == true)
                        }
                        val error = runCatching { rpc.finishLogin(login.getString("loginId")) }.exceptionOrNull()
                        steps.append(" ").append((error as? PlanFailure)?.reason ?: "unknown")
                        check(error is PlanFailure && error.reason == "denied") { "Incorrect callback handling" }
                        steps.append(" callback OK")
                    }
                    check(!File(dir, "home/auth.json").exists())
                    steps.append(" canceled")
                }
            }
        } catch (e: Exception) { throw IllegalStateException(steps.toString(), e) }
        steps.toString()
    }

    fun verify(context: Context) = runBlocking {
        check(CodexEngine.available(context))
        val version = CodexEngine.checkEngine(context)
        val dir = File(context.cacheDir, "codex-session")
        check(!dir.exists())
        val stages = StringBuilder("engine=$version")
        try {
            val skills = SkillStore(context).list().filter { it.builtin }
            val sample = skills.single { it.skill.name == "photo-organization" }.skill
            CodexEngine.managed(context, skill = sample) { rpc, folder ->
                val cwd = File(folder, "workspace").path
                val found = rpc.skillInput(cwd, sample)
                check(found.getString("type") == "skill" && found.getString("name") == sample.name)
                val other = skills.first { it.skill.name != sample.name }.skill
                check(runCatching { rpc.skillInput(cwd, other) }.exceptionOrNull() is PlanFailure)
                stages.append(" skills/list isolated OK")
            }
            check(!dir.exists())
            withTimeout(30000) {
                for (mode in listOf("chat", "research", "display", "agent")) {
                    val task = JSONObject().put("prompt", "안녕").put("mode", mode)
                    if (mode == "display") {
                        val bmp = android.graphics.Bitmap.createBitmap(24, 24, android.graphics.Bitmap.Config.ARGB_8888)
                        val bytes = java.io.ByteArrayOutputStream()
                        bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 85, bytes)
                        task.put("image", java.util.Base64.getEncoder().encodeToString(bytes.toByteArray()))
                        bmp.recycle()
                    }
                    val body = PlanResponses.body(task, "gpt-5.4")
                    var requests = 0
                    val result = CodexEngine.turn(context, body) { payload, relay ->
                        stages.append(" $mode POST")
                        check(++requests == 1)
                        check(payload.has("tools") == (mode == "research"))
                        check(payload.getJSONArray("input").toString() == body.getJSONArray("input").toString())
                        check(payload.getJSONObject("text").getJSONObject("format").getBoolean("strict"))
                        PlanResponses.parse(fake(mode), mode, relay)
                    }
                    check(result.getString("answer") == "Hello")
                    check(requests == 1 && !dir.exists())
                    stages.append(" OK")
                }
                val pending = CompletableDeferred<Unit>()
                val op = async {
                    CodexEngine.turn(context, PlanResponses.body(JSONObject().put("mode", "chat")
                        .put("prompt", "cancel"), "gpt-5.4")) { _, _ ->
                        pending.complete(Unit)
                        awaitCancellation()
                    }
                }
                pending.await()
                op.cancelAndJoin()
                check(!dir.exists())
                stages.append(" cancellation OK")
                val denied = runCatching {
                    CodexEngine.turn(context, PlanResponses.body(JSONObject().put("mode", "chat")
                        .put("prompt", "denied"), "gpt-5.4")) { _, _ -> throw PlanFailure("limit") }
                }.exceptionOrNull()
                check(denied is PlanFailure && denied.reason == "limit" && !dir.exists()) { "Unexpected error $denied" }
                stages.append(" error propagation OK")
            }
        } catch (e: Throwable) {
            throw IllegalStateException(stages.toString(), e)
        }
        stages.toString()
    }

    private fun fake(mode: String): Buffer {
        val out = Buffer()
        fun event(type: String, key: String, value: Any) {
            val packet = JSONObject().put("type", "response.$type").put(key, value).put("output_index", 0)
            out.writeUtf8("event: response.$type\ndata: $packet\n\n")
        }
        val sources = JSONArray()
        val output = JSONArray()
        val response = JSONObject().put("id", "resp_test").put("output", output).put("status", "in_progress")
        event("created", "response", response)
        if (mode == "research") {
            sources.put(JSONObject().put("title", "Example").put("url", "https://example.org/"))
            val search = JSONObject().put("type", "web_search_call").put("id", "ws_test")
                .put("status", "completed").put("action", JSONObject().put("type", "search")
                    .put("query", "example").put("sources", sources))
            output.put(search)
            event("output_item.done", "item", search)
        }
        val report = JSONObject().put("answer", "Hello").put("title", "Test").put("sections", JSONArray())
            .put("sources", sources).put("action", JSONObject().put("kind", "none")).toString()
        val content = JSONArray()
        val item = JSONObject().put("type", "message").put("role", "assistant").put("id", "msg_test")
            .put("status", "in_progress").put("content", content)
        event("output_item.added", "item", item)
        event("output_text.delta", "delta", report)
        content.put(JSONObject().put("type", "output_text").put("text", report).put("annotations", JSONArray()))
        output.put(item.put("status", "completed"))
        event("output_item.done", "item", item)
        event("completed", "response", response.put("status", "completed"))
        return out
    }
}
