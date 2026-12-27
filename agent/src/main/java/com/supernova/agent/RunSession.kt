package com.supernova.agent

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.graphics.Bitmap
import android.widget.ImageView
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/** All transitions are on main. Pending intents carry unique opaque IDs, never the goal or screen data. */
internal class RunSession(val task: ScreenTask, context: Context, val work: AgentWork? = null) {
    private val context = context.applicationContext
    val id = UUID.randomUUID().toString()
    val ready = CompletableDeferred<Unit>()
    @Volatile private var owner: Job? = null
    private val manager = this.context.getSystemService(NotificationManager::class.java)
    val onPhone = task.options.screen == TargetScreen.PHONE
    private var notifying = false
    private var count = 0
    var pending: Review? = null
        private set

    class Review(val text: String, val preview: Bitmap?) {
        val id = UUID.randomUUID().toString()
        val response = CompletableDeferred<Boolean>()
    }

    suspend fun execute(block: suspend () -> RunResult): RunResult {
        if (active != null) throw PlanFailure("run_busy")
        owner = currentCoroutineContext().job
        active = this
        val service = Intent(context, AutomationService::class.java)
        // Discard approvals and sessions when the screen turns off, even on a quick unlock.
        val screenOff = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == Intent.ACTION_SCREEN_OFF) stop()
            }
        }
        var listening = false
        try {
            ContextCompat.registerReceiver(context, screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF),
                ContextCompat.RECEIVER_NOT_EXPORTED)
            listening = true
            if (!context.unlocked()) throw PlanFailure("scope")
            if (work != null) {
                if (onPhone && (!manager.areNotificationsEnabled() || manager.getNotificationChannel(CHANNEL)?.importance == 0))
                    throw PlanFailure("run_alerts")
            } else if (onPhone || (task.options.notify && manager.areNotificationsEnabled())) {
                manager.createNotificationChannel(NotificationChannel(CHANNEL, context.getString(R.string.run_title),
                    NotificationManager.IMPORTANCE_DEFAULT))
                if (!manager.areNotificationsEnabled() || manager.getNotificationChannel(CHANNEL).importance == 0) {
                    if (onPhone) throw PlanFailure("run_alerts")
                } else {
                    notifying = true
                    context.startForegroundService(service)
                    withTimeoutOrNull(5000) { ready.await() } ?: throw PlanFailure("run_alerts")
                }
            }
            return block()
        } finally {
            if (listening) context.unregisterReceiver(screenOff)
            pending?.response?.cancel()
            pending = null
            owner = null
            active = null
            if (notifying) context.stopService(service)
        }
    }

    fun stop() { owner?.cancel() }

    fun ownsScreen() = active === this && owner?.isActive == true && context.unlocked()

    fun report(reason: EndReason, chat: Boolean = false) {
        if (!manager.areNotificationsEnabled()) return
        val open = PendingIntent.getActivity(context, 0, Intent(context,
            if (chat) TaskActivity::class.java else AutomationActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE)
        manager.notify(ID + 1, NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_agent).setContentTitle(context.getString(R.string.run_title))
            .setContentText(context.getString(reason.title)).setAutoCancel(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setContentIntent(open).build())
    }

    fun progress(steps: Int) {
        count = steps
        if (notifying) manager.notify(ID, notification())
    }

    suspend fun approve(text: String, preview: Bitmap? = null): Boolean {
        val review = Review(text, preview)
        pending = review
        return try {
            progress(count)
            work?.updateNotification?.invoke()
            review.response.await()
        } finally {
            pending = null
            if (owner?.isActive == true) {
                progress(count)
                work?.updateNotification?.invoke()
            }
        }
    }

    fun reviewIntent(): PendingIntent? = pending?.let { review ->
        PendingIntent.getActivity(context, 0, Intent(context, RunReviewActivity::class.java)
            .setAction(review.id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK or
                Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS), PendingIntent.FLAG_IMMUTABLE)
    }

    fun notification(): android.app.Notification {
        val flags = PendingIntent.FLAG_IMMUTABLE
        val stop = PendingIntent.getService(context, 0, Intent(context, AutomationService::class.java)
            .setAction(id), flags)
        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setContentTitle(context.getString(R.string.run_title))
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setSmallIcon(R.drawable.ic_agent).setOngoing(true).setSilent(true)
            .setContentText(context.getString(R.string.run_progress, count, task.options.steps))
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .addAction(0, context.getString(R.string.task_stop), stop)
        reviewIntent()?.let { open ->
            notification.setSilent(false).setContentText(context.getString(R.string.run_review_wait))
                .setContentIntent(open).addAction(0, context.getString(R.string.run_review), open)
        }
        return notification.build()
    }

    companion object {
        const val CHANNEL = "app_runs"
        const val ID = 404
        // Only the application context is retained, and only until execute() exits.
        @android.annotation.SuppressLint("StaticFieldLeak")
        @Volatile var active: RunSession? = null
            private set

        fun ownsPhone(pkg: String): Boolean {
            val run = active ?: return false
            return run.onPhone && run.owner?.isActive == true && run.task.app.packageName == pkg
        }
    }
}

class AutomationService : Service() {
    override fun onBind(intent: Intent?) = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val run = RunSession.active
        when {
            run == null -> stopSelf(startId)
            intent?.action == run.id -> run.stop()
            intent?.action == null -> {
                startForeground(RunSession.ID, run.notification())
                run.ready.complete(Unit)
            }
        }
        return START_NOT_STICKY
    }
}

internal class RunReviewActivity : ToolActivity(R.string.run_review) {
    private var review: RunSession.Review? = null
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val run = RunSession.active
        val item = run?.pending
        if (run == null || item == null || intent.action != item.id || !unlocked()) return finish()
        review = item
        label().text = item.text
        // The crop stays in this process. Notifications and activity intents contain only IDs.
        item.preview?.let { image ->
            content.addView(ImageView(this).apply {
                adjustViewBounds = true
                maxHeight = dp(190)
                setImageBitmap(image)
            }, -1, -2)
        }
        button(R.string.run_once, primary = true) {
            if (unlocked() && run.pending === item) item.response.complete(true)
            finish()
        }
        button(R.string.task_stop) {
            item.response.complete(false)
            finish()
        }
        lifecycleScope.launch {
            while (run.pending === item && !item.response.isCompleted) delay(300)
            finish()
        }
    }

    override fun onDestroy() {
        if (isFinishing) review?.response?.complete(false)
        super.onDestroy()
    }
}
