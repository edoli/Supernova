package com.supernova.agent

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject

// Standalone instrumentation keeps the release test independent of test frameworks removed by R8.
class PorterSessionTest : Instrumentation() {
    private var codex = false
    private var login = false
    private var phone = false
    private var routing = false
    private var reuse = false
    private var tools = ""
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        codex = arguments?.getString("codex") == "true"
        login = arguments?.getString("login") == "true"
        phone = arguments?.getString("phone") == "true"
        reuse = arguments?.getString("routing") == "reuse"
        routing = reuse || arguments?.getString("routing") == "true"
        tools = arguments?.getString("tools").orEmpty()
        start()
    }

    override fun onStart() {
        val result = Bundle()
        try {
            if (BuildConfig.DEBUG && tools.isNotEmpty()) {
                val report = when (tools) {
                    "chat" -> ChatProbe.verify(this)
                    "notification-history" -> HistoryProbe.verify(targetContext)
                    "timeline" -> TimelineProbe.verify(this)
                    "porter-system" -> {
                        val server = startSession()
                        try {
                            check(server.serverUid == 2000)
                            check(JSONObject(server.readDiagnostics("battery")).has("level"))
                            check(JSONObject(server.readDiagnostics("memory")).has("MemTotal"))
                            check(JSONObject(server.listRunningApps(1)).getJSONArray("items").length() <= 1)
                            check(server.readDisplaySetting("screen_brightness_mode") in 0..1)
                            check(server.stoppableAppUid(targetContext.packageName) < 0)
                            check(server.stoppableAppUid("com.android.settings") < 0)
                            check(runCatching { server.readDisplaySetting("unsupported") }.isFailure)
                            val live = object : IFileCheck.Stub() { override fun active() = true }
                            val shell = JSONObject(server.runReviewedShell(
                                "printf 'one\\ntwo\\n' | grep two; printf '오류' >&2; exit 7", live))
                            check(shell.getInt("exitCode") == 7 && shell.getString("stdout") == "two\n")
                            check(shell.getString("stderr") == "오류" && !shell.getBoolean("timedOut"))
                            "OK. Verified Porter diagnostics, app list, settings, protected targets and shell output."
                        } finally {
                            server.stop()
                            awaitSession(running = false)
                        }
                    }
                    "auto-preview" -> {
                        val session = startSession()
                        try { PreviewTest.verifyAutoPreview(this) }
                        finally {
                            session.stop()
                            awaitSession(running = false)
                        }
                    }
                    "all-files" -> StorageProbe.verify(targetContext, null)
                    "porter-files" -> {
                        check(SessionProvider.connectedSession() == null)
                        val session = startSession()
                        try { StorageProbe.verify(targetContext, session) }
                        finally {
                            session.stop()
                            awaitSession(running = false)
                        }
                    }
                    else -> AgentToolsProbe.verify(this, tools)
                }
                result.putString("stream", report)
                finish(Activity.RESULT_OK, result)
                return
            }
            if (BuildConfig.DEBUG && phone) {
                PhoneProbeTest.verify(this)
                result.putString("stream", "OK. Scoped phone click, stale rejection, review notification and stop verified.")
                finish(Activity.RESULT_OK, result)
                return
            }
            if (codex) {
                result.putString("stream", if (login) CodexTest.verifyLogin(targetContext) else CodexTest.verify(targetContext))
                finish(Activity.RESULT_OK, result)
                return
            }
            PairingTest.verify(targetContext)
            verifySession(result)
            result.putString("stream", "OK. TLS, preview target, two steps with one review, drag, keys and surface switch verified. Server stopped.")
            finish(Activity.RESULT_OK, result)
        } catch (error: Throwable) {
            result.putString("stream", Log.getStackTraceString(error))
            finish(Activity.RESULT_CANCELED, result)
        }
    }

    private fun startSession(): IPorterSession {
        check(SessionProvider.connectedSession() == null) { "Already running" }
        val starter = targetContext.applicationInfo.nativeLibraryDir + "/libporter.so"
        val fd = uiAutomation.executeShellCommand(starter)
        ParcelFileDescriptor.AutoCloseInputStream(fd).use { stream ->
            val buffer = ByteArray(1024)
            while (stream.read(buffer) != -1) { /* Drain the starter's output. */ }
        }

        return checkNotNull(awaitSession(running = true))
    }

    private fun verifySession(result: Bundle) {
        val server = startSession()
        try {
            check(server.serverUid == 2000) { "Not a shell session" }
            repeat(3) { index ->
                val id = server.testDisplay()
                check(id > 0) { "Display check failed" }
                result.putInt("releasedDisplay$index", id)
            }
            PreviewTest.verify(context, server, routing, reuse)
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
