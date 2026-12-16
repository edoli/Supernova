package com.supernova.agent

import android.app.ActivityManager
import android.app.ActivityOptions
import android.app.IActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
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
    fun open(activity: ComponentName, output: Surface): Int {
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

        val intent = Intent.makeMainActivity(activity).addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK or
                Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
        )
        val displays = shell.getSystemService(DisplayManager::class.java)
        // A private display destroys its tasks on removal. Never mirror the phone or request secure content.
        val display = checkNotNull(displays.createVirtualDisplay(
            "Supernova Agent preview", IPorterSession.PREVIEW_WIDTH, IPorterSession.PREVIEW_HEIGHT,
            IPorterSession.PREVIEW_DPI, output, DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
        ))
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

    @Synchronized
    fun input(displayId: Int, send: PreviewInput.() -> Boolean): Boolean {
        if (!owns(displayId)) return false
        return controller?.send() == true
    }

    private fun owns(id: Int) = id > 0 && active?.display?.let { it.isValid && it.displayId == id } == true

    // The app only needs a yes/no answer for its own private display, never the task list.
    @Synchronized
    @Suppress("DEPRECATION")
    fun isTarget(id: Int): Boolean {
        if (!owns(id)) return false
        return runCatching {
            val tasks = shell.getSystemService(ActivityManager::class.java).getRunningTasks(100)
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
        const val TAG = "SupernovaPorter"
    }
}
