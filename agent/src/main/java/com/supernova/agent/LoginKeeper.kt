package com.supernova.agent

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.withTimeoutOrNull

/** Keep the loopback callback and DNS relay schedulable while the user is in the browser. */
class LoginKeeper : Service() {
    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        val title = getString(R.string.signin_running)
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, title, NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 0, Intent(this, LoginKeeper::class.java).setAction(CANCEL),
            PendingIntent.FLAG_IMMUTABLE)
        val notification = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_agent).setContentTitle(title)
            .setContentText(getString(R.string.signin_wait)).setOnlyAlertOnce(true).setOngoing(true)
            .addAction(0, getString(android.R.string.cancel), stop).build()
        startForeground(403, notification)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val attempt = current
        if (attempt == null) stopSelf(startId)
        else if (intent?.action == CANCEL) attempt.owner.cancel()
        else attempt.ready.complete(Unit)
        return START_NOT_STICKY
    }

    private class Attempt(val owner: Job, val ready: CompletableDeferred<Unit> = CompletableDeferred())

    companion object {
        private const val CHANNEL = "agent_signin"
        private const val CANCEL = "cancel_signin"
        // Called on the main thread, one browser or device-code attempt at a time.
        private var current: Attempt? = null

        internal suspend fun <T : Any> during(context: Context, block: suspend () -> T): T {
            if (current != null) throw PlanFailure("login_busy")
            val attempt = Attempt(currentCoroutineContext().job)
            val service = Intent(context, LoginKeeper::class.java)
            current = attempt
            try {
                context.startForegroundService(service)
                withTimeoutOrNull(5000) { attempt.ready.await() } ?: throw PlanFailure("login_callback")
                return withTimeoutOrNull(16 * 60_000L) { block() } ?: throw PlanFailure("timeout")
            } finally {
                current = null
                context.stopService(service)
            }
        }
    }
}
