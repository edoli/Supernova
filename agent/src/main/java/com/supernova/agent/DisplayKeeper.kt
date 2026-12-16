package com.supernova.agent

import android.app.KeyguardManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.PixelFormat
import android.media.ImageReader
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

internal fun Context.unlocked() = getSystemService(PowerManager::class.java).isInteractive &&
    !getSystemService(KeyguardManager::class.java).isDeviceLocked

/** While detached, discard frames immediately. No capture, storage or input loop runs here. */
internal class HeldPreview(
    val server: IPorterSession, val id: Int, val app: ComponentName, val label: String
) {
    val sink = ImageReader.newInstance(IPorterSession.PREVIEW_WIDTH, IPorterSession.PREVIEW_HEIGHT,
        PixelFormat.RGBA_8888, 2).apply {
        setOnImageAvailableListener({ runCatching { it.acquireLatestImage()?.close() } },
            Handler(Looper.getMainLooper()))
    }
}

class DisplayKeeper : Service() {
    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private val screen = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = end()
    }

    override fun onCreate() {
        super.onCreate()
        registerReceiver(screen, IntentFilter(Intent.ACTION_SCREEN_OFF))
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.preview_title), NotificationManager.IMPORTANCE_LOW))
    }

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val open = PendingIntent.getActivity(this, 0, Intent(this, PreviewActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, DisplayKeeper::class.java)
            .setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
        val notification = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_agent)
            .setContentTitle(getString(R.string.display_running))
            .setContentText(getString(R.string.keep_display))
            .setOngoing(true).setContentIntent(open).setDeleteIntent(stop)
            .addAction(0, getString(R.string.close_preview), stop).build()
        startForeground(402, notification)
        val current = held
        if (intent?.action == STOP || current == null || !unlocked()) {
            end()
        } else {
            scope.launch {
                delay(600_000)
                if (held === current) end()
            }
            scope.launch {
                SessionProvider.session.first { it !== current.server }
                if (held === current) end()
            }
        }
        return START_NOT_STICKY
    }

    private fun end() {
        dispose()
        stopSelf()
    }

    private fun dispose() {
        val preview = held ?: return
        held = null
        preview.sink.close()
        CoroutineScope(Dispatchers.IO).launch { runCatching { preview.server.closePreview(preview.id) } }
    }

    override fun onDestroy() {
        dispose()
        scope.cancel()
        unregisterReceiver(screen)
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "private_display"
        private const val STOP = "end"
        // Ownership changes only on the main thread.
        internal var held: HeldPreview? = null
            private set

        internal fun keep(context: Context, preview: HeldPreview) {
            check(held == null && context.unlocked())
            held = preview
            try {
                context.startForegroundService(Intent(context, DisplayKeeper::class.java))
            } catch (error: Exception) {
                held = null
                throw error
            }
        }

        internal fun take(context: Context): HeldPreview? {
            val preview = held ?: return null
            held = null
            context.stopService(Intent(context, DisplayKeeper::class.java))
            return preview
        }
    }
}
