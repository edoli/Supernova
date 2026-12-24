package com.supernova.agent

import android.app.Activity
import android.content.Intent
import android.os.Bundle

// The app drawer and launcher settings share the conversational UI.
internal class AgentActivity : TaskActivity()

internal const val ACTION_NEW_CHAT = "com.supernova.agent.NEW_CHAT"

internal fun shortcutTarget(action: String?): Class<out Activity>? = when (action) {
    "com.supernova.agent.NOTIFICATION_HISTORY" -> NotificationTimelineActivity::class.java
    ACTION_NEW_CHAT -> AgentActivity::class.java
    "com.supernova.agent.RUN_SETTINGS" -> RunSettingsActivity::class.java
    else -> null
}

// Android clears the first activity's task for static shortcuts. Keep that separate
// from the chat task so opening history or settings preserves the current draft.
internal class AgentShortcutActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val target = shortcutTarget(intent.action) ?: return finish()
        startActivity(Intent(this, target).apply {
            if (target == AgentActivity::class.java) action = ACTION_NEW_CHAT
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        })
        finish()
    }
}
