package com.supernova.agent

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.RemoteException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext

internal data class PhoneRegion(val crop: Rect, val window: Rect)

/** A physical display grant lasts for one run and is bound to the original Porter binder. */
internal class PhoneDisplay(
    private val context: Context,
    private val run: RunSession,
    private val server: IPorterSession = SessionProvider.connectedSession() ?: throw ToolStopped(R.string.preview_offline)
) {
    private val pkg = run.task.app.packageName

    fun connected() = SessionProvider.connectedSession() === server

    init {
        check(run.onPhone && run.task.image)
        if (Build.VERSION.SDK_INT < 34) unavailable()
    }

    private fun unavailable(): Nothing = throw ToolStopped(R.string.phone_porter_unavailable)

    private fun active() = RunSession.active === run && RunSession.ownsPhone(pkg) &&
        context.unlocked() && connected()

    private suspend fun <T> checked(block: (IFileCheck) -> T): T = withContext(Dispatchers.IO) {
        val job = currentCoroutineContext().job
        val guard = object : IFileCheck.Stub() {
            override fun active() = job.isActive && this@PhoneDisplay.active()
        }
        ensureActive()
        if (!active()) throw PlanFailure("scope")
        try {
            block(guard)
        } catch (_: RemoteException) {
            unavailable()
        } catch (_: SecurityException) {
            unavailable()
        }
    }

    /** Both coordinate spaces come from the same foreground window check. */
    suspend fun region(): PhoneRegion? = checked {
        val window = Rect()
        server.phoneRegion(pkg, window)?.let { area ->
            if (area.isEmpty) unavailable()
            if (area.left < 0 || area.top < 0 || !window.contains(area)) throw PlanFailure("scope")
            PhoneRegion(area, window)
        }
    }

    suspend fun area(): Rect? = region()?.crop

    suspend fun capture(area: Rect): Bitmap = checked { guard ->
        val raw = server.capturePhone(pkg, area) ?: unavailable()
        var keep = false
        try {
            if (!guard.active() || raw.width != area.width() || raw.height != area.height()) unavailable()
            ScreenFrames.pixels(raw).also { keep = it === raw }
        } finally {
            if (!keep) raw.recycle()
        }
    }

    /** Never retry an input: a lost reply does not tell us whether the tap was delivered. */
    suspend fun gesture(area: Rect, step: DisplayStep): Boolean = checked { guard ->
        if (step.kind !in setOf("tap", "hold", "swipe")) return@checked false
        fun x(value: Int) = project(value, IPorterSession.PREVIEW_WIDTH, area.left, area.right)
        fun y(value: Int) = project(value, IPorterSession.PREVIEW_HEIGHT, area.top, area.bottom)
        server.phoneGesture(pkg, area, step.kind, x(step.x), y(step.y),
            x(if (step.kind == "swipe") step.endX else step.x),
            y(if (step.kind == "swipe") step.endY else step.y), guard)
    }

    companion object {
        // Map the center of a normalized pixel into a half-open app rectangle.
        internal fun project(value: Int, extent: Int, start: Int, end: Int): Int {
            require(value in 0 until extent && start >= 0 && end > start)
            return start + ((2L * value + 1) * (end - start) / (2L * extent)).toInt()
        }
    }
}
