package com.supernova.agent

import android.graphics.Rect
import android.os.RemoteException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The grant is fixed before the first read. Never rebind it to a replacement server. */
internal class PorterTreeReader(
    private val run: RunSession,
    private val display: Int,
    private val server: IPorterSession
) {
    private var requested = false
    private val guard = object : IFileCheck.Stub() {
        override fun active() = run.ownsScreen() && run.task.image &&
            (if (run.onPhone) display == 0 else display > 0) && SessionProvider.connectedSession() === server
    }

    suspend fun snapshot(area: Rect?): UiSnapshot? = withContext(Dispatchers.IO) {
        if (!guard.active() || (display == 0) != (area != null)) throw PlanFailure("scope")
        requested = true
        val wire = try {
            server.screenTree(display, run.task.app.packageName, area, guard)
        } catch (_: RemoteException) {
            null // A server from an earlier version may not support reading UI trees.
        }
        if (!guard.active()) throw PlanFailure("scope")
        if (wire == null) return@withContext null
        wire.getString("blocked")?.let { throw PlanFailure(if (it == "sensitive") it else "scope") }
        try { uiSnapshotFromWire(wire) } catch (_: IllegalArgumentException) { throw PlanFailure("scope") }
    }

    fun release() {
        if (!requested) return
        requested = false
        runCatching { server.releaseScreenTree(guard) }
    }
}
