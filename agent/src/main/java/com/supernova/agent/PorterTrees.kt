package com.supernova.agent

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.UiAutomation
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.view.accessibility.AccessibilityWindowInfo

/**
 * Porter process only. One on-demand, read-only connection for one approved run.
 * Never connect without FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES: the launcher and
 * the user's other services must keep working while an app is being inspected.
 */
internal class PorterTrees {
    private var automation: UiAutomation? = null
    private var owner: IBinder? = null
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val expired = Runnable { close() }
    private val died = IBinder.DeathRecipient { main.post(expired) }

    @Suppress("PrivateApi")
    private fun connect(token: IBinder): UiAutomation {
        automation?.let { return it }
        val connection = Class.forName("android.app.UiAutomationConnection").getConstructor().newInstance()
        val ui = UiAutomation::class.java.getConstructor(Looper::class.java,
            Class.forName("android.app.IUiAutomationConnection")).newInstance(Looper.getMainLooper(), connection)
        // Resolve disconnect before acquiring the system automation slot.
        UiAutomation::class.java.getMethod("disconnect")
        token.linkToDeath(died, 0)
        owner = token
        automation = ui
        UiAutomation::class.java.getMethod("connect", Integer.TYPE)
            .invoke(ui, UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        ui.serviceInfo = ui.serviceInfo.apply {
            flags = AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        return ui
    }

    @Synchronized
    fun read(displayId: Int, pkg: String, area: Rect?, check: IFileCheck, target: () -> Boolean): Bundle? {
        if (Process.myUid() != 2000 || Build.VERSION.SDK_INT < 34) return null
        val token = check.asBinder()
        if (owner != null && owner != token) return null
        try {
            if (!check.active() || !target()) return blocked("scope")
            val ui = connect(token)
            main.removeCallbacks(expired)
            main.postDelayed(expired, 15_000)
            if (!ui.clearCache()) return null
            val windows = ui.windowsOnAllDisplays[displayId] ?: return null
            val window = windows.singleOrNull { it.isFocused } ?: return null
            if (window.displayId != displayId || window.type != AccessibilityWindowInfo.TYPE_APPLICATION) return null
            val root = window.root ?: return null
            if (root.windowId != window.id || root.packageName?.toString() != pkg) return blocked("scope")
            val result = UiTrees.read(root, displayId, pkg, area, windows = windows)?.toWire()
            return if (check.active() && target()) result else blocked("scope")
        } catch (e: PlanFailure) {
            return blocked(e.reason)
        } catch (_: Exception) {
            close()
            return null
        } catch (_: LinkageError) {
            close()
            return null
        }
    }

    private fun blocked(reason: String) = Bundle().apply { putString("blocked", reason) }

    @Synchronized
    fun release(token: IBinder) {
        if (token == owner) close()
    }

    @Synchronized
    fun close() {
        val ui = automation ?: return
        automation = null
        main.removeCallbacks(expired)
        runCatching { owner?.unlinkToDeath(died, 0) }
        owner = null
        runCatching { UiAutomation::class.java.getMethod("disconnect").invoke(ui) }
    }
}
