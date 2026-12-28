package com.supernova.agent

import okio.BufferedSink
import okio.BufferedSource
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URI

/** One request over the private stdin/stdout pipes of one app-server process. */
internal class CodexRpc(
    private val source: BufferedSource, private val sink: BufferedSink, private val rollout: CodexRollout? = null
) {
    private var bytes = 0L

    private fun send(method: String, id: Int?, params: JSONObject) {
        val request = JSONObject().put("method", method).put("params", params)
        if (id != null) request.put("id", id)
        sink.writeUtf8(request.toString()).writeByte(10).flush()
    }

    private fun next(): JSONObject {
        val line = source.readUtf8LineStrict(5_000_000)
        bytes += line.length + 1
        if (bytes > 16_000_000) throw PlanFailure("engine")
        val packet = JSONObject(line)
        // No client-initiated permission, tool execution or credential prompts in this profile.
        if (packet.has("method") && packet.has("id")) throw PlanFailure("engine")
        return packet
    }

    internal fun call(method: String, id: Int, params: JSONObject = JSONObject()): JSONObject {
        send(method, id, params)
        while (true) {
            val packet = next()
            if (!packet.has("id")) continue
            if (packet.optInt("id") != id) throw PlanFailure("engine")
            if (packet.has("error")) {
                val error = packet.optJSONObject("error")?.optString("message").orEmpty()
                if (method == "thread/resume" && listOf("no rollout found", "thread not found",
                    "failed to read session metadata").any { error.contains(it, ignoreCase = true) }) {
                    throw PlanFailure("thread_missing")
                }
                throw PlanFailure(if (method.startsWith("account/login")) loginFailure(error) else "engine")
            }
            return packet.getJSONObject("result")
        }
    }

    fun initialize(): String {
        val client = JSONObject().put("name", "Supernova Agent").put("title", "Supernova Agent")
            .put("version", BuildConfig.VERSION_NAME)
        val info = call("initialize", 1, JSONObject().put("clientInfo", client)
            .put("capabilities", JSONObject().put("experimentalApi", true)))
        send("initialized", null, JSONObject())
        val agent = info.getString("userAgent")
        if (!agent.contains("/${BuildConfig.CODEX_VERSION} ")) throw PlanFailure("engine")
        return agent
    }

    fun beginLogin(device: Boolean): JSONObject {
        val params = JSONObject().put("type", if (device) "chatgptDeviceCode" else "chatgpt")
        // Complete on the OAuth callback. A second local /success navigation can be lost
        // when Android hands the tab back to the app.
        if (!device) params.put("useHostedLoginSuccessPage", true)
        return call("account/login/start", 10, params)
    }

    fun cancelLogin(id: String) = call("account/login/cancel", 11, JSONObject().put("loginId", id))

    fun finishLogin(id: String) {
        while (true) {
            val packet = next()
            if (packet.optString("method") != "account/login/completed") continue
            val params = packet.getJSONObject("params")
            if (params.optString("loginId") != id) continue
            if (!params.optBoolean("success")) throw PlanFailure(loginFailure(params.optString("error")))
            return
        }
    }

    fun models(): List<PlanModel> {
        val models = mutableListOf<PlanModel>()
        val params = JSONObject().put("limit", 100).put("includeHidden", false)
        for (i in 0..9) {
            val page = call("model/list", 20 + i, params)
            val list = page.getJSONArray("data")
            for (j in 0 until list.length()) {
                val item = list.getJSONObject(j)
                val slug = item.getString("model")
                if (item.optBoolean("hidden") || slug.isBlank()) continue
                val entry = PlanModel(slug, item.optString("displayName").ifBlank { slug })
                if (item.optBoolean("isDefault")) models.add(0, entry) else models.add(entry)
            }
            if (page.isNull("nextCursor") || page.optString("nextCursor").isEmpty()) break
            params.put("cursor", page.getString("nextCursor"))
        }
        return models.distinctBy { it.slug }.ifEmpty { throw PlanFailure("model") }
    }

    internal fun skillInput(cwd: String, skill: AgentSkill): JSONObject {
        val expected = File(File(cwd).parentFile, "home/skills/${skill.name}/SKILL.md").canonicalFile
        val data = call("skills/list", 41, JSONObject().put("cwds", JSONArray().put(cwd))
            .put("forceReload", true)).getJSONArray("data")
        for (i in 0 until data.length()) {
            val list = data.getJSONObject(i).getJSONArray("skills")
            for (j in 0 until list.length()) {
                val item = list.getJSONObject(j)
                if (item.getString("name") != skill.name || !item.optBoolean("enabled", true)) continue
                val path = item.getString("path")
                if (File(path).canonicalFile != expected || !expected.isFile || expected.readText() != skill.markdown()) continue
                return JSONObject().put("type", "skill").put("name", skill.name).put("path", path)
            }
        }
        throw PlanFailure("skill")
    }

    fun turn(
        cwd: String, payload: JSONObject, managedMode: String? = null, skill: AgentSkill? = null,
        onDisplayDelta: ((String) -> Unit)? = null
    ): JSONObject {
        require(onDisplayDelta == null || managedMode == "display")
        require(rollout == null || managedMode == "agent")
        if (managedMode == null) initialize()
        val selected = skill?.let { skillInput(cwd, it) }
        val evidence = JSONArray()
        // The allowed tools, active skill and final-answer-only instructions can change
        // on every planning call. Supply them afresh even when the model has history.
        fun options() = JSONObject().put("cwd", cwd).put("sandbox", "read-only").put("approvalPolicy", "never")
            .put("baseInstructions", payload.getString("instructions"))
            .put("model", payload.getString("model").ifBlank { null })
        val resumed = rollout?.resumeId?.let { id ->
            try {
                call("thread/resume", 4, options().put("threadId", id).put("excludeTurns", true))
            } catch (e: PlanFailure) {
                // Only a missing local transcript can fall back, before sending any input.
                if (e.reason != "thread_missing") throw e
                null
            }
        }
        val thread = resumed ?: call("thread/start", 2, options().put("ephemeral", rollout == null)
            .put("experimentalRawEvents", managedMode == "research").put("allowProviderModelFallback", false))
        val threadId = thread.getJSONObject("thread").getString("id")
        if (resumed != null && threadId != rollout.resumeId) throw PlanFailure("engine")
        val content = payload.getJSONArray("input").getJSONObject(0).getJSONArray("content")
        val input = JSONArray()
        for (i in 0 until content.length()) {
            val part = content.getJSONObject(i)
            input.put(when (part.getString("type")) {
                "input_text" -> {
                    val text = part.getString("text")
                    // A resumed thread already has the interactive history. Include only
                    // completed external results that were not in its native transcript.
                    val prompt = rollout?.context(text, resumed != null) ?: text
                    JSONObject().put("type", "text").put("text", prompt)
                }
                "input_image" -> JSONObject().put("type", "image").put("url", part.getString("image_url"))
                else -> throw PlanFailure("engine")
            })
        }
        if (selected != null) {
            val text = input.getJSONObject(0)
            text.put("text", "\$${selected.getString("name")}\n" + text.getString("text"))
            input.put(selected)
        }
        val schema = payload.getJSONObject("text").getJSONObject("format").getJSONObject("schema")
        val params = JSONObject().put("threadId", threadId).put("input", input).put("outputSchema", schema)
        if (onDisplayDelta != null) params.put("effort", "low")
        val start = call("turn/start", 3, params)
        val turnId = start.getJSONObject("turn").getString("id")
        var reply: String? = null
        while (true) {
            val packet = next()
            val params = packet.optJSONObject("params") ?: continue
            if (params.optString("threadId") != threadId) continue
            when (packet.optString("method")) {
                "item/agentMessage/delta" -> if (params.optString("turnId") == turnId) {
                    onDisplayDelta?.invoke(params.getString("delta"))
                }
                "rawResponseItem/completed" -> {
                    if (managedMode != "research" || params.optString("turnId") != turnId) continue
                    val item = params.getJSONObject("item")
                    if (item.optString("type") in listOf("message", "web_search_call")) evidence.put(item)
                }
                "item/completed" -> {
                    if (params.optString("turnId") != turnId) continue
                    val item = params.getJSONObject("item")
                    if (item.optString("type") == "agentMessage") reply = item.getString("text")
                }
                "turn/completed" -> {
                    val turn = params.getJSONObject("turn")
                    if (turn.getString("id") != turnId) continue
                    if (turn.getString("status") != "completed") throw PlanFailure(failure(turn.optJSONObject("error")))
                    val final = reply ?: throw PlanFailure("response")
                    if (final.length !in 2..65000) throw PlanFailure("response")
                    val report = if (managedMode == null) JSONObject(final)
                    else PlanResponses.result(evidence, final, managedMode, useFinal = true)
                    rollout?.completedId = threadId
                    return report
                }
            }
        }
    }

    companion object {
        // Never display, log or save the raw login error. It may contain a callback URL.
        fun loginFailure(detail: String): String {
            val message = detail.lowercase()
            fun has(vararg words: String) = words.any { it in message }
            return when {
                has("expired", "timed out", "timeout", "session ended", "invalid_grant") -> "timeout"
                has("workspace", "entitlement", "not enabled", "disabled by") -> "permission"
                has("too many requests", "429") -> "login_limit"
                has("persist_failed", "could not be saved", "failed to save") -> "login_storage"
                has("state mismatch", "missing authorization code", "redirect_failed", "address already in use",
                    "failed to bind", "redirecting back") -> "login_callback"
                has("token exchange", "oauth/token") -> "login_exchange"
                has("cancelled", "canceled", "access_denied", "user denied") -> "denied"
                has("connection", "network", "error sending request", "certificate", "dns error") -> "network"
                else -> "login_incomplete"
            }
        }

        fun loginTarget(login: JSONObject, device: Boolean): Pair<String, String?> {
            val link = login.getString(if (device) "verificationUrl" else "authUrl")
            val uri = URI(link)
            if (uri.scheme != "https" || uri.host !in setOf("auth.openai.com", "chatgpt.com") ||
                uri.userInfo != null || uri.port != -1) throw PlanFailure("identity")
            val code = if (device) login.getString("userCode") else null
            if (device && code.isNullOrBlank()) throw PlanFailure("identity")
            return link to code
        }

        private fun failure(error: JSONObject?): String {
            val info = error?.opt("codexErrorInfo")
            if (info is JSONObject) {
                val status = info.optJSONObject(info.keys().asSequence().firstOrNull() ?: "")
                    ?.optInt("httpStatusCode") ?: 0
                if (status != 0) return PlanHttp.failure(status, null)
            }
            return when (info) {
                "usageLimitExceeded" -> "limit"
                "unauthorized" -> "login"
                "modelNotFound", "unsupportedModel" -> "model"
                "serverOverloaded", "httpConnectionFailed", "responseStreamConnectionFailed" -> "network"
                else -> "engine"
            }
        }
    }
}
