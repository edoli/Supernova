package com.supernova.agent

import android.content.Context
import androidx.core.content.edit
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import eu.darken.porter.manager.adb.AdbClient
import eu.darken.porter.manager.adb.AdbKey
import eu.darken.porter.manager.adb.AdbMdns
import eu.darken.porter.manager.adb.AdbPairingClient
import eu.darken.porter.manager.adb.PreferenceAdbKeyStore
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal class PorterManager(private val context: Context) {
    private val prefs = context.getSharedPreferences("porter", Context.MODE_PRIVATE)
    val autoRecover get() = prefs.getBoolean("recover", false)
    val paired get() = prefs.getBoolean("paired", false)
    val wanted get() = prefs.getBoolean("wanted", false)
    private fun key() = AdbKey(PreferenceAdbKeyStore(prefs), "Supernova Agent")

    private suspend fun port(type: String, manual: Int?): Int {
        if (manual != null) return manual
        val found = CompletableDeferred<Int>()
        val discovery = AdbMdns(context, type) { (_, port) ->
            if (port in 1024..65535) found.complete(port)
        }
        try {
            discovery.start()
            return withTimeoutOrNull(8500) { found.await() } ?: throw NoPort()
        } finally {
            discovery.stop()
        }
    }

    suspend fun pair(code: String, manual: Int?) = withContext(Dispatchers.IO) {
        require(code.matches(Regex("[0-9]{6}")))
        lock.withLock {
            val port = port(AdbMdns.TLS_PAIRING, manual)
            val success = AdbPairingClient(LOCALHOST, port, code, key()).use { it.start() }
            if (success) prefs.edit { putBoolean("paired", true) }
            success
        }
    }

    suspend fun start(
        manual: Int?, recovery: Boolean = false, onTemporaryStart: ((IPorterSession) -> Unit)? = null
    ) = withContext(Dispatchers.IO) {
        lock.withLock {
            if (recovery && !(autoRecover && wanted && paired)) return@withLock
            if (SessionProvider.session.value == null) {
                val port = port(AdbMdns.TLS_CONNECT, manual)
                val starter = context.applicationInfo.nativeLibraryDir + "/libporter.so"
                require(starter.matches(Regex("/[a-zA-Z0-9/_.=~+-]+")))
                AdbClient(LOCALHOST, port, key(), requireTls = true).use {
                    it.connect()
                    currentCoroutineContext().ensureActive()
                    it.command("shell:'$starter'")
                }
                // Once the starter runs, record ownership before cancellation returns
                // to ChatAgent. Its finally block can then release just this session.
                withContext(NonCancellable) {
                    val started = withTimeoutOrNull(8000) { SessionProvider.session.first { it != null } }
                        ?: throw NoServer()
                    onTemporaryStart?.invoke(started)
                }
            }
            if (onTemporaryStart != null) return@withLock
            prefs.edit { putBoolean("wanted", true) }
            if (!recovery) schedule()
        }
    }

    suspend fun releaseTemporary(session: IPorterSession) = withContext(Dispatchers.IO) {
        lock.withLock {
            if (!wanted && SessionProvider.session.value === session) {
                session.stop()
                withTimeoutOrNull(4000) { SessionProvider.session.first { it !== session } }
            }
        }
    }

    suspend fun setRecovery(enabled: Boolean) = lock.withLock {
        prefs.edit { putBoolean("recover", enabled) }
        schedule()
    }

    suspend fun stop() = withContext(Dispatchers.IO) {
        lock.withLock {
            prefs.edit { putBoolean("wanted", false) }
            schedule()
            SessionProvider.session.value?.stop()
            check(withTimeoutOrNull(4000) { SessionProvider.session.first { it == null }; true } == true)
        }
    }

    // A periodic job survives reboots. Never enable wireless debugging or change network settings.
    private fun schedule() {
        val work = WorkManager.getInstance(context)
        if (autoRecover && wanted && paired) {
            work.enqueueUniquePeriodicWork(
                WORK, ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<RecoveryWorker>(15, TimeUnit.MINUTES).build()
            )
        } else {
            work.cancelUniqueWork(WORK)
        }
    }

    class NoPort : Exception()
    class NoServer : Exception()

    companion object {
        private const val LOCALHOST = "127.0.0.1"
        private const val WORK = "porter-recovery"
        private val lock = Mutex()
    }
}

class RecoveryWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        try {
            PorterManager(applicationContext).start(null, recovery = true)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            // Wait for the next scheduled check, including when Wi-Fi is unavailable.
        }
        return Result.success()
    }
}

internal fun parsePort(input: String): Int? {
    if (input.isBlank()) return null
    require(input.matches(Regex("[0-9]{4,5}")))
    return input.toInt().also { require(it in 1024..65535) }
}
