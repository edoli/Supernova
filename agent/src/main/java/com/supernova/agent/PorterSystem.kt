package com.supernova.agent

import android.app.ActivityManager
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

// Only instantiated by the paired Porter service, after the shell UID check.
internal class PorterSystem(private val shell: Context) {
    private val commands = PorterCommands(::execute)

    private fun execute(args: List<String>): String {
        val process = ProcessBuilder(args).redirectErrorStream(true).start()
        try {
            process.outputStream.close()
            // All commands produce short replies. An unexpectedly full pipe also times out.
            check(process.waitFor(6, TimeUnit.SECONDS) && process.exitValue() == 0)
            return process.inputStream.bufferedReader().use { reader ->
                val buffer = CharArray(16385)
                var used = 0
                while (used < buffer.size) {
                    val size = reader.read(buffer, used, buffer.size - used)
                    if (size < 0) break
                    used += size
                }
                check(used < buffer.size)
                String(buffer, 0, used).trim()
            }
        } finally {
            if (process.isAlive) process.destroyForcibly()
            process.inputStream.close()
            process.errorStream.close()
        }
    }

    fun diagnostics(topic: String) = when (topic) {
        "battery" -> commands.battery()
        "memory" -> PorterCommands.memory(File("/proc/meminfo").readText())
        else -> throw IllegalArgumentException()
    }

    fun runningApps(limit: Int): JSONObject {
        require(limit in 1..50)
        val processes = checkNotNull(shell.getSystemService(ActivityManager::class.java).runningAppProcesses)
        val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val launchable = shell.packageManager.queryIntentActivities(main, 0)
            .associate { it.activityInfo.packageName to it.activityInfo.applicationInfo.uid }
        val apps = mutableMapOf<String, Int>()
        for (process in processes) {
            if (process.uid !in 10000..19999) continue
            for (pkg in process.pkgList.orEmpty()) {
                if (launchable[pkg] != process.uid) continue
                apps[pkg] = minOf(process.importance, apps[pkg] ?: Int.MAX_VALUE)
            }
        }
        return PorterCommands.appReport(apps, limit)
    }

    fun setting(key: String) = commands.get(requireNotNull(DisplaySetting.find(key)))

    @Synchronized
    fun changeSetting(key: String, expected: Int, value: Int) =
        commands.update(requireNotNull(DisplaySetting.find(key)), expected, value)

    fun eligibleUid(pkg: String): Int {
        if (!PorterCommands.validPackage(pkg) || pkg == BuildConfig.APPLICATION_ID) return -1
        val pm = shell.packageManager
        val info = try { pm.getApplicationInfo(pkg, 0) }
        catch (_: PackageManager.NameNotFoundException) { return -1 }
        if (info.uid !in 10000..19999 || !info.enabled ||
            info.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0 ||
            pm.getPackagesForUid(info.uid)?.singleOrNull() != pkg) return -1
        val main = Intent(Intent.ACTION_MAIN).setPackage(pkg)
        if (pm.queryIntentActivities(Intent(main).addCategory(Intent.CATEGORY_LAUNCHER), 0).isEmpty() ||
            pm.queryIntentActivities(Intent(main).addCategory(Intent.CATEGORY_HOME), 0).isNotEmpty() ||
            pm.queryIntentServices(Intent("android.view.InputMethod").setPackage(pkg), 0).isNotEmpty() ||
            shell.getSystemService(DevicePolicyManager::class.java).activeAdmins.orEmpty()
                .any { it.packageName == pkg }) return -1
        return info.uid
    }

    @Synchronized
    fun forceStop(pkg: String, expectedUid: Int): Boolean {
        commands.forceStop(pkg, expectedUid, ::eligibleUid)
        val after = shell.packageManager.getApplicationInfo(pkg, 0)
        return after.uid == expectedUid && after.flags and ApplicationInfo.FLAG_STOPPED != 0
    }
}
