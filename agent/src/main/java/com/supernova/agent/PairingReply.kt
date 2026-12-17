package com.supernova.agent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

// Keep Android's pairing dialog open while the user replies. Never persist or log the code.
class PairingReply : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val code = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(KEY)?.toString()?.trim() ?: return
        val pending = goAsync()
        val app = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val result = try {
                    if (PorterManager(app).pair(code, null)) R.string.pair_success else R.string.pair_failed
                } catch (e: Exception) {
                    failureText(e)
                } catch (_: LinkageError) {
                    R.string.pair_failed
                }
                show(app, result, false)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private const val CHANNEL = "pairing"
        private const val KEY = "code"
        private const val ID = 1

        fun prompt(context: Context) = show(context, R.string.notice_prompt, true)

        private fun show(context: Context, text: Int, prompt: Boolean): Boolean {
            val notifications = context.getSystemService(NotificationManager::class.java)
            if (!notifications.areNotificationsEnabled()) return false
            notifications.createNotificationChannel(NotificationChannel(
                CHANNEL, context.getString(R.string.notice_title), NotificationManager.IMPORTANCE_DEFAULT
            ))
            if (notifications.getNotificationChannel(CHANNEL).importance == NotificationManager.IMPORTANCE_NONE) return false
            val builder = Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_agent)
                .setContentTitle(context.getString(R.string.notice_title))
                .setContentText(context.getString(text))
                .setVisibility(Notification.VISIBILITY_SECRET)
                .setTimeoutAfter(180_000)
            if (prompt) {
                val reply = PendingIntent.getBroadcast(context, 0, Intent(context, PairingReply::class.java),
                    PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_CANCEL_CURRENT)
                val input = RemoteInput.Builder(KEY).setLabel(context.getString(R.string.code)).build()
                builder.addAction(Notification.Action.Builder(null, context.getString(R.string.code), reply)
                    .addRemoteInput(input).build())
            } else {
                builder.setAutoCancel(true).setContentIntent(PendingIntent.getActivity(
                    context, 0, Intent(context, AgentSettingsActivity::class.java), PendingIntent.FLAG_IMMUTABLE
                ))
            }
            notifications.notify(ID, builder.build())
            return true
        }
    }
}
