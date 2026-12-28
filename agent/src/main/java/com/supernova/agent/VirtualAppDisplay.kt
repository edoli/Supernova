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
import android.os.IBinder
import android.os.PowerManager
import android.os.ServiceManager
import android.util.Log
import android.view.Display
import android.view.Surface

// A private surface can still get new buffers and accessibility updates while
// the phone panel is suspended. Check task visibility separately on every use.
internal fun taskDisplayAvailable(state: Int, independent: Boolean) =
    state == Display.STATE_ON || (independent &&
        (state == Display.STATE_DOZE || state == Display.STATE_DOZE_SUSPEND))

// OFF -> DOZE can leave Android's "Display-off" sleep token on the task
// until its own output reaches ON. A visibly rendering doze task needs no change.
internal fun needsTaskPower(state: Int, visible: Boolean) = state == Display.STATE_OFF ||
    (!visible && (state == Display.STATE_DOZE || state == Display.STATE_DOZE_SUSPEND))

/** Runs in Porter. Accept only an exported launcher entry, never an arbitrary intent or display ID. */
internal class VirtualAppDisplay(private val shell: Context) {
    private var active: VirtualDisplay? = null
    private var controller: PreviewInput? = null
    private var targetPackage: String? = null
    private var taskDisplay = false
    private var independent = false
    private var requestedPower = false

    @Synchronized
    fun open(activity: ComponentName, output: Surface, allowExistingTask: Boolean, task: Boolean): Int {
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
        val (display, ownGroup) = createDisplay(displays, output, task)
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
            taskDisplay = task
            independent = ownGroup
            requestedPower = false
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
    private fun flag(name: String) = DisplayManager::class.java.getField("VIRTUAL_DISPLAY_FLAG_$name").getInt(null)

    private val focusFlags by lazy {
        if (shell.checkSelfPermission("android.permission.ADD_TRUSTED_DISPLAY") != PackageManager.PERMISSION_GRANTED) 0
        else try {
            flag("TRUSTED") or flag("OWN_FOCUS") or flag("STEAL_TOP_FOCUS_DISABLED")
        } catch (_: ReflectiveOperationException) {
            0
        } catch (_: SecurityException) {
            0
        }
    }

    // The system grants this capability to shell on some devices. It applies only
    // to a new private display group. Never change the phone's keyguard or power state.
    private val taskFlags by lazy {
        if (focusFlags == 0 ||
            shell.checkSelfPermission("android.permission.ADD_ALWAYS_UNLOCKED_DISPLAY") != PackageManager.PERMISSION_GRANTED)
            0
        else try {
            focusFlags or flag("OWN_DISPLAY_GROUP") or flag("ALWAYS_UNLOCKED")
        } catch (_: ReflectiveOperationException) {
            0
        } catch (_: SecurityException) {
            0
        }
    }

    private fun createDisplay(displays: DisplayManager, output: Surface, task: Boolean): Pair<VirtualDisplay, Boolean> {
        // All paths are private. Never mirror the phone or request secure content.
        fun create(extra: Int) = displays.createVirtualDisplay(
            "Supernova Agent preview", IPorterSession.PREVIEW_WIDTH, IPorterSession.PREVIEW_HEIGHT,
            IPorterSession.PREVIEW_DPI, output, DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or extra
        )
        if (task && taskFlags != 0) {
            try {
                create(taskFlags)?.let {
                    Log.i(TAG, "Created independent task display group")
                    return it to true
                }
            } catch (_: SecurityException) {
                Log.w(TAG, "Independent task display denied")
            } catch (_: IllegalArgumentException) {
                Log.w(TAG, "Independent task display unsupported")
            }
        }
        if (focusFlags != 0) {
            try {
                create(focusFlags)?.let { return it to false }
            } catch (_: SecurityException) {
                Log.w(TAG, "Independent display focus denied")
            } catch (_: IllegalArgumentException) {
                Log.w(TAG, "Independent display focus unsupported")
            }
        }
        return checkNotNull(create(0)) to false
    }

    @Synchronized
    fun input(displayId: Int, checkTarget: Boolean = true, send: PreviewInput.() -> Boolean): Boolean {
        // Touch moves belong to the original down event. Avoid a task query on every drag sample.
        if (!owns(displayId) || (checkTarget && !isTarget(displayId))) return false
        return controller?.send() == true
    }

    private fun owns(id: Int) = id > 0 && active?.display?.let { it.isValid && it.displayId == id } == true

    @Suppress("DEPRECATION")
    private fun target(id: Int): ActivityManager.RunningTaskInfo? = runCatching {
        shell.getSystemService(ActivityManager::class.java).getRunningTasks(TASK_LIMIT)
            .firstOrNull { it.javaClass.getField("displayId").getInt(it) == id }
            ?.takeIf { targetPackage != null && it.topActivity?.packageName == targetPackage }
    }.getOrNull()

    // A stopped or hidden task can still be the top task of the display.
    @Synchronized
    fun isTarget(id: Int, pkg: String? = null): Boolean {
        if (!owns(id) || (pkg != null && pkg != targetPackage)) return false
        if (!taskDisplayAvailable(active!!.display.state, independent)) return false
        val top = target(id) ?: return false
        return runCatching { top.javaClass.getField("isVisible").getBoolean(top) }.getOrDefault(false)
    }

    // Only a hint to wait, never permission to read or dispatch. Some devices
    // go through OFF before the independent display resumes in ambient mode.
    @Synchronized
    fun awaitTaskPower(id: Int, restore: Boolean): Boolean {
        if (!independent || !owns(id) || shell.getSystemService(PowerManager::class.java).isInteractive) return false
        val top = target(id) ?: return false
        val visible = runCatching { top.javaClass.getField("isVisible").getBoolean(top) }.getOrNull() ?: return false
        if (restore && !requestedPower && needsTaskPower(active!!.display.state, visible) &&
            shell.checkSelfPermission("android.permission.MANAGE_DISPLAYS") == PackageManager.PERMISSION_GRANTED) {
            // One display-specific request per task. No global power or keyguard calls.
            requestedPower = true
            try {
                val manager = Class.forName("android.hardware.display.IDisplayManager\$Stub")
                    .getMethod("asInterface", IBinder::class.java)
                    .invoke(null, ServiceManager.getService(Context.DISPLAY_SERVICE))
                val accepted = Class.forName("android.hardware.display.IDisplayManager")
                    .getMethod("requestDisplayPower", Integer.TYPE, Integer.TYPE)
                    .invoke(manager, id, Display.STATE_ON)
                Log.i(TAG, "Private task display power requested, accepted=$accepted")
            } catch (_: Exception) {
                Log.i(TAG, "Private display power request unavailable")
            }
        }
        return true
    }

    @Synchronized
    fun replaceSurface(id: Int, surface: Surface): Boolean {
        if (taskDisplay || !owns(id) || !surface.isValid) return false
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
        taskDisplay = false
        independent = false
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
