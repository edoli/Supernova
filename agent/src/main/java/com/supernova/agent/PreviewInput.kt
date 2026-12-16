package com.supernova.agent

import android.content.Context
import android.hardware.input.InputManager
import android.os.SystemClock
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent

/** Shell process only. A controller belongs to one private display for its whole lifetime. */
internal class PreviewInput(context: Context, private val display: Int, private val uid: Int) {
    private val manager by lazy { context.getSystemService(InputManager::class.java) }
    private var down: Long? = null

    // These framework entry points are available to the shell, outside the public app SDK.
    // Require display routing. Never retry a failed operation on the default display.
    private fun send(event: InputEvent): Boolean {
        if (display <= 0) return false
        return try {
            route.invoke(event, display)
            if (destination.invoke(event) != display) return false
            val inject = injector
            if (inject.parameterCount == 3) inject.invoke(manager, event, 1, uid) == true
            else inject.invoke(manager, event, 1) == true
        } catch (e: Exception) {
            android.util.Log.w("SupernovaPorter", "Private display input unavailable: ${(e.cause ?: e).javaClass.simpleName}")
            false
        }
    }

    fun touch(action: Int, x: Float, y: Float): Boolean {
        if (x !in 0f..(IPorterSession.PREVIEW_WIDTH - 1f) ||
            y !in 0f..(IPorterSession.PREVIEW_HEIGHT - 1f)) return false
        val now = SystemClock.uptimeMillis()
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                cancel()
                down = now
            }
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (down == null) return false
            else -> return false
        }
        val event = MotionEvent.obtain(down ?: now, now, action, x, y, 0)
        event.source = InputDevice.SOURCE_TOUCHSCREEN
        return try {
            val sent = send(event)
            if (!sent || action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) down = null
            sent
        } finally {
            event.recycle()
        }
    }

    fun cancel() {
        if (down != null) touch(MotionEvent.ACTION_CANCEL, 0f, 0f)
    }

    fun key(code: Int): Boolean {
        if (code != KeyEvent.KEYCODE_BACK && code != KeyEvent.KEYCODE_ENTER && code != KeyEvent.KEYCODE_DEL) return false
        val now = SystemClock.uptimeMillis()
        val event = KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD,
            0, 0, InputDevice.SOURCE_KEYBOARD)
        return send(event) && send(KeyEvent.changeAction(event, KeyEvent.ACTION_UP))
    }

    fun type(value: String): Boolean {
        if (value.length !in 1..256 || value.any { it.code !in 32..126 }) return false
        val events = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(value.toCharArray())
            ?: return false
        return events.all(::send)
    }

    private companion object {
        val route by lazy { InputEvent::class.java.getMethod("setDisplayId", Integer.TYPE) }
        val destination by lazy { InputEvent::class.java.getMethod("getDisplayId") }
        val injector by lazy {
            val api = InputManager::class.java
            try {
                api.getMethod("injectInputEvent", InputEvent::class.java, Integer.TYPE, Integer.TYPE)
            } catch (_: NoSuchMethodException) {
                api.getMethod("injectInputEvent", InputEvent::class.java, Integer.TYPE)
            }
        }
    }
}
