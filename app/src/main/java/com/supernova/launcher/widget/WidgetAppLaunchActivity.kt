package com.supernova.launcher.widget

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.supernova.launcher.appGraph
import com.supernova.launcher.data.LaunchableApp
import com.supernova.launcher.data.activityKey
import com.supernova.launcher.data.isVisibleOutsidePrivateSpace
import com.supernova.launcher.data.launchFollowing
import com.supernova.launcher.runLogged
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// A foreground PendingIntent target so the same catalog launch works for
// both the current user and a work profile, and counts in search history.
class WidgetAppLaunchActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val key = intent.data?.pathSegments?.joinToString("/")
        lifecycleScope.launch {
            try {
                runLogged("open widget app") {
                    val app = withContext(Dispatchers.IO) {
                        val hidden = appGraph.preferences.snapshot().hiddenApps
                        appGraph.appListCache.load().firstOrNull {
                            it.activityKey() == key && it.isVisibleOutsidePrivateSpace(hidden)
                        }
                    }
                    if (app != null) {
                        appGraph.catalog.launchFollowing(app, intent.sourceBounds)
                        appGraph.activityWidgets.recordLaunch(app)
                    }
                }
            } finally {
                finish()
            }
        }
    }

    companion object {
        internal fun pendingIntent(context: Context, app: LaunchableApp): PendingIntent {
            val uri = Uri.Builder().scheme("supernova").authority("widget-app")
                .appendPath(app.userSerial.toString()).appendPath(app.packageName).appendPath(app.className).build()
            val intent = Intent(context, WidgetAppLaunchActivity::class.java).setData(uri)
            return PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE)
        }
    }
}
