package com.supernova.agent

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Point
import android.graphics.Rect
import android.hardware.HardwareBuffer
import android.hardware.display.DisplayManager
import android.hardware.input.InputManager
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.ServiceManager
import android.os.SystemClock
import android.view.InputDevice
import android.view.InputEvent
import android.view.MotionEvent
import android.view.WindowManager

/**
 * Shell process only. Display zero has a separate, package-scoped API. It never accepts a
 * display ID, standalone DOWN/UP, unscoped key events or a command string from the client.
 */
internal class PorterPhone(private val shell: Context) {
    private data class Target(val uid: Int, val window: String, val area: Rect, val frame: Rect)

    private val power by lazy { shell.getSystemService(PowerManager::class.java) }
    private val activity by lazy { shell.getSystemService(ActivityManager::class.java) }
    private val input by lazy { shell.getSystemService(InputManager::class.java) }
    private val wm by lazy { ServiceManager.getService(Context.WINDOW_SERVICE) }
    // app_process has no ApplicationSharedMemory on Android 17. Use the system services
    // directly, without WindowManagerGlobal or KeyguardManager's application caches.
    private val windowsApi by lazy { Class.forName("android.view.IWindowManager") }
    private val windowsService by lazy { service(windowsApi, wm) }
    private val trustApi by lazy { Class.forName("android.app.trust.ITrustManager") }
    private val trustService by lazy { service(trustApi, ServiceManager.getService("trust")) }
    private val isLocked by lazy { windowsApi.getMethod("isKeyguardLocked") }
    private val deviceLocked by lazy {
        trustApi.methods.single { it.name == "isDeviceLocked" && it.parameterCount in 1..2 }
    }
    private fun service(api: Class<*>, binder: IBinder) = Class.forName(api.name + "\$Stub")
        .getMethod("asInterface", IBinder::class.java).invoke(null, binder)
    private val inject by lazy {
        InputManager::class.java.getMethod("injectInputEvent", InputEvent::class.java, Integer.TYPE, Integer.TYPE)
    }
    private val route by lazy { InputEvent::class.java.getMethod("setDisplayId", Integer.TYPE) }
    private val destination by lazy { InputEvent::class.java.getMethod("getDisplayId") }
    private val user by lazy { ActivityManager::class.java.getMethod("getCurrentUser") }

    private fun unlocked(): Boolean {
        if (!power.isInteractive || isLocked.invoke(windowsService) != false) return false
        return if (deviceLocked.parameterCount == 2) deviceLocked.invoke(trustService, 0, 0) == false
            else deviceLocked.invoke(trustService, 0) == false
    }

    @Suppress("DEPRECATION")
    private fun target(pkg: String): Target? {
        if (Build.VERSION.SDK_INT < 34 || !PorterCommands.validPackage(pkg) ||
            pkg == BuildConfig.APPLICATION_ID || !unlocked() || user.invoke(null) != 0) return null
        val task = activity.getRunningTasks(1).firstOrNull() ?: return null
        if (task.topActivity?.packageName != pkg || task.javaClass.getField("displayId").getInt(task) != 0 ||
            task.javaClass.getField("userId").getInt(task) != 0 || !task.javaClass.getField("isFocused").getBoolean(task) ||
            task.javaClass.getMethod("getWindowingMode").invoke(task) != 1) return null
        val pm = shell.packageManager
        val uid = pm.getPackageUid(pkg, 0)
        if (uid !in 10000..19999 || pm.getPackagesForUid(uid)?.singleOrNull() != pkg ||
            pm.getLaunchIntentForPackage(pkg) == null) return null
        val display = shell.getSystemService(DisplayManager::class.java).getDisplay(0) ?: return null
        val size = Point().also(display::getRealSize)
        if (size.x <= 0 || size.y <= 0 || size.x.toLong() * size.y > 12_000_000) return null

        // Task visibility alone cannot detect a notification, keyboard, or secure dialog.
        // Ask WMS for visible windows in z order. Never persist or return the diagnostic text.
        val (read, write) = ParcelFileDescriptor.createPipe()
        val windows = ParcelFileDescriptor.AutoCloseInputStream(read).use { stream ->
            write.use { wm.dumpAsync(it.fileDescriptor, arrayOf("visible")) }
            stream.bufferedReader().useLines { lines ->
                val visible = ArrayList<PhoneWindow>()
                var item: PhoneWindow? = null
                for (line in lines) {
                    if (line.startsWith("  Window #")) {
                        if (visible.size >= 128) return null
                        item = PhoneWindow(line.substringAfter("Window{", "").substringBefore(" "))
                        visible.add(item)
                    } else item?.accept(line.trim())
                }
                visible
            }
        }
        val cover = mutableListOf<Rect>()
        val safe = Rect(0, 0, size.x, size.y)
        for (w in windows) {
            if (w.display == null) return null
            if (w.display != 0) continue
            val frame = w.frame ?: return null
            if (frame.isEmpty) continue
            if (w.pkg == pkg && w.uid == uid && w.application) {
                val flags = w.flags ?: return null
                if (!w.visible || w.token.isBlank() || flags and WindowManager.LayoutParams.FLAG_SECURE != 0 ||
                    flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE != 0 ||
                    !safe.intersect(frame) || safe.width() < size.x * 3 / 4 || safe.height() < size.y / 2 ||
                    cover.any { Rect.intersects(safe, it) } || !unlocked()) return null
                return Target(uid, w.token, safe, frame)
            }
            // Exclude bar surfaces and narrow edge gesture handlers even when transparent.
            // Any other window over the app interior (including same-package dialogs) blocks access.
            if (!w.trimEdge(safe, size)) cover.add(frame)
        }
        return null
    }

    @Synchronized
    // A null area is a scope refusal. An empty rectangle is reserved for an unavailable
    // platform API so the client can use its own service without requesting screenshots.
    fun area(pkg: String, window: Rect? = null): Rect? = guarded(onError = Rect()) {
        target(pkg)?.let { current ->
            window?.set(current.frame)
            current.area
        }
    }

    @Synchronized
    fun capture(pkg: String, area: Rect): Bitmap? = guarded {
        val current = target(pkg)?.takeIf { it.area == area } ?: return@guarded null
        val bitmap = captureUid(current) ?: return@guarded null
        if (target(pkg) != current || bitmap.width != area.width() || bitmap.height != area.height()) {
            bitmap.recycle()
            return@guarded null
        }
        bitmap
    }

    // Use Android's per-UID layer filter and crop at the source. Secure and protected
    // buffers remain excluded. Never fall back to a full-display screencap.
    @android.annotation.SuppressLint("PrivateApi", "NewApi")
    private fun captureUid(target: Target): Bitmap? {
        val api = try { Class.forName("android.window.ScreenCaptureInternal") }
            catch (_: ClassNotFoundException) { Class.forName("android.window.ScreenCapture") }
        val builder = Class.forName(api.name + "\$CaptureArgs\$Builder")
        val args = builder.getConstructor().newInstance()
        builder.getMethod("setUid", java.lang.Long.TYPE).invoke(args, target.uid.toLong())
        builder.getMethod("setSourceCrop", Rect::class.java).invoke(args, target.area)
        val capture = builder.getMethod("build").invoke(args)
        val callback = api.getMethod("createSyncCaptureListener")
        val listener = callback.invoke(null)
        val method = windowsApi.getMethod("captureDisplay", Integer.TYPE,
            Class.forName(api.name + "\$CaptureArgs"), Class.forName(api.name + "\$ScreenCaptureListener"))
        method.invoke(windowsService, 0, capture, listener)
        val shot = callback.returnType.getMethod("getBuffer").invoke(listener) ?: return null
        val buffer = shot.javaClass.getMethod("getHardwareBuffer").invoke(shot) as? HardwareBuffer ?: return null
        return buffer.use {
            if (shot.javaClass.getMethod("containsSecureLayers").invoke(shot) != false) return null
            val hardware = shot.javaClass.getMethod("asBitmap").invoke(shot) as? Bitmap ?: return null
            try { hardware.asShared() } finally { hardware.recycle() }
        }
    }

    @Synchronized
    fun gesture(pkg: String, area: Rect, kind: String, x: Int, y: Int, endX: Int, endY: Int,
                owner: IFileCheck): Boolean = guarded {
        if (!area.contains(x, y) || !owner.active() || kind !in setOf("tap", "hold", "swipe") ||
            (kind == "swipe" && !area.contains(endX, endY))) return@guarded false
        val current = target(pkg)?.takeIf { it.area == area } ?: return@guarded false
        val start = SystemClock.uptimeMillis()
        fun send(action: Int, progress: Float): Boolean {
            val at = if (kind == "swipe") progress else 0f
            val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action,
                x + (endX - x) * at, y + (endY - y) * at, 0)
            try {
                event.source = InputDevice.SOURCE_TOUCHSCREEN
                route.invoke(event, 0)
                return destination.invoke(event) == 0 && inject.invoke(input, event, 1, current.uid) == true
            } finally { event.recycle() }
        }
        if (!owner.active() || !unlocked() || !send(MotionEvent.ACTION_DOWN, 0f)) return@guarded false
        var done = false
        try {
            val steps = when (kind) { "hold" -> 13; "swipe" -> 16; else -> 1 }
            for (i in 1..steps) {
                Thread.sleep(when (kind) { "hold" -> 50L; "swipe" -> 18L; else -> 55L })
                if (!unlocked() || !owner.active()) return@guarded false
                if (kind == "swipe" && !send(MotionEvent.ACTION_MOVE, i.toFloat() / steps)) return@guarded false
            }
            done = target(pkg) == current && owner.active() && send(MotionEvent.ACTION_UP, 1f)
            done
        } finally {
            if (!done) send(MotionEvent.ACTION_CANCEL, 0f)
        }
    } ?: false

    private inline fun <T> guarded(onError: T? = null, block: () -> T?): T? = try {
        block()
    } catch (error: Exception) {
        // OEM private APIs differ. Do not expose window contents or identifiers in diagnostics.
        val failure = error.cause ?: error
        val site = failure.stackTrace.take(8).joinToString(" ") { "${it.className}.${it.methodName}:${it.lineNumber}" }
        android.util.Log.w("SupernovaPorter", "Phone operation unavailable: ${failure.javaClass.simpleName} $site")
        onError
    }
}

private class PhoneWindow(val token: String) {
    var display: Int? = null
    var uid: Int? = null
    var pkg: String? = null
    var flags: Int? = null
    var frame: Rect? = null
    var visible = false
    var application = false
    private var bar = false
    private var transparent = false

    fun accept(line: String) {
        when {
            line.startsWith("mDisplayId=") -> display = line.substringAfter('=').substringBefore(' ').toIntOrNull()
            line.startsWith("mOwnerUid=") -> {
                uid = line.substringAfter('=').substringBefore(' ').toIntOrNull()
                pkg = line.substringAfter(" package=", "").substringBefore(' ')
            }
            line.startsWith("mAttrs=") -> {
                val type = line.substringAfter(" ty=", "").substringBefore(' ').substringBefore('}')
                application = type == "BASE_APPLICATION"
                bar = type in setOf("STATUS_BAR", "NAVIGATION_BAR", "NAVIGATION_BAR_PANEL")
                transparent = line.substringAfter(" alpha=", "").substringBefore(' ').toFloatOrNull() == 0f
            }
            line.startsWith("fl=") && flags == null ->
                flags = line.substringAfter('=').substringBefore(' ').removePrefix("0x").toUIntOrNull(16)?.toInt()
            line.startsWith("Frames:") -> {
                val bounds = FRAME.find(line)?.groupValues ?: return
                frame = Rect(bounds[1].toInt(), bounds[2].toInt(), bounds[3].toInt(), bounds[4].toInt())
            }
            line == "isVisible=true" -> visible = true
        }
    }

    fun trimEdge(area: Rect, size: Point): Boolean {
        val r = frame ?: return false
        if (!bar && !transparent) return false
        return when {
            r.left <= 0 && r.right >= size.x && r.bottom <= size.y / 5 -> { area.top = maxOf(area.top, r.bottom); true }
            r.left <= 0 && r.right >= size.x && r.top >= size.y * 4 / 5 -> { area.bottom = minOf(area.bottom, r.top); true }
            r.top <= 0 && r.bottom >= size.y && r.right <= size.x / 8 -> { area.left = maxOf(area.left, r.right); true }
            r.top <= 0 && r.bottom >= size.y && r.left >= size.x * 7 / 8 -> { area.right = minOf(area.right, r.left); true }
            else -> false
        }
    }

    private companion object {
        val FRAME = Regex(""" frame=\[(-?\d+),(-?\d+)]\[(-?\d+),(-?\d+)]""")
    }
}
