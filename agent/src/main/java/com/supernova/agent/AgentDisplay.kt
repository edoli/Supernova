package com.supernova.agent

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.graphics.createBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.nio.ByteBuffer

/** The display belongs to the turn. Observers never replace the producer surface or inject input. */
internal class AgentDisplay private constructor(
    private val context: Context, private val server: IPorterSession, private val task: ScreenTask,
    private val approvedWork: Boolean
) : VirtualControl {
    private val reader = ImageReader.newInstance(IPorterSession.PREVIEW_WIDTH, IPorterSession.PREVIEW_HEIGHT,
        PixelFormat.RGBA_8888, 3)
    private var frame: Image? = null
    private var lastFrameAt = 0L
    private var pixels: ByteBuffer? = null
    var version = 0L
        private set
    @Volatile override var display = -1
        private set

    fun owns(request: ScreenTask) = approvedWork && task === request && display > 0 &&
        task.approvedServer === server && SessionProvider.connectedSession() === server

    private fun permitted() = approvedWork || context.unlocked()

    override fun available() = display > 0 && frame != null && permitted() &&
        SessionProvider.connectedSession() === server

    override suspend fun isTarget(): Boolean {
        val id = display
        val before = version
        suspend fun visible() = display == id && available() &&
            withContext(Dispatchers.IO) { server.isPreviewTarget(id) } && available()
        if (visible()) return true
        if (!approvedWork || context.unlocked()) return false
        // Never use the last buffer from a stopped activity. Wait only for
        // this task, on its original private surface, within the turn deadline.
        return withTimeoutOrNull(2_500) {
            val started = SystemClock.elapsedRealtime()
            while (display == id && available()) {
                val restore = SystemClock.elapsedRealtime() - started >= 900
                if (!withContext(Dispatchers.IO) { server.awaitTaskPower(id, restore) }) break
                delay(100)
                if (version != before && visible()) return@withTimeoutOrNull true
            }
            false
        } ?: false
    }

    override suspend fun applyStep(step: DisplayStep, pkg: String): Boolean {
        if (pkg != task.app.packageName || !available()) return false
        val id = display
        return withContext(Dispatchers.IO) {
            display == id && server.isPreviewTarget(id) && permitted() &&
                SessionProvider.connectedSession() === server && step.perform(server, id, pkg)
        }
    }

    override fun capture() = copyFrame(null)

    // Only allocate/copy for an actual observation or a visible viewer. Row padding is device-dependent.
    fun copyFrame(reuse: Bitmap?): Bitmap? {
        val image = frame ?: return null
        if (!available()) return null
        val plane = image.planes.single()
        val width = image.width
        val height = image.height
        val row = width * 4
        if (plane.pixelStride != 4 || plane.rowStride < row) return null
        val source = plane.buffer.duplicate()
        source.rewind()
        val input = if (plane.rowStride == row) source else {
            val packed = pixels ?: ByteBuffer.allocateDirect(row * height).also { pixels = it }
            packed.clear()
            for (y in 0 until height) {
                val offset = y * plane.rowStride
                source.limit(offset + row)
                source.position(offset)
                packed.put(source)
            }
            packed.flip()
            packed
        }
        val bitmap = reuse ?: createBitmap(width, height)
        bitmap.copyPixelsFromBuffer(input)
        return bitmap
    }

    private suspend fun open() {
        reader.setOnImageAvailableListener({ source ->
            // Keep one latest image. The other two slots let acquireLatestImage drop stale frames.
            val next = source.acquireLatestImage() ?: return@setOnImageAvailableListener
            frame?.close()
            frame = next
            version++
            lastFrameAt = SystemClock.elapsedRealtime()
        }, Handler(Looper.getMainLooper()))
        val output = reader.surface
        fun launch(move: Boolean): Int = if (approvedWork) server.openTaskDisplay(task.app, output, move)
            else server.openPreview(task.app, output, move)
        // Assign in IO so a cancellation during openPreview still releases the returned display.
        withContext(Dispatchers.IO) {
            if (!permitted()) throw ToolStopped(R.string.tool_locked)
            display = launch(false)
            if (display == IPorterSession.PREVIEW_UNVERIFIED) throw ToolStopped(R.string.preview_unknown_stop)
            if (display == IPorterSession.PREVIEW_IN_USE) {
                if (!task.options.allowWindowMove) throw ToolStopped(R.string.preview_existing_stop)
                currentCoroutineContext().ensureActive()
                if (!permitted() || SessionProvider.connectedSession() !== server)
                    throw ToolStopped(R.string.preview_target_lost)
                display = launch(true)
            }
        }
        if (display <= 0) throw ToolStopped(R.string.preview_unavailable)
        val ready = withTimeoutOrNull(8000) {
            while (frame == null) delay(40)
            val first = SystemClock.elapsedRealtime()
            while (SystemClock.elapsedRealtime() - first < 1200 &&
                (SystemClock.elapsedRealtime() - first < 300 || SystemClock.elapsedRealtime() - lastFrameAt < 140))
                delay(40)
            true
        }
        if (ready != true) throw ToolStopped(R.string.frame_missing)
        if (!isTarget()) throw ToolStopped(R.string.preview_target_lost)
    }

    private suspend fun close() {
        val id = display
        display = -1
        try {
            if (id > 0) withContext(NonCancellable + Dispatchers.IO) {
                runCatching { server.closePreview(id) }
            }
        } finally {
            reader.setOnImageAvailableListener(null, null)
            frame?.close()
            frame = null
            reader.close()
        }
    }

    companion object {
        suspend fun <T> use(work: AgentWork, task: ScreenTask, block: suspend (AgentDisplay) -> T): T =
            use(work.context, task, work::showDisplay, block, work)

        suspend fun <T> use(context: Context, task: ScreenTask, show: (AgentDisplay?) -> Unit,
                            block: suspend (AgentDisplay) -> T): T = use(context, task, show, block, null)

        private suspend fun <T> use(context: Context, task: ScreenTask, show: (AgentDisplay?) -> Unit,
                                    block: suspend (AgentDisplay) -> T, work: AgentWork?): T {
            if (DisplayKeeper.held != null) throw ToolStopped(R.string.run_held)
            val server = SessionProvider.connectedSession() ?: throw ToolStopped(R.string.preview_offline)
            if (task.image && task.approvedServer !== server) throw ToolStopped(R.string.preview_offline)
            val approved = work != null && AgentWork.active === work && task.options.screen == TargetScreen.VIRTUAL &&
                task.image && task.approvedServer === server
            val display = AgentDisplay(context, server, task, approved)
            try {
                display.open()
                show(display)
                return block(display)
            } finally {
                try { show(null) } finally { display.close() }
            }
        }
    }
}

internal data class ScreenExecution(val result: RunResult, val actions: Int) {
    fun report(context: Context) = answer(listOf(
        context.getString(result.reason.title), context.getString(R.string.run_performed, actions), result.answer
    ).filter { it.isNotBlank() }.joinToString("\n"))

    // Only the result of the reviewed app operation crosses back to the chat.
    // Do not send screen frames, accessibility trees or raw input events to Codex.
    fun observation(app: Launchable, goal: String): JSONObject = JSONObject()
        .put("app", app.name).put("package", app.packageName).put("goal", goal)
        .put("status", result.reason.name.lowercase()).put("actions", actions).put("answer", result.answer)
}

internal suspend fun AgentWork.runScreen(task: ScreenTask): ScreenExecution {
    if (!SCREEN_AUTOMATION_ENABLED) throw ToolStopped(R.string.tool_not_granted)
    val run = RunSession(task, context, this)
    val actions = AutomationLoop(task.options)
    var reason = EndReason.FAILED
    return try {
        suspend fun execute(control: VirtualControl?) =
            ScreenRunner(context, run, control, ::screenProgress).execute(actions)
        val result = if (run.onPhone) execute(null) else AgentDisplay.use(this, task) { execute(it) }
        reason = result.reason
        ScreenExecution(result, actions.actions.size)
    } catch (e: kotlinx.coroutines.CancellationException) {
        reason = EndReason.CANCELLED
        throw e
    } catch (e: PlanFailure) {
        reason = when (e.reason) {
            "scope" -> EndReason.SCOPE
            "skydive_stale" -> EndReason.STALE
            "skydive_timeout" -> EndReason.TIMEOUT
            "sensitive", "skydive_blocked" -> EndReason.BLOCKED
            else -> EndReason.FAILED
        }
        throw e
    } finally {
        RunSettings(context).record(task, actions.actions, reason)
    }
}
