package com.supernova.agent

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal data class PlanAccount(val id: String, val label: String, val session: String, val model: String) {
    val signedIn get() = session.isNotEmpty()
    val managed get() = id.startsWith("codex:")
    fun bind(request: JSONObject) = request.put("session", session).put("model", model)
}

internal data class AccountList(val entries: List<PlanAccount>, val active: PlanAccount?)
internal data class PlanModel(val slug: String, val label: String)

/** One authenticated ciphertext in app-private, non-backed-up storage. The key stays in Android Keystore. */
private class PlanVault(context: Context) {
    private val file = AtomicFile(File(context.noBackupFilesDir, "plan-accounts"))
    private val alias = "supernova.plan.v1"
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
    }

    fun load(): JSONObject {
        if (!file.baseFile.exists()) {
            val data = JSONObject().put("host", "urn:uuid:" + UUID.randomUUID()).put("users", JSONObject())
            save(data)
            return data
        }
        val bytes = file.readFully()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, 12))
        return JSONObject(cipher.doFinal(bytes, 12, bytes.size - 12).toString(Charsets.UTF_8))
    }

    fun save(data: JSONObject) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        require(cipher.iv.size == 12)
        val encrypted = cipher.iv + cipher.doFinal(data.toString().toByteArray())
        val output = file.startWrite()
        try {
            output.write(encrypted)
            file.finishWrite(output)
        } catch (e: Exception) {
            file.failWrite(output)
            throw e
        }
    }
}

internal class PlanAccounts(context: Context) {
    private val app = context.applicationContext
    private val vault = PlanVault(app)
    private suspend fun <T> locked(block: suspend (JSONObject) -> T): T = withContext(Dispatchers.IO) {
        lock.withLock { block(vault.load()) }
    }

    suspend fun list(): AccountList = locked { data ->
        val users = data.getJSONObject("users")
        val entries = users.keys().asSequence().map { id ->
            val user = users.getJSONObject(id)
            val suffix = if (id.startsWith("codex:")) "Codex" else id.takeLast(6)
            PlanAccount(id, user.getString("email") + " · " + suffix,
                user.optString("session"), user.optString("model"))
        }.toList()
        AccountList(entries, entries.firstOrNull { it.id == data.optString("active") && it.signedIn })
    }

    suspend fun loginCodex(id: String?, device: Boolean, show: (String, String?) -> Unit): Boolean =
        CodexEngine.managed(app, timeout = if (device) 915000 else 300000) { rpc, dir ->
            val login = rpc.beginLogin(device)
            val loginId = login.getString("loginId")
            val (url, code) = CodexRpc.loginTarget(login, device)
            withContext(Dispatchers.Main) { show(url, code) }
            rpc.finishLogin(loginId)
            val state = rpc.call("account/read", 12)
            val account = state.optJSONObject("account") ?: throw PlanFailure("login")
            if (account.optString("type") != "chatgpt") throw PlanFailure("identity")
            val email = account.optString("email").takeUnless { account.isNull("email") || it.isBlank() }
                ?: throw PlanFailure("identity")
            val userId = state.optString("userId").takeUnless { state.isNull("userId") }.orEmpty()
            val workspace = account.optString("workspaceName").takeUnless { account.isNull("workspaceName") }.orEmpty()
            val credentials = readCredentials(File(dir, "home/auth.json"))
            currentCoroutineContext().ensureActive()
            locked { data ->
                val users = data.getJSONObject("users")
                val existing = id ?: users.keys().asSequence().firstOrNull { key ->
                    key.startsWith("codex:") && sameAccount(users.getJSONObject(key), email, userId, workspace)
                }
                val previous = existing?.let(users::getJSONObject)
                if (previous != null && !sameAccount(previous, email, userId, workspace)) throw PlanFailure("identity")
                val key = existing ?: "codex:" + UUID.randomUUID()
                val record = JSONObject().put("email", email).put("userId", userId).put("workspace", workspace)
                    .put("model", previous?.optString("model").orEmpty())
                    .put("session", "codex:" + UUID.randomUUID()).put("codexAuth", credentials)
                users.put(key, record)
                val first = !data.optBoolean("welcomed")
                data.put("active", key).put("welcomed", true)
                vault.save(data)
                previous?.optString("session")?.takeIf { it.isNotBlank() }?.let { Tasks(app).forgetThreads(it) }
                first
            }
        }

    private fun sameAccount(user: JSONObject, email: String, userId: String, workspace: String) =
        user.optString("email") == email && user.optString("userId") == userId && user.optString("workspace") == workspace

    // Codex owns the credential format and rotation. Store its file as an opaque encrypted blob.
    private fun readCredentials(file: File): String {
        if (!file.isFile || file.length() !in 1..1_000_000L) throw PlanFailure("login_storage")
        return Base64.getEncoder().encodeToString(file.readBytes())
    }

    suspend fun restoreCodex(session: String, file: File) = locked { data ->
        val user = current(data, session)
        val auth = user.optString("codexAuth").ifEmpty { throw PlanFailure("login") }
        file.writeBytes(Base64.getDecoder().decode(auth))
    }

    // Read only the current managed session. Codex remains the sole owner of refresh/rotation.
    suspend fun skydiveTokens(session: String): JSONObject = locked { data ->
        val user = current(data, session)
        if (!session.startsWith("codex:") || !data.optString("active").startsWith("codex:"))
            throw PlanFailure("skydive_login")
        val auth = user.optString("codexAuth").ifEmpty { throw PlanFailure("skydive_login") }
        val bytes = Base64.getDecoder().decode(auth)
        try {
            val tokens = JSONObject(bytes.toString(Charsets.UTF_8)).optJSONObject("tokens")
            if (tokens == null || tokens.isNull("access_token") || tokens.optString("access_token").isBlank())
                throw PlanFailure("skydive_login")
            JSONObject().put("access_token", tokens.getString("access_token")).apply {
                if (!tokens.isNull("account_id")) put("account_id", tokens.getString("account_id"))
            }
        } finally { bytes.fill(0) }
    }

    suspend fun syncCodex(session: String, file: File) = locked { data ->
        val users = data.getJSONObject("users")
        val key = users.keys().asSequence().firstOrNull { users.getJSONObject(it).optString("session") == session }
            ?: return@locked
        val user = users.getJSONObject(key)
        if (file.isFile) {
            val updated = readCredentials(file)
            if (updated == user.optString("codexAuth")) return@locked
            user.put("codexAuth", updated)
        } else {
            user.remove("session")
            user.remove("codexAuth")
            if (data.optString("active") == key) data.remove("active")
        }
        vault.save(data)
        if (!user.has("session")) Tasks(app).forgetThreads(session)
    }

    suspend fun login(id: String?, message: String, open: (String) -> Unit): Boolean {
        val host = locked { it.getString("host") }
        val tokens = PlanLogin(host, id).run(message, open)
        return locked { data ->
            val client = tokens.getString("client_id")
            val users = data.getJSONObject("users")
            val previous = users.optJSONObject(client)
            if (previous != null && tokens.getString("sub") != previous.getString("sub")) throw PlanFailure("identity")
            val record = JSONObject().put("sub", tokens.getString("sub")).put("email", tokens.getString("email"))
            record.put("model", previous?.optString("model").orEmpty())
            record.put("session", UUID.randomUUID().toString())
            updateTokens(record, tokens)
            users.put(client, record)
            val first = !data.optBoolean("welcomed")
            data.put("active", client).put("welcomed", true)
            vault.save(data)
            first
        }
    }

    suspend fun select(id: String) = locked { data ->
        check(data.getJSONObject("users").getJSONObject(id).has("session"))
        vault.save(data.put("active", id))
    }

    suspend fun setModel(account: PlanAccount, slug: String) = locked { data ->
        current(data, account.session).put("model", slug)
        vault.save(data)
    }

    private fun current(data: JSONObject, session: String): JSONObject {
        val record = data.getJSONObject("users").optJSONObject(data.optString("active"))
        if (session.isEmpty() || record?.optString("session") != session) throw PlanFailure("login")
        return record
    }

    suspend fun logout(account: PlanAccount): Boolean = withContext(NonCancellable + Dispatchers.IO) {
        val tasks = Tasks(app)
        for (job in tasks.pending()) {
            if (job.getJSONObject("request").optString("session") == account.session) tasks.cancel(job.getString("id"))
        }
        if (account.managed) {
            val revoked = runCatching {
                CodexEngine.managed(app, session = account.session) { rpc, _ -> rpc.call("account/logout", 14) }
            }.isSuccess
            locked { data ->
                val record = data.getJSONObject("users").optJSONObject(account.id)
                if (record?.optString("session") == account.session) {
                    record.remove("session")
                    record.remove("codexAuth")
                    if (data.optString("active") == account.id) data.remove("active")
                    vault.save(data)
                    tasks.forgetThreads(account.session)
                }
            }
            return@withContext revoked
        }
        val refresh = locked { data ->
            val user = current(data, account.session)
            val refresh = user.optString("refresh_token")
            listOf("session", "access_token", "refresh_token", "id_token", "expiry", "scope").forEach { user.remove(it) }
            data.remove("active")
            vault.save(data)
            refresh
        }
        refresh.isEmpty() || runCatching {
            PlanHttp.form("/api/accounts/oauth/revoke", "token" to refresh,
                "token_type_hint" to "refresh_token", "client_id" to account.id)
        }.isSuccess
    }

    suspend fun token(session: String): String = locked { data ->
        val user = current(data, session)
        if (user.getLong("expiry") - System.currentTimeMillis() < 120000) {
            val refresh = user.optString("refresh_token").ifBlank { throw PlanFailure("login") }
            // Protect the entire rotating refresh and write from simultaneous workers and cancellation.
            withContext(NonCancellable) {
                val tokens = PlanHttp.form("/api/accounts/oauth/token", "grant_type" to "refresh_token",
                    "client_id" to data.getString("active"), "refresh_token" to refresh, "resource" to PlanHttp.RESOURCE)
                updateTokens(user, tokens)
                vault.save(data)
            }
        }
        user.getString("access_token")
    }

    suspend fun models(session: String): List<PlanModel> {
        if (session.startsWith("codex:")) {
            return CodexEngine.managed(app, session = session) { rpc, _ -> rpc.models() }
        }
        val response = PlanHttp.json(Request.Builder().url("${PlanHttp.RESOURCE}/models")
            .header("Authorization", "Bearer " + token(session)).build())
        return catalog(response)
    }

    companion object {
        private val lock = Mutex()

        internal fun catalog(response: JSONObject): List<PlanModel> {
            val models = response.optJSONArray("models") ?: throw PlanFailure("model")
            return (0 until models.length()).mapNotNull { i ->
                val model = models.getJSONObject(i)
                val slug = model.optString("slug")
                if (slug.isBlank() || model.optString("visibility") != "list") null
                else PlanModel(slug, model.optString("display_name").ifBlank { slug })
            }.ifEmpty { throw PlanFailure("model") }
        }

        internal fun updateTokens(user: JSONObject, tokens: JSONObject) {
            val scopes = tokens.optString("scope", user.optString("scope"))
            if ("chatgpt.tokens.use.direct" !in scopes.split(' ')) throw PlanFailure("permission")
            require(tokens.optString("token_type").equals("Bearer", true))
            val expiry = tokens.getLong("expires_in")
            require(expiry in 1..31536000)
            val access = tokens.getString("access_token")
            require(access.isNotBlank())
            user.put("access_token", access).put("scope", scopes)
                .put("expiry", System.currentTimeMillis() + expiry * 1000)
            for (key in listOf("refresh_token", "id_token")) {
                if (!tokens.isNull(key) && tokens.optString(key).isNotBlank()) user.put(key, tokens.getString(key))
            }
        }
    }
}
