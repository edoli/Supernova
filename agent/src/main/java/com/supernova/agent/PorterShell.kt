package com.supernova.agent

import android.system.Os
import android.system.OsConstants
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

internal object ShellCommand {
    const val MAX_LENGTH = 2048

    // The review must show exactly what runs. Reject invisible controls and bidi overrides.
    fun visible(c: Char) = c == '\n' || (!c.isISOControl() && c.category !in hidden)
    private val hidden = setOf(CharCategory.FORMAT, CharCategory.LINE_SEPARATOR, CharCategory.PARAGRAPH_SEPARATOR)

    fun valid(command: String) = command.length in 1..MAX_LENGTH && command.isNotBlank() &&
        command.all(::visible) && command.toByteArray().decodeToString() == command

    suspend fun perform(
        call: ToolCall, gate: Gate,
        approve: suspend (String) -> Unit,
        execute: suspend (String) -> JSONObject,
        share: suspend (JSONObject) -> Unit
    ): JSONObject {
        if (gate != Gate.REVIEW || call.tool != DeviceTool.PORTER_SHELL) throw ToolStopped(R.string.tool_not_granted)
        if (!valid(call.query) || listOf(call.item, call.destination, call.from, call.until).any { it.isNotEmpty() })
            throw ToolStopped(R.string.shell_invalid)
        approve(call.query)
        val result = execute(call.query).put("command", call.query)
        share(result)
        return result
    }
}

/** One non-interactive process group per reviewed command. No persistent shell or shared cwd. */
internal class PorterShell(
    private val sh: String = "/system/bin/sh",
    private val setsid: String = "/system/bin/setsid",
    private val timeoutMs: Long = 30000,
    private val killGroup: (Int) -> Unit = { Os.kill(-it, OsConstants.SIGKILL) }
) {
    private class Capture(input: InputStream) {
        private val bytes = ByteArrayOutputStream()
        @Volatile var truncated = false
        private val reader = thread(name = "Porter output", isDaemon = true) {
            try {
                input.use {
                    val buffer = ByteArray(4096)
                    while (true) {
                        val size = it.read(buffer)
                        if (size < 0) break
                        val keep = minOf(size, 8192 - bytes.size())
                        if (keep > 0) bytes.write(buffer, 0, keep)
                        if (keep < size) truncated = true
                    }
                }
            } catch (_: java.io.IOException) {
                truncated = true
            }
        }

        fun finish(): String {
            reader.join(500)
            if (reader.isAlive) truncated = true
            return bytes.toByteArray().decodeToString()
        }
    }

    fun run(command: String, active: () -> Boolean): JSONObject {
        require(ShellCommand.valid(command))
        check(active())
        // Android versions without Process.pid(): obtain the group ID from a fixed
        // preamble before executing the approved text as a separate positional argument.
        val bootstrap = """printf '%s\n' "$$"; exec "$0" -c "$1" """
        val builder = ProcessBuilder(setsid, sh, "-c", bootstrap, sh, command).directory(File("/"))
        builder.environment().apply {
            remove("CLASSPATH")
            remove("ENV")
            remove("BASH_ENV")
        }
        val process = builder.start()
        var group = 0
        try {
            process.outputStream.close()
            val output = process.inputStream
            val pid = StringBuilder()
            while (true) {
                val byte = output.read()
                if (byte == 10) break
                check(byte in 48..57 && pid.length < 10)
                pid.append(byte.toChar())
            }
            group = pid.toString().toInt().also { check(it > 1) }
            val stdout = Capture(output)
            val stderr = Capture(process.errorStream)
            val start = System.nanoTime()
            var timedOut = false
            while (!process.waitFor(150, TimeUnit.MILLISECONDS)) {
                check(active())
                if (TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) >= timeoutMs) {
                    timedOut = true
                    break
                }
            }
            // Close inherited pipes too, including children of pipelines.
            terminate(process, group)
            group = 0
            check(active())
            val out = stdout.finish()
            val err = stderr.finish()
            return result(out, err, if (timedOut) null else process.exitValue(),
                stdout.truncated || stderr.truncated)
        } finally {
            if (group > 1 || process.isAlive) terminate(process, group)
            process.inputStream.close()
            process.errorStream.close()
        }
    }

    private fun terminate(process: Process, group: Int) {
        if (group > 1) runCatching { killGroup(group) }
        if (process.isAlive) process.destroyForcibly()
    }

    companion object {
        // Keep the encoded observation below AgentLoop's budget, even for binary
        // output and heavily escaped JSON. Only this rendered output can be shared.
        fun result(out: String, err: String, exit: Int?, clipped: Boolean): JSONObject {
            var sanitized = '\uFFFD' in out || '\uFFFD' in err
            fun clean(value: String) = buildString {
                for (c in value) {
                    if (ShellCommand.visible(c) || c == '\t') append(c)
                    else { append('\uFFFD'); sanitized = true }
                }
            }
            val stdout = clean(out)
            val stderr = clean(err)
            val data = JSONObject().put("timedOut", exit == null).put("sanitized", sanitized)
            if (exit != null) data.put("exitCode", exit)
            var max = 8192
            fun take(text: String) = if (text.length <= max) text else
                text.take(if (text[max].isLowSurrogate()) max - 1 else max)
            do {
                data.put("stdout", take(stdout)).put("stderr", take(stderr))
                data.put("truncated", clipped || stdout.length > max || stderr.length > max)
                max /= 2
            } while (data.toString().length > 6800)
            return data
        }
    }
}
