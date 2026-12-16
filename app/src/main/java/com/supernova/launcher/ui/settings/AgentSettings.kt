package com.supernova.launcher.ui.settings

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.widget.Toast
import com.supernova.launcher.R

internal object AgentSettings {
    private const val MAX_DRAFT = 6000

    fun open(context: Context) { launch(context, "AgentActivity", null) }

    fun ask(context: Context, draft: String? = null) = launch(context, "TaskActivity", draft)

    private fun launch(context: Context, screen: String, draft: String?): Boolean {
        val agent = if (context.packageName.endsWith(".debug")) "com.supernova.agent.debug" else "com.supernova.agent"
        if (context.packageManager.checkSignatures(context.packageName, agent) == PackageManager.SIGNATURE_MATCH) {
            try {
                val intent = Intent().setClassName(agent, "com.supernova.agent.$screen")
                if (draft != null) intent.putExtra("draft", draft.take(MAX_DRAFT))
                context.startActivity(intent)
                return true
            } catch (_: ActivityNotFoundException) {
                // The Agent may have been disabled or removed during the check.
            } catch (_: SecurityException) {
                // A managed profile may block the launch.
            }
        }
        Toast.makeText(context, R.string.agent_unavailable, Toast.LENGTH_LONG).show()
        return false
    }
}
