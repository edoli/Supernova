package com.supernova.agent

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The static Linux executable cannot use Android's DNS resolver directly. Connect only to
 * first-party HTTPS destinations. TLS and the entire authenticated exchange stay inside Codex.
 */
internal class CodexNetwork(private val scope: CoroutineScope) : Closeable {
    private val listener = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    private val password = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(SecureRandom()::nextBytes))
    private val expected = "Basic " + Base64.getEncoder().encodeToString("codex:$password".toByteArray())
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    private val closed = AtomicBoolean()

    fun configure(env: MutableMap<String, String>, dir: File) {
        val proxy = "http://codex:$password@127.0.0.1:${listener.localPort}"
        env["HTTPS_PROXY"] = proxy
        env["WSS_PROXY"] = proxy
        env["NO_PROXY"] = "localhost,127.0.0.1,::1"
        val roots = File(dir, "roots.pem")
        val store = KeyStore.getInstance("AndroidCAStore").apply { load(null) }
        val encoder = Base64.getMimeEncoder(64, byteArrayOf(10))
        roots.bufferedWriter().use { out ->
            for (alias in store.aliases()) {
                if (!alias.startsWith("system:")) continue
                val certificate = store.getCertificate(alias) ?: continue
                out.appendLine("-----BEGIN CERTIFICATE-----")
                out.appendLine(encoder.encodeToString(certificate.encoded))
                out.appendLine("-----END CERTIFICATE-----")
            }
        }
        check(roots.length() > 0)
        env["SSL_CERT_FILE"] = roots.path
        env["CODEX_CA_CERTIFICATE"] = roots.path
        scope.launch(Dispatchers.IO) {
            while (!closed.get()) {
                val client = try { listener.accept() } catch (_: IOException) { break }
                if (sockets.size >= 24) client.close()
                else scope.launch(Dispatchers.IO) {
                    client.use {
                        try { connect(client) } catch (_: IOException) { /* A refused or closed tunnel. */ }
                        finally { sockets.remove(client) }
                    }
                }
            }
        }
    }

    private fun connect(client: Socket) {
        sockets.add(client)
        if (closed.get()) return
        client.soTimeout = 3000
        val input = client.getInputStream().buffered()
        fun line(): String {
            val value = StringBuilder()
            while (value.length < 2048) {
                when (val c = input.read()) {
                    -1 -> throw IOException()
                    10 -> return value.toString().trimEnd('\r')
                    else -> value.append(c.toChar())
                }
            }
            throw IOException()
        }
        val host = destination(line()) ?: return
        var authorized = false
        var headers = 0
        while (true) {
            val header = line()
            if (header.isEmpty()) break
            if (++headers > 32) return
            if (header.substringBefore(':').equals("Proxy-Authorization", true)) {
                authorized = MessageDigest.isEqual(expected.toByteArray(), header.substringAfter(':').trim().toByteArray())
            }
        }
        if (!authorized) return
        Socket().use { remote ->
            sockets.add(remote)
            try {
                if (closed.get()) return
                remote.connect(InetSocketAddress(host, 443), 12000)
                client.soTimeout = 0
                client.getOutputStream().write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())
                scope.launch(Dispatchers.IO) {
                    try { input.copyTo(remote.getOutputStream()) } catch (_: IOException) { }
                    finally { runCatching { remote.close() } }
                }
                remote.getInputStream().copyTo(client.getOutputStream())
            } finally {
                sockets.remove(remote)
            }
        }
    }

    override fun close() {
        closed.set(true)
        listener.close()
        for (socket in sockets) runCatching { socket.close() }
    }

    companion object {
        fun destination(line: String): String? {
            val host = line.substringAfter("CONNECT ").substringBefore(':')
            if (line != "CONNECT $host:443 HTTP/1.1") return null
            return when (host) {
                "auth.openai.com", "chatgpt.com", "api.openai.com" -> host
                else -> null
            }
        }
    }
}
