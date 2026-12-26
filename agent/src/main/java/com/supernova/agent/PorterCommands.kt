package com.supernova.agent

import android.app.ActivityManager
import org.json.JSONArray
import org.json.JSONObject

internal enum class DisplaySetting(val key: String, val title: Int) {
    BRIGHTNESS("screen_brightness", R.string.porter_brightness),
    AUTO_BRIGHTNESS("screen_brightness_mode", R.string.porter_auto_brightness),
    ROTATION("accelerometer_rotation", R.string.porter_rotation),
    TIMEOUT("screen_off_timeout", R.string.porter_timeout);

    fun accepts(value: Int) = when (this) {
        BRIGHTNESS -> value in 1..255
        AUTO_BRIGHTNESS, ROTATION -> value == 0 || value == 1
        TIMEOUT -> value in setOf(15000, 30000, 60000, 120000, 300000, 600000)
    }

    companion object {
        fun find(key: String) = entries.firstOrNull { it.key == key }
    }
}

// Fixed executable and argument lists only, scoped to the primary user.
internal class PorterCommands(private val run: (List<String>) -> String) {
    fun get(setting: DisplaySetting): Int = run(listOf("/system/bin/cmd", "settings", "--user", "0",
        "get", "system", setting.key)).toInt()

    fun update(setting: DisplaySetting, expected: Int, value: Int): Int {
        require(setting.accepts(value))
        check(get(setting) == expected)
        if (expected != value) {
            check(run(listOf("/system/bin/cmd", "settings", "--user", "0",
                "put", "system", setting.key, value.toString())).isBlank())
        }
        return get(setting)
    }

    fun forceStop(pkg: String, expectedUid: Int, eligible: (String) -> Int) {
        require(validPackage(pkg) && expectedUid in 10000..19999 && eligible(pkg) == expectedUid)
        check(run(listOf("/system/bin/cmd", "activity", "force-stop", "--user", "0", pkg)).isBlank())
    }

    fun battery(): JSONObject {
        val result = JSONObject()
        val dump = run(listOf("/system/bin/dumpsys", "-t", "4", "battery"))
        for (line in dump.lineSequence()) {
            val key = line.substringBefore(':').trim()
            val value = line.substringAfter(':', "").trim()
            when (key) {
                "level", "scale", "status", "health", "voltage", "temperature", "Charge counter",
                "Max charging current", "Max charging voltage" -> value.toLongOrNull()?.let { result.put(key, it) }
                "AC powered", "USB powered", "Wireless powered", "Dock powered", "present" ->
                    value.toBooleanStrictOrNull()?.let { result.put(key, it) }
            }
        }
        check(result.has("level"))
        return result.put("units", "temperature 0.1°C, voltage mV, charge µAh, max current µA, max voltage µV")
    }

    companion object {
        private val packageName = Regex("[A-Za-z][A-Za-z0-9_]*(?:[.][A-Za-z][A-Za-z0-9_]*)+")
        fun validPackage(pkg: String) = pkg.length <= 255 && packageName.matches(pkg)

        fun memory(source: String): JSONObject {
            val result = JSONObject()
            for (line in source.lineSequence()) {
                val key = line.substringBefore(':')
                when (key) {
                    "MemTotal", "MemFree", "MemAvailable", "Buffers", "Cached", "SwapTotal", "SwapFree" ->
                        line.substringAfter(':').removeSuffix("kB").trim().toLongOrNull()?.let { result.put(key, it) }
                }
            }
            check(result.has("MemTotal"))
            return result.put("units", "KiB")
        }

        fun appReport(apps: Map<String, Int>, limit: Int): JSONObject {
            require(limit in 1..50)
            val items = JSONArray()
            val sorted = apps.entries.sortedWith(compareBy({ it.value }, { it.key }))
            var size = 0
            for ((pkg, importance) in sorted.take(limit)) {
                val entry = JSONObject().put("package", pkg).put("importance", importance)
                    .put("cached", importance >= ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED)
                size += entry.toString().length
                if (size > 9000) break
                items.put(entry)
            }
            return JSONObject().put("items", items).put("count", apps.size)
                .put("truncated", items.length() < apps.size)
            .put("scope", "Snapshot of visible launcher app processes including cached apps. Usage history is unavailable.")
        }
    }
}
