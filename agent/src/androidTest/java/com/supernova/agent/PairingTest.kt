package com.supernova.agent

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import eu.darken.porter.manager.adb.AdbKey
import eu.darken.porter.manager.adb.AdbPairingClient
import eu.darken.porter.manager.adb.PreferenceAdbKeyStore
import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.util.UUID
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

// Exercise Conscrypt and the first JNI SPAKE2 message without pairing a real ADB key.
internal object PairingTest {
    fun verify(context: Context) {
        val alias = "test-${UUID.randomUUID()}"
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        try {
            val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_NONE)
                .build()
            KeyPairGenerator.getInstance("EC", "AndroidKeyStore").apply {
                initialize(spec)
                generateKeyPair()
            }
            val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            managers.init(store, null)
            val tls = SSLContext.getInstance("TLS").apply { init(managers.keyManagers, null, null) }
            val prefs = context.getSharedPreferences(alias, Context.MODE_PRIVATE)
            val key = AdbKey(PreferenceAdbKeyStore(prefs), "Test")
            val local = InetAddress.getByName("127.0.0.1")
            tls.serverSocketFactory.createServerSocket(0, 1, local).use { peer ->
                peer.soTimeout = 5000
                val received = FutureTask { readPairingMessage(peer) }
                Thread(received, "pairing-test").start()
                val disconnected = try {
                    AdbPairingClient("127.0.0.1", peer.localPort, "000000", key).use { client ->
                        check(!client.start()) { "Unverified peer accepted" }
                    }
                    null
                } catch (e: IOException) {
                    // An early disconnect is expected only if the peer read the entire first message.
                    e
                }
                try {
                    received.get(8, TimeUnit.SECONDS)
                } catch (failure: Exception) {
                    if (disconnected == null) throw failure
                    disconnected.addSuppressed(failure)
                    throw disconnected
                }
            }
        } finally {
            store.deleteEntry(alias)
            context.deleteSharedPreferences(alias)
        }
    }

    private fun readPairingMessage(peer: ServerSocket) {
        peer.accept().use { socket ->
            socket.soTimeout = 5000
            val data = DataInputStream(socket.getInputStream())
            check(data.readUnsignedByte() == 1 && data.readUnsignedByte() == 0) { "Pairing header" }
            val size = data.readInt()
            check(size in 1..1024) { "Pairing message size" }
            data.readFully(ByteArray(size))
        }
    }
}
