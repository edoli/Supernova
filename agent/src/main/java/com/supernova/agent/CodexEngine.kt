package com.supernova.agent

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okio.buffer
import okio.sink
import okio.source
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Codex discovers rollouts by ID under CODEX_HOME/sessions. Import just one into a
 * clean home before starting the process, leaving auth, skills and indexes disposable.
 * The working copy belongs to one AgentWork. Tasks publishes it only with the chat row.
 */
internal class CodexRollout(private val owner: ChatThread, home: File) {
    private val saved = File(owner.directory, "sessions")
    private val live = File(home, "sessions")

    private fun find(root: File, id: String) = root.walkTopDown().maxDepth(4).singleOrNull {
        it.isFile && it.length() > 0 && it.name.startsWith("rollout-") && it.name.endsWith("-$id.jsonl")
    }

    val resumeId = owner.id?.takeIf { id ->
        val file = find(saved, id) ?: return@takeIf false
        file.copyTo(File(live, file.relativeTo(saved).path))
        true
    }
    var completedId: String? = null
    fun context(text: String, resumed: Boolean) = owner.context(text, resumed)

    // Called after the process exits. Saving history must never retry a completed model request.
    fun save(): String {
        val id = checkNotNull(completedId)
        val event = when {
            resumeId == id -> "resumed"
            owner.id != null -> "history fallback"
            else -> "started"
        }
        val source = find(live, id)
        try {
            if (source != null) {
                if (owner.id != id && saved.exists()) saved.deleteRecursively()
                val dest = File(saved, source.relativeTo(live).path)
                dest.parentFile!!.mkdirs()
                if (!source.renameTo(dest)) source.copyTo(dest, overwrite = true)
                owner.id = id
                return event
            }
        } catch (_: IOException) {
            // The Android chat transcript can seed a new thread on the next request.
        }
        owner.id = null
        return "history unavailable"
    }
}

internal object CodexEngine {
    // Bound memory use when WorkManager and the interactive display request inference together.
    private val lock = Mutex()
    private fun executable(context: Context) = File(context.applicationInfo.nativeLibraryDir, "libcodex.so")
    fun available(context: Context) = executable(context).isFile

    private fun start(
        context: Context, dir: File, provider: CodexProvider?, network: CodexNetwork?, web: Boolean, skill: AgentSkill?
    ): Process {
        val profile = if (provider == null) listOf(
            "cli_auth_credentials_store=\"file\"",
            "model_provider=\"openai\""
        ) else listOf(
            "model_provider=\"supernova\"",
            "model_providers.supernova.name=\"ChatGPT plan\"",
            "model_providers.supernova.base_url=\"${provider.url}\"",
            "model_providers.supernova.env_key=\"SUPERNOVA_REQUEST_KEY\"",
            "model_providers.supernova.wire_api=\"responses\"",
            "model_providers.supernova.requires_openai_auth=false",
            "model_providers.supernova.supports_websockets=false",
            "model_providers.supernova.request_max_retries=0",
            "model_providers.supernova.stream_max_retries=0"
        )
        val settings = profile + listOf(
            if (web) "web_search=\"live\"" else "web_search=\"disabled\"",
            "analytics.enabled=false", "feedback.enabled=false",
            "history.persistence=\"none\"", "features.skip_host_skill_discovery=${skill == null}",
            "skills.bundled.enabled=false",
            "features.shell_tool=false", "features.shell_snapshot=false", "features.unified_exec=false",
            "features.apps=false", "features.plugins=false", "features.multi_agent=false",
            "features.code_mode=false", "features.code_mode_host=false", "features.api_key_model_discovery=false"
        )
        val args = listOf(executable(context).absolutePath, "app-server", "--listen", "stdio://") +
            settings.flatMap { listOf("-c", it) }
        val home = File(dir, "home")
        skill?.stage(home)
        val work = File(dir, "workspace").apply { check(mkdir()) }
        return ProcessBuilder(args).directory(work).redirectError(File("/dev/null")).apply {
            environment().apply {
                clear()
                put("HOME", dir.path)
                put("CODEX_HOME", home.path)
                put("TMPDIR", dir.path)
                put("PATH", "/system/bin")
                put("RAYON_NUM_THREADS", "2")
                put("TOKIO_WORKER_THREADS", "2")
                if (provider != null) put("SUPERNOVA_REQUEST_KEY", provider.key)
                network?.configure(this, dir)
            }
        }.start()
    }

    private suspend fun <T : Any> run(
        context: Context, timeout: Long, native: Boolean = false, web: Boolean = false, session: String? = null,
        skill: AgentSkill? = null, thread: ChatThread? = null,
        block: suspend CoroutineScope.(CodexRpc, CodexProvider?, File) -> T
    ): T =
        withContext(Dispatchers.IO) {
            lock.withLock {
                val dir = File(context.cacheDir, "codex-session")
                try {
                    if (dir.exists()) check(dir.deleteRecursively())
                    check(dir.mkdir())
                    val credentials = File(dir, "home/auth.json")
                    check(credentials.parentFile!!.mkdir())
                    val accounts = session?.let { PlanAccounts(context) }
                    if (accounts != null) accounts.restoreCodex(session, credentials)
                    val rollout = thread?.let {
                        require(native && !web && it.session == session)
                        CodexRollout(it, credentials.parentFile!!)
                    }
                    withTimeoutOrNull(timeout) {
                        // Release blocking reads before the scope joins its workers on cancellation.
                        val provider = if (native) null else CodexProvider()
                        val network = if (native) CodexNetwork(this) else null
                        (network ?: provider).use {
                            val child = start(context, dir, provider, network, web, skill)
                            val result = try {
                                val rpc = CodexRpc(child.inputStream.source().buffer(), child.outputStream.sink().buffer(), rollout)
                                block(rpc, provider, dir).also {
                                    // On a successful persistent turn allow Codex to flush the rollout on EOF.
                                    if (rollout != null) {
                                        runCatching { child.outputStream.close() }
                                        child.waitFor(500, TimeUnit.MILLISECONDS)
                                    }
                                }
                            } finally {
                                if (child.isAlive) {
                                    child.destroyForcibly()
                                    child.waitFor(2, TimeUnit.SECONDS)
                                }
                                if (accounts != null) withContext(NonCancellable) {
                                    accounts.syncCodex(session, credentials)
                                }
                            }
                            ensureActive()
                            if (rollout != null) Log.i("SupernovaCodex", "Chat thread ${rollout.save()}")
                            result
                        }
                    } ?: throw PlanFailure("timeout")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: PlanFailure) {
                    throw e
                } catch (_: Exception) {
                    throw PlanFailure("engine")
                } finally {
                    dir.deleteRecursively()
                }
            }
        }

    // Closing the socket and the child pipes wakes blocking I/O with an IOException.
    // Preserve cancellation and the original cause of a sibling failure in that case.
    private fun <T> CoroutineScope.worker(block: suspend () -> T) = async {
        try {
            block()
        } catch (e: Exception) {
            ensureActive()
            throw e
        }
    }

    suspend fun checkEngine(context: Context) = run(context, 15000) { rpc, _, _ ->
        worker { rpc.initialize() }.await()
    }

    suspend fun <T : Any> managed(
        context: Context, timeout: Long = 30000, web: Boolean = false, session: String? = null,
        skill: AgentSkill? = null, thread: ChatThread? = null, block: suspend (CodexRpc, File) -> T
    ): T = run(context, timeout, native = true, web = web, session = session, skill = skill, thread = thread) { rpc, _, dir ->
        worker {
            rpc.initialize()
            block(rpc, dir)
        }.await()
    }

    suspend fun turn(
        context: Context,
        payload: JSONObject,
        send: suspend (JSONObject, (String) -> Unit) -> JSONObject
    ): JSONObject = run(context, 245000) { rpc, provider, dir ->
        val ready = CompletableDeferred<Unit>()
        val server = worker {
            checkNotNull(provider).serve(payload) { request, relay ->
                ready.complete(Unit)
                send(request, relay)
            }
        }
        val client = worker { rpc.turn(File(dir, "workspace").path, payload) }
        withTimeoutOrNull(15000) { ready.await() } ?: throw PlanFailure("timeout")
        val reply = client.await()
        val report = server.await()
        if (reply.getString("answer") != report.getString("answer")) throw PlanFailure("response")
        report
    }
}
