package com.supernova.agent

import android.app.ActivityManager
import android.app.ActivityOptions
import android.app.IActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.ServiceManager
import android.util.Log
import android.view.Surface

/** Runs in Porter. Accept only an exported launcher entry, never an arbitrary intent or display ID. */
internal class VirtualAppDisplay(private val shell: Context) {
    private var active: VirtualDisplay? = null
    private var controller: PreviewInput? = null
    private var targetPackage: String? = null

    @Synchronized
    fun open(activity: ComponentName, output: Surface, allowExistingTask: Boolean): Int {
        check(active == null) { "A preview is already running" }
        require(output.isValid)
        val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            .setPackage(activity.packageName)
        val allowed = shell.packageManager.queryIntentActivities(main, 0).firstOrNull {
            val info = it.activityInfo
            info.packageName == activity.packageName && info.name == activity.className &&
                info.exported && info.enabled && info.permission.isNullOrEmpty()
        }
        require(allowed != null && activity.packageName != BuildConfig.APPLICATION_ID) { "Invalid launcher entry" }

        if (!allowExistingTask) launchConflict(activity.packageName)?.let { return it }

        // On an approved retry ask Android to reuse the task on the private display.
        // MULTIPLE_TASK would explicitly request another instance instead.
        val intent = Intent.makeMainActivity(activity).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (!allowExistingTask) {
            intent.addFlags(Intent.FLAG_ACTIVITY_MULTIPLE_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
        }
        val displays = shell.getSystemService(DisplayManager::class.java)
        val display = createDisplay(displays, output)
        try {
            val id = display.display.displayId
            check(id > 0 && displays.getDisplay(id) != null)
            check(shell.getSystemService(ActivityManager::class.java)
                .isActivityStartAllowedOnDisplay(shell, id, intent))
            // ActivityThread.systemMain()'s base package is "android". Supply the actual
            // shell identity explicitly for this shell-owned display and primary user.
            val manager = IActivityManager.Stub.asInterface(ServiceManager.getService(Context.ACTIVITY_SERVICE))
            val options = ActivityOptions.makeBasic().setLaunchDisplayId(id).toBundle()
            val result = manager.startActivityAsUser(
                null, shell.packageName, intent, null, null, null, 0, 0, null, options, 0
            )
            check(result >= 0) { "Activity launch failed ($result)" }
            controller = PreviewInput(shell, id, allowed.activityInfo.applicationInfo.uid)
            active = display
            targetPackage = activity.packageName
            Log.i(TAG, "Opened private preview $id")
            return id
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start private display", e)
            throw e
        } finally {
            if (active !== display) display.release()
        }
    }

    // Reusing a task can move it off another display and destroy it when the preview closes.
    // Check all displays, even for background tasks. Never return the task list to the app.
    @Suppress("DEPRECATION")
    private fun launchConflict(pkg: String): Int? {
        if (shell.checkSelfPermission("android.permission.REAL_GET_TASKS") != PackageManager.PERMISSION_GRANTED)
            return IPorterSession.PREVIEW_UNVERIFIED
        val tasks = try {
            shell.getSystemService(ActivityManager::class.java).getRunningTasks(TASK_LIMIT)
        } catch (_: RuntimeException) {
            return IPorterSession.PREVIEW_UNVERIFIED
        }
        return when {
            tasks.any { it.baseActivity?.packageName == pkg || it.topActivity?.packageName == pkg ||
                it.baseIntent.component?.packageName == pkg } -> IPorterSession.PREVIEW_IN_USE
            tasks.isEmpty() || tasks.size >= TASK_LIMIT -> IPorterSession.PREVIEW_UNVERIFIED
            else -> null
        }
    }

    // Only use TRUSTED together with independent focus. TRUSTED alone can redirect
    // physical keyboard input from the phone. These are system APIs on the shell's OS.
    private val focusFlags by lazy {
        fun flag(name: String) = DisplayManager::class.java.getField("VIRTUAL_DISPLAY_FLAG_$name").getInt(null)
        if (shell.checkSelfPermission("android.permission.ADD_TRUSTED_DISPLAY") != PackageManager.PERMISSION_GRANTED) 0
        else try {
            flag("TRUSTED") or flag("OWN_FOCUS") or flag("STEAL_TOP_FOCUS_DISABLED")
        } catch (_: ReflectiveOperationException) {
            0
        } catch (_: SecurityException) {
            0
        }
    }

    private fun createDisplay(displays: DisplayManager, output: Surface): VirtualDisplay {
        // Both paths are private. Never mirror the phone or request secure content.
        fun create(extra: Int) = displays.createVirtualDisplay(
            "Supernova Agent preview", IPorterSession.PREVIEW_WIDTH, IPorterSession.PREVIEW_HEIGHT,
            IPorterSession.PREVIEW_DPI, output, DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or extra
        )
        if (focusFlags != 0) {
            try {
                create(focusFlags)?.let { return it }
            } catch (_: SecurityException) {
                Log.w(TAG, "Independent display focus denied")
            } catch (_: IllegalArgumentException) {
                Log.w(TAG, "Independent display focus unsupported")
            }
        }
        return checkNotNull(create(0))
    }

    @Synchronized
    fun input(displayId: Int, checkTarget: Boolean = true, send: PreviewInput.() -> Boolean): Boolean {
        // Touch moves belong to the original down event. Avoid a task query on every drag sample.
        if (!owns(displayId) || (checkTarget && !isTarget(displayId))) return false
        return controller?.send() == true
    }

    private fun owns(id: Int) = id > 0 && active?.display?.let { it.isValid && it.displayId == id } == true

    // The app only needs a yes/no answer for its own private display, never the task list.
    @Synchronized
    @Suppress("DEPRECATION")
    fun isTarget(id: Int, pkg: String? = null): Boolean {
        if (!owns(id) || (pkg != null && pkg != targetPackage)) return false
        return runCatching {
            val tasks = shell.getSystemService(ActivityManager::class.java).getRunningTasks(TASK_LIMIT)
            val top = tasks.firstOrNull { it.javaClass.getField("displayId").getInt(it) == id }
            top?.topActivity?.packageName == targetPackage && targetPackage != null
        }.getOrDefault(false)
    }

    @Synchronized
    fun replaceSurface(id: Int, surface: Surface): Boolean {
        if (!owns(id) || !surface.isValid) return false
        controller?.cancel()
        active!!.surface = surface
        return true
    }

    @Synchronized
    fun close(displayId: Int) {
        if (active?.display?.displayId == displayId) release()
    }

    @Synchronized
    fun release() {
        val display = active ?: return
        active = null
        targetPackage = null
        controller = null
        display.release()
        Log.i(TAG, "Closed private preview")
    }

    private companion object {
        const val TASK_LIMIT = 100
        const val TAG = "SupernovaPorter"
    }
}
