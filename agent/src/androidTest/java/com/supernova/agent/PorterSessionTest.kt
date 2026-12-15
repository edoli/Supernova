package com.supernova.agent

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log

// Standalone instrumentation keeps the release test independent of test frameworks removed by R8.
class PorterSessionTest : Instrumentation() {
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start()
    }

    override fun onStart() {
        val result = Bundle()
        try {
            PairingTest.verify(targetContext)
            verifySession(result)
            result.putString("stream", "OK. TLS, display lifecycle, app launch and preview pixels verified. Server stopped.")
            finish(Activity.RESULT_OK, result)
        } catch (error: Throwable) {
            result.putString("stream", Log.getStackTraceString(error))
            finish(Activity.RESULT_CANCELED, result)
        }
    }

    private fun verifySession(result: Bundle) {
        check(SessionProvider.connectedSession() == null) { "Already running" }
        val starter = targetContext.applicationInfo.nativeLibraryDir + "/libporter.so"
        val fd = uiAutomation.executeShellCommand(starter)
        ParcelFileDescriptor.AutoCloseInputStream(fd).use { stream ->
            val buffer = ByteArray(1024)
            while (stream.read(buffer) != -1) { /* Drain the starter's output. */ }
        }

        val server = checkNotNull(awaitSession(running = true))
        try {
            check(server.serverUid == 2000) { "Not a shell session" }
            repeat(3) { index ->
                val id = server.testDisplay()
                check(id > 0) { "Display check failed" }
                result.putInt("releasedDisplay$index", id)
            }
            PreviewTest.verify(context, server)
        } finally {
            server.stop()
            awaitSession(running = false)
        }
    }

    private fun awaitSession(running: Boolean): IPorterSession? {
        val deadline = SystemClock.elapsedRealtime() + 10_000
        while (SystemClock.elapsedRealtime() < deadline) {
            val server = SessionProvider.connectedSession()
            if ((server != null) == running) return server
            SystemClock.sleep(50)
        }
        error("Timed out waiting for running=$running")
    }
}
