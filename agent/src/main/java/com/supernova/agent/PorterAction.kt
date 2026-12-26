package com.supernova.agent

import android.content.Context
import org.json.JSONObject

/** Validate the model's fields before offering a Porter start or sending any Binder request. */
internal class PorterAction(private val call: ToolCall) {
    private val setting = DisplaySetting.find(call.item)
    private val value = call.query.toIntOrNull()

    init {
        val valid = when (call.tool) {
            DeviceTool.PORTER_DIAGNOSTICS -> call.item in setOf("battery", "memory")
            DeviceTool.PORTER_RUNNING_APPS -> call.item.isEmpty() && call.limit in 1..50
            DeviceTool.PORTER_GET_SETTING -> setting != null
            DeviceTool.PORTER_SET_SETTING -> value != null && value.toString() == call.query &&
                setting?.accepts(value) == true
            DeviceTool.PORTER_FORCE_STOP -> call.item.isNotBlank()
            else -> false
        }
        if (!valid || call.destination.isNotEmpty() || call.from.isNotEmpty() || call.until.isNotEmpty() ||
            (call.tool != DeviceTool.PORTER_SET_SETTING && call.query.isNotEmpty())) {
            throw ToolStopped(R.string.porter_unsupported)
        }
    }

    suspend fun execute(
        server: IPorterSession, target: Launchable?,
        approveChange: suspend (DisplaySetting, Int, Int) -> Unit,
        approveStop: suspend (Launchable) -> Unit
    ): JSONObject = when (call.tool) {
        DeviceTool.PORTER_DIAGNOSTICS -> JSONObject(server.readDiagnostics(call.item))
        DeviceTool.PORTER_RUNNING_APPS -> JSONObject(server.listRunningApps(call.limit))
        DeviceTool.PORTER_GET_SETTING, DeviceTool.PORTER_SET_SETTING -> {
            val key = checkNotNull(setting)
            val before = server.readDisplaySetting(key.key)
            val result = JSONObject().put("setting", key.key).put("value", before)
            if (call.tool == DeviceTool.PORTER_SET_SETTING) {
                val next = checkNotNull(value)
                val actual = if (before == next) before else {
                    approveChange(key, before, next)
                    server.updateDisplaySetting(key.key, before, next)
                }
                if (actual != next) throw ToolStopped(R.string.porter_unverified)
                result.put("previousValue", before).put("value", actual).put("changed", actual != before)
            }
            result
        }
        DeviceTool.PORTER_FORCE_STOP -> {
            val app = checkNotNull(target)
            val uid = server.stoppableAppUid(app.packageName)
            if (uid < 0) throw ToolStopped(R.string.porter_protected)
            approveStop(app)
            if (!server.stopUserApp(app.packageName, uid)) throw ToolStopped(R.string.porter_unverified)
            JSONObject().put("package", app.packageName).put("stopped", true)
        }
        else -> throw ToolStopped(R.string.porter_unsupported)
    }
}

internal fun DisplaySetting.format(context: Context, value: Int): String = when (this) {
    DisplaySetting.BRIGHTNESS -> "$value / 255"
    DisplaySetting.TIMEOUT -> if (value % 1000 == 0) context.getString(R.string.porter_seconds, value / 1000)
        else "$value ms"
    else -> when (value) {
        0 -> context.getString(R.string.porter_off)
        1 -> context.getString(R.string.porter_on)
        else -> value.toString()
    }
}
