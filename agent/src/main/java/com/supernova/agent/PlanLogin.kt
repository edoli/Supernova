package com.supernova.agent

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okio.buffer
import okio.source
import org.json.JSONObject
import java.math.BigInteger
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.RSAPublicKeySpec
import java.util.Base64

/** OAuth for a locally hosted open-source client. Each browser attempt owns its loopback port. */
internal class PlanLogin(private val host: String, private val existing: String? = null) {
    private val nonce = random()
    private val state = random()
    private val verifier = random()
    private val path = "/auth/callback"
    private val initial = "dynamic_agent_client"

    internal fun authorize(callback: String): HttpUrl {
        val url = "${PlanHttp.AUTH}/api/accounts/authorize".toHttpUrl().newBuilder()
            .addQueryParameter("client_id", existing ?: initial)
            .addQueryParameter("ext_agent_host_id", host)
            .addQueryParameter("response_type", "code")
            .addQueryParameter("redirect_uri", callback)
            .addQueryParameter("scope", "openid profile email offline_access resource.invoke chatgpt.tokens.use.direct")
            .addQueryParameter("resource", PlanHttp.RESOURCE)
            .addQueryParameter("state", state)
            .addQueryParameter("nonce", nonce)
            .addQueryParameter("code_challenge_method", "S256")
            .addQueryParameter("code_challenge", encode(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray())))
        if (existing == null) url.addQueryParameter("agent_name_hint", "Supernova Agent")
        return url.build()
    }

    internal fun callback(target: String): Pair<String, String>? {
        if (!target.startsWith("$path?") || '#' in target) return null
        val url = "http://127.0.0.1$target".toHttpUrlOrNull() ?: return null
        if (url.queryParameterValues("state").singleOrNull() != state) return null
        if ("error" in url.queryParameterNames) throw PlanFailure("denied")
        val client = if ("client_id" in url.queryParameterNames) url.queryParameterValues("client_id").singleOrNull()
            else existing
        if (client.isNullOrBlank() || client == initial || (existing != null && client != existing)) {
            throw PlanFailure("identity")
        }
        val code = url.queryParameterValues("code").singleOrNull()
        if (code.isNullOrBlank()) throw PlanFailure("identity")
        return client to code
    }

    private fun handle(socket: Socket, message: String): Pair<String, String>? {
        socket.soTimeout = 1800
        val source = socket.source().buffer()
        val request = source.readUtf8LineStrict(16384).split(' ')
        if (request.size != 3 || request.first() != "GET") return null
        var headers = 0
        while (source.readUtf8LineStrict(8192).isNotBlank()) if (++headers > 80) return null
        val parsed = runCatching { callback(request[1]) }
        val accepted = parsed.getOrNull() != null || parsed.exceptionOrNull() is PlanFailure
        val body = if (accepted) message.toByteArray() else byteArrayOf()
        val status = if (accepted) "200 OK" else "400 Bad Request"
        val reply = "HTTP/1.1 $status\r\nContent-Type: text/plain; charset=utf-8\r\n" +
            "Cache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        runCatching {
            socket.getOutputStream().apply { write(reply.toByteArray()); write(body); flush() }
        }
        return parsed.getOrThrow()
    }

    suspend fun run(message: String, open: (String) -> Unit): JSONObject = withContext(Dispatchers.IO) {
        val (uri, client, code) = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { server ->
            val uri = "http://127.0.0.1:${server.localPort}$path"
            server.soTimeout = 600
            withContext(Dispatchers.Main) { open(authorize(uri).toString()) }
            val response = withTimeoutOrNull(300000) {
                var found: Pair<String, String>? = null
                while (found == null) {
                    currentCoroutineContext().ensureActive()
                    try {
                        found = server.accept().use { handle(it, message) }
                    } catch (e: PlanFailure) {
                        throw e
                    } catch (_: SocketTimeoutException) {
                        // Recheck cancellation when no browser is connected.
                    } catch (_: java.io.IOException) {
                        // Ignore incomplete requests, e.g. browser speculative connections.
                    }
                }
                found
            } ?: throw PlanFailure("timeout")
            Triple(uri, response.first, response.second)
        }

        val tokens = PlanHttp.form("/api/accounts/oauth/token", "grant_type" to "authorization_code",
            "client_id" to client, "resource" to PlanHttp.RESOURCE, "code" to code,
            "code_verifier" to verifier, "redirect_uri" to uri)
        val keys = PlanHttp.json(Request.Builder().url("${PlanHttp.AUTH}/.well-known/jwks.json").build())
        val id = verify(tokens.getString("id_token"), keys, client, nonce, System.currentTimeMillis() / 1000)
        return@withContext tokens.put("client_id", client).put("sub", id.getString("sub"))
            .put("email", id.optString("email").ifBlank { "ChatGPT" })
    }

    companion object {
        private val random = SecureRandom()
        private fun random() = encode(ByteArray(32).also(random::nextBytes))
        private fun encode(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

        /** Only the fixed issuer's published RSA keys are accepted. Never follow a JWT-supplied key URL. */
        internal fun verify(jwt: String, keys: JSONObject, client: String, nonce: String, now: Long): JSONObject {
            val parts = jwt.split('.')
            require(parts.size == 3)
            val decoder = Base64.getUrlDecoder()
            fun json(value: String) = JSONObject(decoder.decode(value).toString(Charsets.UTF_8))
            val header = json(parts[0])
            require(header.getString("alg") == "RS256" && !header.has("crit"))
            val kid = header.getString("kid")
            val set = keys.getJSONArray("keys")
            val key = (0 until set.length()).map(set::getJSONObject).single {
                it.optString("kid") == kid && it.optString("kty") == "RSA" &&
                    it.optString("use", "sig") == "sig" && it.optString("alg", "RS256") == "RS256"
            }
            fun number(field: String) = BigInteger(1, decoder.decode(key.getString(field)))
            val pub = KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(number("n"), number("e")))
            require(Signature.getInstance("SHA256withRSA").run {
                initVerify(pub)
                update("${parts[0]}.${parts[1]}".toByteArray(Charsets.US_ASCII))
                verify(decoder.decode(parts[2]))
            })
            val claims = json(parts[1])
            val audiences = claims.optJSONArray("aud")
            val aud = if (audiences != null) (0 until audiences.length()).map(audiences::getString)
                else listOf(claims.getString("aud"))
            require(client in aud && (aud.size == 1 || claims.optString("azp") == client))
            require(!claims.has("azp") || claims.getString("azp") == client)
            require(claims.getString("iss") == PlanHttp.AUTH && claims.getString("nonce") == nonce)
            require(claims.getLong("exp") > now && claims.optLong("nbf", 0) <= now + 30)
            require(claims.getString("sub").isNotBlank())
            return claims
        }
    }
}
