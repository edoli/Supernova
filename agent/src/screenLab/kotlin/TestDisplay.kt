package com.supernova.agent

import android.app.UiAutomation
import android.content.Context
import android.graphics.*
import android.media.ImageReader
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.accessibilityservice.AccessibilityServiceInfo
import kotlinx.coroutines.*
import org.json.JSONObject

internal const val CALC = "com.sec.android.app.popupcalculator"

internal interface LabDisplay {
    val context: Context
    val description: String
    fun verify()
    fun targets(): Map<String,Rect>
    suspend fun reset(trial: Int)
    suspend fun click(x: Int,y: Int)
    suspend fun awaitPage(detail: Boolean)
    fun drawPage(c: Canvas, done: Boolean)
}

internal class TestDisplay(override val context: Context, private val server: IPorterSession,
    private val reader: ImageReader, private val id: Int, private val pkg: String,
    private val automation: UiAutomation) : LabDisplay {
    fun enableLabels() {
        val info = automation.serviceInfo
        info.flags = info.flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
            AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        automation.serviceInfo = info
    }

    override fun verify() {
        if (!context.unlocked()) throw LabFailure("locked")
        if (id <= 0 || !server.isPreviewTarget(id)) throw LabFailure("scope")
    }

    private fun visit(block: (AccessibilityNodeInfo) -> Unit) {
        verify()
        val window = automation.windowsOnAllDisplays[id]?.singleOrNull {
            it.type == AccessibilityWindowInfo.TYPE_APPLICATION
        } ?: throw LabFailure("window")
        fun walk(node: AccessibilityNodeInfo) {
            if (!node.refresh()) throw LabFailure("stale")
            if (node.packageName?.toString() != pkg || node.isPassword) throw LabFailure("scope")
            if (node.isVisibleToUser && node.isEnabled) block(node)
            repeat(node.childCount) { node.getChild(it)?.let(::walk) }
        }
        walk(window.root ?: throw LabFailure("root"))
    }

    // Never export the user's formula, numeric values or screenshots.
    private val ids = mapOf("calc_handle_btn_converter" to "Unit converter",
        "converter_btn_back" to "Back", "converter_pager_tv_1" to "ac", "converter_pager_tv_2" to "m²")
    private var page = emptyMap<String,Rect>()
    override var description = ""
        private set

    private fun calculatorPage(): Map<String,Rect> {
        check(pkg==CALC)
        val data = mutableMapOf<String,Rect>()
        visit { node ->
            val key = node.viewIdResourceName?.substringAfterLast('/') ?: return@visit
            val name = ids[key] ?: return@visit
            if (name in data) throw LabFailure("ambiguous")
            if (key.startsWith("converter_pager_") && node.text?.toString()!=name) throw LabFailure("units")
            data[name] = Rect().also(node::getBoundsInScreen)
        }
        return data
    }

    override suspend fun awaitPage(detail: Boolean) = withTimeout(4000) {
        val names = if (detail) setOf("Back","ac","m²") else setOf("Unit converter")
        var previous = emptyMap<String,Rect>()
        var changedAt = now()
        while (true) {
            val data = try { calculatorPage() } catch(e: LabFailure) {
                if (e.code !in listOf("window","root","stale")) throw e
                emptyMap()
            }
            // A new accessibility tree may still slide into place during a transition.
            if (data != previous) {
                previous = data
                changedAt = now()
            }
            // During a slide Android may return a stable but off-display destination.
            val fits = data.values.all { !it.isEmpty && Rect(0,0,720,1280).contains(it) }
            val toolbar = if (detail) (data["Back"]?.centerX() ?: 720) < 180
                else (data["Unit converter"]?.centerX() ?: 0) > 360
            if (data.keys==names && fits && toolbar && now()-changedAt >= 100) {
                description = if (detail) "ac to m²" else ""
                page = data.filterKeys { it=="Back" || it=="Unit converter" }
                return@withTimeout
            }
            delay(20)
        }
    }

    override fun drawPage(c: Canvas, done: Boolean) {
        c.drawColor(Color.WHITE)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.textAlign = Paint.Align.CENTER
        p.textSize = 42f
        c.drawText(if (done) "Complete" else description.ifEmpty { "Calculator" },360f,400f,p)
        if (!done) for ((name,rect) in page) {
            p.color = Color.rgb(25,72,170)
            c.drawRect(rect,p)
            p.color = Color.WHITE
            p.textSize = 25f
            c.drawText(if (name=="Back") "←" else "⇄",rect.exactCenterX(),rect.exactCenterY()+9,p)
            p.color = Color.BLACK
            c.drawText(name,rect.exactCenterX(),rect.bottom+38f,p)
        }
    }

    override fun targets(): Map<String,Rect> {
        if (pkg==CALC) return page
        description = ""
        val targets = mutableMapOf<String,Rect>()
        visit { node ->
            val name = node.contentDescription?.toString() ?: return@visit
            if (name.isBlank()) return@visit
            if (!node.isClickable) description = name
            else {
                if (name in targets) throw LabFailure("ambiguous")
                targets[name] = Rect().also(node::getBoundsInScreen)
            }
        }
        if (targets.isEmpty()) throw LabFailure("empty")
        return targets
    }

    private var seen = -1
    override suspend fun reset(trial: Int) {
        verify()
        if (pkg==CALC) return awaitPage(false)
        check(server.previewText(id, ('a'+trial).toString()))
        waitFor(trial,0)
    }

    suspend fun waitFor(trial: Int, step: Int) = withTimeout(5000) {
        while (true) {
            reader.acquireLatestImage()?.use { image ->
                val p = image.planes.first()
                val offset = p.rowStride * 140 + p.pixelStride * 360
                fun channel(n: Int) = p.buffer.get(offset+n).toInt() and 255
                seen = Color.rgb(channel(0),channel(1),channel(2))
            }
            if (seen == LabBoard.mark(trial,step)) return@withTimeout
            if (step > 0 && seen == LabBoard.mark(trial,4)) throw LabFailure("wrong")
            delay(8)
        }
    }

    override suspend fun click(x: Int,y: Int) {
        verify()
        if (pkg==CALC) {
            val key = page.entries.singleOrNull { it.value.contains(x,y) } ?: throw LabFailure("outside")
            val live = calculatorPage()[key.key] ?: throw LabFailure("missing")
            if (!live.contains(x,y)) throw LabFailure("moved")
        } else if (x !in 80..640 || y !in 340..1060) throw LabFailure("outside")
        val action = DisplayStep("tap",x,y,0,0,"",Effect.NAVIGATE,"test",true)
        if (!action.perform(server,id,pkg)) throw LabFailure("input")
    }
}

internal class Trial(val device: LabDisplay, val index: Int) {
    val goal = if (device is TalkDisplay) device.request else if (index>=26) "Open 'Unit converter' and tap the Back button if it shows acres to square meters. Click the blue icons above the labels."
        else if (index>=18) LabBoard.request(index) else when (index%3) {
            0 -> "Tap Apple once."
            1 -> "Tap Mango, then Pear, then Apple. Buttons stay in place."
            else -> "Tap Pear three times. Buttons move after each tap. Find Pear again each time."
        }
    val scale = (device as? TalkDisplay)?.scale ?: 1
    val bitmap = Bitmap.createBitmap(720/scale,1280/scale,Bitmap.Config.ARGB_8888)
    init { if (index>=26) device.drawPage(Canvas(bitmap),false) else LabBoard.paint(Canvas(bitmap),index,0) }
    var start = now()
    var ready = -1L
    var first = -1L
    var total = -1L
    var calls = 0
    var inputs = 0
    var step = 0
    var frames = 0
    var streamed = 0
    var dispatch = 0L
    val complete get() = step == LabBoard.count(index)
    suspend fun tapName(name: String) {
        val r = device.targets().getValue(name)
        tap(r.centerX(),r.centerY())
    }
    suspend fun tap(x: Int,y: Int) {
        check(!complete)
        val begin = now()
        inputs++
        device.click(x,y)
        if (index>=26) device.awaitPage(step==0) else (device as TestDisplay).waitFor(index,step+1)
        val time = now()
        dispatch += time-begin
        if (step == 0) first = time-start
        step++
        if (complete) total = time-start
        if (index>=26) device.drawPage(Canvas(bitmap),complete) else LabBoard.paint(Canvas(bitmap),index,step)
    }
    fun result(engine: String,status: String) = JSONObject().put("engine",engine).put("case",index)
        .put("status",status).put("ready",ready).put("first",first).put("total",total)
        .put("elapsed",now()-start).put("steps",step).put("inputs",inputs).put("calls",calls)
        .put("frames",frames).put("dispatch",dispatch).put("streamed",streamed)
    fun close() = bitmap.recycle()
}
