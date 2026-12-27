package com.supernova.agent

import android.app.Activity
import android.content.ComponentName
import android.graphics.PixelFormat
import android.media.ImageReader
import android.os.Bundle
import android.os.SystemClock
import kotlinx.coroutines.*

internal fun now() = SystemClock.elapsedRealtime()
internal class LabFailure(val code: String) : Exception()
internal fun Throwable.category() = when (this) {
    is LabFailure -> code
    is PlanFailure -> reason
    is TimeoutCancellationException -> "timeout"
    else -> javaClass.simpleName + "_" + stackTrace.firstOrNull { "supernova.agent" in it.className }?.lineNumber
}

internal interface LabBackend {
    suspend fun run(board: Trial, account: PlanAccount)
}

internal typealias Execute = suspend (Trial) -> Unit
internal typealias Batch = suspend (Execute) -> Unit
internal interface LiveBatch : LabBackend {
    suspend fun session(account: PlanAccount, batch: Batch)
}

class ScreenLab : PorterSessionTest() {
    private lateinit var args: Bundle
    override fun onCreate(arguments: Bundle?) {
        args = arguments ?: Bundle()
        super.onCreate(arguments)
    }

    private fun report(line: String) = sendStatus(1, Bundle().apply { putString("stream", "$line\n") })

    override fun onStart() {
        try {
            runBlocking { runLab() }
            finish(Activity.RESULT_OK, Bundle().apply { putString("stream","lab_finished") })
        } catch (e: Throwable) {
            finish(Activity.RESULT_CANCELED, Bundle().apply { putString("stream","lab_failed=" + e.category()) })
        }
    }

    private suspend fun alerts() {
        check(targetContext.unlocked() && targetContext.hasAlertAccess())
        val filter = NotificationFilter("com.kakao.talk", "")
        val history = NotificationHistory.get(targetContext)
        val listener = withTimeoutOrNull(3000) {
            while (AgentNotifications.current == null) delay(100)
            AgentNotifications.current
        }
        for (kind in listOf("active","history")) {
            if (kind == "active" && listener == null) { report("listener_unavailable"); continue }
            val times = mutableListOf<Long>()
            for (pass in 1..12) {
                check(targetContext.unlocked())
                val begin = System.nanoTime()
                val result = if (kind == "active") listener!!.list(filter, 5)
                    else history.search(filter, ToolCall(DeviceTool.NOTIFICATION_HISTORY,limit=5))
                times.add((System.nanoTime()-begin)/1000)
                val rows = result.optJSONArray("items")
                if (rows == null) { report(result.optString("error")); break }
                if (times.size==1) report("$kind hasResults="+(rows.length()>0))
                delay(100)
            }
            report("$kind micros="+times.joinToString(","))
        }
    }

    private suspend fun runLab() {
        val engine = requireNotNull(args.getString("engine"))
        if (engine=="alerts") return alerts()
        require(engine in setOf("local","rtc","check","labels","direct","production"))
        val active = PlanAccounts(targetContext).list().active ?: throw LabFailure("login_required")
        val account = when {
            engine == "rtc" -> active
            args.getString("terra") == "true" -> active.copy(model="gpt-6.1-terra")
            args.getString("luna") == "true" -> active.copy(model="gpt-6-luna")
            else -> active
        }
        if (!account.managed) throw LabFailure("need_codex")
        val first = args.getString("first")?.toInt() ?: 0
        val count = args.getString("count")?.toInt() ?: 3
        if (args.getString("task")=="talk") {
            require(engine in setOf("rtc","labels") && count in 1..6)
            val device = TalkDisplay(targetContext,uiAutomation,args)
            delay(300)
            val mode = device.delivery
            require(mode in setOf("periodic","changes","direct","text","compact","blank","lite"))
            require(engine=="rtc" || mode=="periodic")
            if (args.getString("meter")=="true") {
                val meter = LabMeter()
                val result = meter.run { measure(device,engine,account,36 until 36+count,meter) }
                report(result.put("delivery",mode).toString())
            } else measure(device,engine,account,36 until 36+count)
            return
        }
        val production = engine == "production"
        if (production) require(first == 0 && count == 1 && args.getString("share") == "approved")
        val calc = first==26
        require(first>=0 && count in 1..26 && first+count <= (if (calc) 36 else 26))
        if (calc) require(engine in setOf("labels","rtc","direct"))
        if (engine=="direct") require(calc)
        report("model="+account.model.ifEmpty { "default" })
        val start = now()
        val trees = production && args.getString("probe") == "trees"
        val porter = if (trees || (production && args.getString("externalStarter") == "true")) {
            // Using Instrumentation.getUiAutomation here would compete with Porter's own connection.
            check(SessionProvider.connectedSession() == null)
            report("awaiting_porter")
            checkNotNull(awaitSession(true))
        } else startSession()
        try {
            val bound = now()
            check(porter.serverUid == 2000)
            if (trees) {
                PorterTreeProbe.run(targetContext, context, account, porter, ::report)
                return
            }
            if (production && args.getString("probe") in setOf("phone", "phone-local")) {
                report(PhonePorterProbe.run(targetContext, context, account, porter, args.getString("probe") == "phone"))
                return
            }
            val target = if (calc) ComponentName(CALC,"$CALC.Calculator") else ComponentName(context,LabBoard::class.java)
            if (production && args.getString("probe") != "compact") {
                report(SkydiveProbe.live(targetContext, account, target, args.getString("probe") ?: "tap", porter))
                return
            }
            ImageReader.newInstance(720,1280,PixelFormat.RGBA_8888,3).use { reader ->
                // Keep the virtual display's producer running during network waits.
                // Calculator pixels are discarded locally, including transition frames.
                if (calc) reader.setOnImageAvailableListener({ source ->
                    try { source.acquireLatestImage()?.close() } catch (_: IllegalStateException) { /* closing */ }
                }, android.os.Handler(android.os.Looper.getMainLooper()))
                val id = porter.openPreview(target,reader.surface,false)
                if (id <= 0) throw LabFailure("open_$id")
                try {
                    val device = TestDisplay(targetContext,porter,reader,id,target.packageName,uiAutomation)
                    if (engine=="labels" || calc) device.enableLabels()
                    if (calc) device.awaitPage(false) else device.waitFor(0,0)
                    report("porterMs=${bound-start} firstBoardMs=${now()-bound}")
                    delay(500)
                    if (production) {
                        val mode = args.getString("probe") ?: "tap"
                        report(SkydiveProbe.run(device, account, target, id, mode))
                    } else measure(device,engine,account,first until first+count)
                } finally { porter.closePreview(id) }
            }
        } finally {
            porter.stop()
            awaitSession(false)
        }
    }

    private suspend fun measure(device: LabDisplay, engine: String, account: PlanAccount, range: IntRange, meter: LabMeter? = null) {
        val warm = args.getString("warm")=="true"
        val fast = args.getString("fast")=="true"
        val live = if (engine=="rtc") Class.forName("com.supernova.agent.LivePlanner")
            .getDeclaredConstructor().newInstance() as LiveBatch else null
        var failed = false
        for (group in if (warm) listOf(range) else range.map { it..it }) {
            device.reset(group.first)
            val started = now()
            // Cancel the owner of managed(), not just a child blocked on the RPC pipe.
            val owner = currentCoroutineContext().job
            val batch: Batch = { execute ->
                for (i in group) {
                    if (i != group.first) device.reset(i)
                    if (i==group.first+1) meter?.beginWarm()
                    val trial = Trial(device,i)
                    if (i==group.first) trial.start = started
                    val watchdog = if (engine=="labels") CoroutineScope(currentCoroutineContext()).launch {
                        delay(20000)
                        owner.cancel(CancellationException("deadline"))
                    } else null
                    var status = "ok"
                    try {
                        withTimeout(20000) {
                            execute(trial)
                            if (!trial.complete) throw LabFailure("incomplete")
                        }
                    } catch (e: Exception) {
                        status = if (e is CancellationException) "timeout" else e.category()
                    } finally { watchdog?.cancel() }
                    report(trial.result(engine,status).put("warm",i!=group.first)
                        .put("model",when(engine) { "rtc" -> "skydive"; "direct" -> "direct"; else -> account.model })
                        .put("fast",fast).toString())
                    trial.close()
                    if (status!="ok") { failed=true; break }
                }
            }
            when (engine) {
                "direct" -> batch { trial ->
                    trial.ready = now()-trial.start
                    trial.tapName("Unit converter")
                    if (device.description!="ac to m²") throw LabFailure("units")
                    trial.tapName("Back")
                }
                "labels" -> CodexEngine.managed(targetContext,25000L*group.count(),session=account.session) { rpc,dir ->
                    batch { LabelPlanner.execute(it,account,rpc,dir,fast) }
                }
                "rtc" -> live!!.session(account,batch)
                "local" -> batch { LocalPlanner.run(it,account) }
                else -> batch { trial ->
                    CodexEngine.managed(targetContext,session=account.session) { rpc,_ ->
                        trial.ready = now()-trial.start
                        report("catalog="+rpc.models().joinToString(",") { it.slug })
                    }
                    trial.tap(360,700)
                }
            }
            if (failed) break
        }
    }
}
