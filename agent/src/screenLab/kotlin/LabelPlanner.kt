package com.supernova.agent

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.json.JSONObject
import org.json.JSONArray
import java.io.File

/** Stream a bounded sequence of label references, never model-provided executable code.
 * Only the isolated test board is eligible. Each element is located anew before dispatch.
 */
internal object LabelPlanner : LabBackend {
    override suspend fun run(board: Trial, account: PlanAccount) {
        CodexEngine.managed(board.device.context,34000,session=account.session) { rpc,dir ->
            execute(board,account,rpc,dir,false)
        }
    }

    suspend fun execute(board: Trial, account: PlanAccount, rpc: CodexRpc, dir: File, fast: Boolean) {
        board.ready = now()-board.start
        val controls = board.device.targets()
        // Only literal, unambiguous navigation is eligible for the local shortcut.
        val open = Regex("^Open '([^']+)' and tap the .+").matchEntire(board.goal)
        val tap = if (fast) Regex("^Tap ([A-Za-z]+) once[.]").matchEntire(board.goal) else null
        val literal = (open ?: tap)?.groupValues?.get(1)
        if (literal != null) {
            val box = controls[literal] ?: throw LabFailure("missing")
            board.tap(box.centerX(),box.centerY())
            if (board.complete) return
        }
        val labels = (if (literal==null) controls else board.device.targets()).keys.sorted()
        val task = if (open==null) board.goal else "Already opened. Tap the "+board.goal.substringAfter(" and tap the ") +
            " Visible text: "+board.device.description
        if (open!=null && board.device.description.isBlank()) throw LabFailure("no_detail")

        val prompt = task + " Controls: " + labels.mapIndexed { i,s -> "$i=$s" }.joinToString()
        val schema = JSONObject("""
            {"type":"object","properties":{"ids":{"type":"array","items":{"type":"integer"}}},
             "required":["ids"],"additionalProperties":false}
        """)
        val content = JSONArray().put(JSONObject().put("type","input_text").put("text",prompt))
        val payload = JSONObject().put("instructions","Plan taps by control ID in order. IDs follow labels even when they move. Return every tap, including repeated IDs.")
            .put("model",account.model)
            .put("input",JSONArray().put(JSONObject().put("role","user").put("content",content)))
            .put("text",JSONObject().put("format",JSONObject().put("schema",schema)))
        coroutineScope {
            val commands = Channel<Int>(3)
            board.calls++
            val preflight = async(Dispatchers.IO) {
                board.device.verify()
                if (labels.size !in 1..32 || labels.any { it.isBlank() || it.length>64 }) throw LabFailure("scope")
            }
            val planner = async(Dispatchers.IO) {
                val buffer = StringBuilder()
                val emitted = mutableListOf<Int>()
                try {
                    val final = rpc.turn(File(dir,"workspace").path,payload,"display") { delta ->
                        buffer.append(delta)
                        if (buffer.length > 256) throw LabFailure("oversize")
                        val prefix = buffer.toString().filterNot(Char::isWhitespace)
                        if (prefix.startsWith("{\"ids\":[")) {
                            // Accept only digits terminated by a comma or closing bracket.
                            val ids = prefix.substringAfter('[').substringBefore(']').split(',')
                            val complete = if (']' in prefix) ids else ids.dropLast(1)
                            for (i in emitted.size until complete.size) {
                                val id = complete[i].toIntOrNull() ?: throw LabFailure("invalid")
                                if (id !in labels.indices || i>=3) throw LabFailure("outside")
                                emitted.add(id)
                                commands.trySend(id).getOrThrow()
                            }
                        }
                    }.getJSONArray("ids")
                    val ids = List(final.length()) { final.getInt(it) }
                    if (ids.size !in 1..3 || ids.take(emitted.size)!=emitted || ids.any { it !in labels.indices })
                        throw LabFailure("inconsistent")
                    board.streamed = emitted.size
                    ids.drop(emitted.size).forEach { commands.trySend(it).getOrThrow() }
                } finally { commands.close() }
            }
            preflight.await()
            for (id in commands) {
                val rect = board.device.targets()[labels[id]] ?: throw LabFailure("stale")
                board.tap(rect.centerX(),rect.centerY())
            }
            planner.await()
        }
    }
}
