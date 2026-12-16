package com.supernova.agent

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okio.buffer
import okio.sink
import okio.source
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * One authenticated Responses POST from the child. Android owns DNS, TLS and plan credentials.
 * No URL, cookie, header, extra tool, or ambient workspace context is forwarded from Codex.
 */
internal class CodexProvider : Closeable {
    private val listener = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
    val url = "http://127.0.0.1:${listener.localPort}/v1"
    val key: String = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(SecureRandom()::nextBytes))
    @Volatile private var active: Socket? = null

    override fun close() {
        listener.close()
        active?.close()
    }

    private fun receive(socket: Socket): JSONObject? {
        socket.soTimeout = 3000
        val source = socket.source().buffer()
        if (source.readUtf8LineStrict(256) != "POST /v1/responses HTTP/1.1") return null
        var authorized = false
        var length = 0L
        var count = 0
        while (true) {
            val line = source.readUtf8LineStrict(8192)
            if (line.isEmpty()) break
            if (++count > 64) return null
            val value = line.substringAfter(':').trim()
            when (line.substringBefore(':').lowercase()) {
                "authorization" -> authorized = MessageDigest.isEqual(value.toByteArray(), "Bearer $key".toByteArray())
                "content-length" -> length = value.toLongOrNull() ?: return null
                "transfer-encoding", "content-encoding" -> return null
            }
        }
        if (!authorized || length !in 1..4_000_000L) return null
        return JSONObject(source.readUtf8(length))
    }

    suspend fun serve(approved: JSONObject, send: suspend (JSONObject, (String) -> Unit) -> JSONObject): JSONObject {
        while (true) {
            currentCoroutineContext().ensureActive()
            listener.accept().use { socket ->
                active = socket
                val posted = try { receive(socket) } catch (_: IOException) { null }
                if (posted != null) {
                    listener.close()
                    val payload = request(posted, approved)
                    val sink = socket.sink().buffer()
                    sink.writeUtf8("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n").flush()
                    currentCoroutineContext().ensureActive()
                    return send(payload) { event ->
                        sink.writeUtf8("data: ").writeUtf8(event).writeUtf8("\n\n").flush()
                    }
                }
            }
        }
    }

    companion object {
        fun request(posted: JSONObject, approved: JSONObject): JSONObject {
            val model = posted.getString("model")
            if (model != approved.getString("model")) throw PlanFailure("model")
            val inputs = posted.getJSONArray("input")
            val user = inputs.getJSONObject(inputs.length() - 1)
            val content = user.getJSONArray("content")
            val expected = approved.getJSONArray("input").getJSONObject(0).getJSONArray("content")
            if (user.getString("role") != "user" || content.getJSONObject(0).optString("text") !=
                expected.getJSONObject(0).getString("text")) throw PlanFailure("engine")
            // Codex can insert image markers and runtime instructions. Send only approved inputs.
            val parts = JSONArray().put(JSONObject().put("type", "input_text")
                .put("text", content.getJSONObject(0).getString("text")))
            if (expected.length() == 2) parts.put(expected.getJSONObject(1))
            val message = JSONObject().put("role", "user").put("content", parts)
            val format = posted.getJSONObject("text").getJSONObject("format")
            if (format.getString("type") != "json_schema") throw PlanFailure("engine")
            return JSONObject().put("model", model)
                .put("instructions", approved.getString("instructions"))
                .put("input", JSONArray().put(message)).put("store", false).put("stream", true)
                .put("text", JSONObject().put("format", format)).apply {
                    for (field in listOf("tools", "tool_choice", "include")) {
                        if (approved.has(field)) put(field, approved.get(field))
                    }
                }
        }
    }
}
