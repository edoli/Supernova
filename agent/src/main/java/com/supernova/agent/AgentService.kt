package com.supernova.agent

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.UUID

internal data class AgentState(val id: String, val chat: String, val turn: Turn?,
    val preview: Boolean = false, val waiting: Boolean = false, val retry: ScreenRetry? = null,
    val screenRequest: Boolean = false) {
    val running get() = turn?.state == "interactive"
}

/** One user-initiated turn. Only a resumed UI may handle a prompt. All transitions run on main. */
internal class AgentWork private constructor(
    val context: Context, private val chat: String, private val goal: String, val notifyResult: Boolean,
    val minutes: Int,
    private val action: suspend AgentWork.() -> JSONObject
) {
    val id = UUID.randomUUID().toString()
    private val user = Turn(id, goal, "interactive", System.currentTimeMillis(), null, context.getString(R.string.chat_processing))
    private var current = AgentState(id, chat, user)
    @Volatile var preview: AgentDisplay? = null
        private set
    var progressText: String? = null
        private set
    var receipt = ""
    var screenRequest = false
    var approvedLookup: ScreenRetry? = null
    var thread: ChatThread? = null
        private set
    var updateNotification: (() -> Unit)? = null
    private var job: Job? = null
    private var cancelled = false

    private fun publish(value: AgentState) {
        current = value
        updates.value = value
    }

    fun progress(text: String) {
        publish(current.copy(turn = user.copy(trace = text)))
    }

    fun screenProgress(text: String) {
        progressText = text
        progress(text)
        updateNotification?.invoke()
    }

    fun showDisplay(display: AgentDisplay?) {
        preview = display
        publish(current.copy(preview = display != null))
        updateNotification?.invoke()
    }

    suspend fun <T> ask(block: suspend AgentInteraction.() -> T): T {
        currentCoroutineContext().ensureActive()
        publish(current.copy(waiting = true))
        updateNotification?.invoke()
        return try {
            val ui = resumed.filterNotNull().first()
            ui.interact(block)
        } finally {
            publish(current.copy(waiting = false))
            updateNotification?.invoke()
        }
    }

    fun stop() {
        cancelled = true
        job?.cancel()
    }

    suspend fun execute() {
        job = currentCoroutineContext()[Job]
        var failure = 0
        try {
            if (cancelled) throw CancellationException()
            val response = action()
            currentCoroutineContext().ensureActive()
            response.report()
            val request = JSONObject().put("prompt", goal).put("mode", "chat")
            if (screenRequest) request.put("appControl", true)
            approvedLookup?.save(request)
            withContext(Dispatchers.IO) {
                Tasks(context).completed(chat, request, response, thread)
                thread = null
            }
        } catch (e: CancellationException) {
            failure = R.string.task_cancelled
            throw e
        } catch (e: ToolStopped) {
            failure = e.messageId
        } catch (e: PlanFailure) {
            failure = when (e.reason) {
                "sensitive" -> R.string.run_sensitive
                "scope" -> R.string.run_scope
                "run_busy" -> R.string.run_busy
                "run_alerts" -> R.string.run_alerts
                else -> planMessage(e.reason)
            }
        } catch (_: SecurityException) { failure = R.string.tool_permission_denied }
        catch (_: TooManyFiles) { failure = R.string.tool_too_large }
        catch (_: Exception) { failure = R.string.tool_failed }
        finally {
            try {
                thread?.let { pending ->
                    withContext(NonCancellable + Dispatchers.IO) { Tasks(context).abandon(pending) }
                }
            } finally { finish(failure) }
        }
    }

    fun finish(failure: Int) {
        if (active !== this) return
        job = null
        updateNotification = null
        active = null
        unviewed = id
        val error = if (failure == 0) null else user.copy(state = "error",
            trace = listOf(receipt, context.getString(failure)).filter { it.isNotBlank() }.joinToString("\n"))
        publish(AgentState(id, chat, error, retry = if (error != null) approvedLookup else null,
            screenRequest = screenRequest))
    }

    companion object {
        private val updates = MutableStateFlow<AgentState?>(null)
        val state = updates.asStateFlow()
        var unviewed: String? = null
            private set

        fun viewed(id: String) {
            if (id == unviewed) unviewed = null
        }

        val resumed = MutableStateFlow<AgentInteraction?>(null)
        @android.annotation.SuppressLint("StaticFieldLeak")
        var active: AgentWork? = null
            private set

        fun startChat(context: Context, chat: String, goal: String, account: PlanAccount,
            previous: String?, options: AgentOptions, lastId: String?, errorId: String?): Boolean {
            val prior = state.value
            return start(context, chat, goal, options.run.notify, options.run.minutes) {
                val objective = SkillChoice.mention(goal)?.let { goal.drop(it.length + 1).trim().ifEmpty { goal } } ?: goal
                val retry = if (ScreenRetry.requested(objective)) {
                    // Failed turns are transient. Never skip one to retrieve an older approval.
                    val tasks = Tasks(this.context)
                    val (latest, row) = withContext(Dispatchers.IO) {
                        val latest = tasks.messages(chat, 1).singleOrNull()
                        latest to latest?.id?.let(tasks::get)
                    }
                    screenRequest = ScreenRetry.followsApp(chat, errorId, prior, latest, row,
                        this.context.getString(R.string.tool_control))
                    if (screenRequest) {
                        ScreenRetry.resolve(chat, account.session, lastId, errorId, prior, latest?.id) { row }
                            ?: throw ToolStopped(R.string.retry_app_goal)
                    } else null
                } else null
                if (account.managed) withContext(Dispatchers.IO) {
                    thread = Tasks(this@start.context).beginThread(chat, account.session, lastId)
                }
                val agent = ChatAgent(this, account, options, retry?.goal ?: objective)
                try { agent.run(previous, retry) } finally { receipt = agent.receipt() }
            }
        }

        fun start(context: Context, chat: String, goal: String, notify: Boolean,
            minutes: Int = RunOptions().minutes,
            action: suspend AgentWork.() -> JSONObject): Boolean {
            if (active != null || RunSession.active != null || !context.unlocked()) return false
            val work = AgentWork(context.applicationContext, chat, goal, notify, minutes, action)
            active = work
            unviewed = null
            updates.value = work.current
            try {
                context.startForegroundService(Intent(context, AgentService::class.java).setAction(work.id))
            } catch (_: RuntimeException) { work.finish(R.string.run_alerts) }
            return true
        }
    }
}

/** An opaque ID binds both notification actions and service starts to the exact turn. */
class AgentService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val manager by lazy { getSystemService(NotificationManager::class.java) }
    private var running: AgentWork? = null

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        manager.createNotificationChannel(NotificationChannel(RunSession.CHANNEL, getString(R.string.run_title),
            NotificationManager.IMPORTANCE_DEFAULT))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val work = AgentWork.active
        when {
            work == null -> stopSelf(startId)
            intent?.action == "stop/" + work.id -> work.stop()
            intent?.action == work.id && running == null -> {
                running = work
                manager.cancel(RESULT)
                try {
                    startForeground(ID, notification(work))
                } catch (_: RuntimeException) {
                    work.finish(R.string.run_alerts)
                    running = null
                    stopSelf()
                    return START_NOT_STICKY
                }
                // A foreground service alone cannot keep the CPU running with the screen off.
                // Drop this lease during user review. Never wake the display or dismiss keyguard.
                val cpu = getSystemService(PowerManager::class.java)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Supernova:AgentWork")
                    .apply { setReferenceCounted(false) }
                val until = SystemClock.elapsedRealtime() + work.minutes * 60_000L
                fun syncPower() {
                    val waiting = AgentWork.state.value?.waiting == true || RunSession.active?.pending != null
                    val left = until - SystemClock.elapsedRealtime()
                    if (waiting || left <= 0) {
                        if (cpu.isHeld) cpu.release()
                    } else if (!cpu.isHeld) cpu.acquire(left)
                }
                work.updateNotification = {
                    syncPower()
                    if (manager.areNotificationsEnabled()) manager.notify(ID, notification(work))
                }
                scope.launch {
                    try {
                        syncPower()
                        work.execute()
                    } finally {
                        if (cpu.isHeld) cpu.release()
                        running = null
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        val state = AgentWork.state.value
                        if (work.notifyResult && AgentWork.resumed.value == null && manager.areNotificationsEnabled() &&
                            state?.id == work.id) {
                            manager.notify(RESULT, base(work).setAutoCancel(true).setSilent(true)
                                .setContentText(getString(if (state.turn == null) R.string.bg_done else R.string.bg_stopped)).build())
                        }
                        stopSelf()
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun base(work: AgentWork): NotificationCompat.Builder {
        val open = PendingIntent.getActivity(this, 0, Intent(this, AgentActivity::class.java).setAction(work.id)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, RunSession.CHANNEL).setSmallIcon(R.drawable.ic_agent)
            .setContentTitle(getString(R.string.title)).setContentIntent(open)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
    }

    private fun notification(work: AgentWork): android.app.Notification {
        val stop = PendingIntent.getService(this, 0, Intent(this, AgentService::class.java)
            .setAction("stop/" + work.id), PendingIntent.FLAG_IMMUTABLE)
        val phone = RunSession.active?.takeIf { it.work === work }?.reviewIntent()
        val waiting = AgentWork.state.value?.waiting == true || phone != null
        val text = if (waiting) getString(R.string.run_review_wait) else work.progressText ?: getString(R.string.bg_working)
        val alert = phone != null || (waiting && AgentWork.resumed.value == null)
        val builder = base(work).setOngoing(true).setSilent(!alert).setContentText(text)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        if (phone != null) builder.setContentIntent(phone).addAction(0, getString(R.string.run_review), phone)
        if (work.preview != null) {
            val view = PendingIntent.getActivity(this, 0, AgentViewer.intent(this, work.id), PendingIntent.FLAG_IMMUTABLE)
            builder.addAction(0, getString(R.string.bg_view), view)
        }
        return builder.addAction(0, getString(R.string.task_stop), stop).build()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private companion object {
        const val ID = 408
        const val RESULT = 409
    }
}
