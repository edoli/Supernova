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

    @Synchronized
    fun open(activity: ComponentName, output: Surface): Int {
        check(active == null) { "A preview is already running" }
        require(output.isValid)
        val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            .setPackage(activity.packageName)
        val allowed = shell.packageManager.queryIntentActivities(main, 0).any {
            val info = it.activityInfo
            info.packageName == activity.packageName && info.name == activity.className &&
                info.exported && info.enabled && info.permission.isNullOrEmpty()
        }
        require(allowed && activity.packageName != BuildConfig.APPLICATION_ID) { "Invalid launcher entry" }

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
            active = display
            Log.i(TAG, "Opened private preview $id")
            return id
        } finally {
            if (active !== display) display.release()
        }
    }

    @Synchronized
    fun close(displayId: Int) {
        if (active?.display?.displayId == displayId) release()
    }

    @Synchronized
    fun release() {
        val display = active ?: return
        active = null
        display.release()
        Log.i(TAG, "Closed private preview")
    }

    private companion object {
        const val TAG = "SupernovaPorter"
    }
}
