package com.supernova.launcher.ui.settings

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.widget.Toast
import com.supernova.launcher.R

internal object AgentSettings {
    fun open(context: Context) {
        val agent = if (context.packageName.endsWith(".debug")) "com.supernova.agent.debug" else "com.supernova.agent"
        if (context.packageManager.checkSignatures(context.packageName, agent) == PackageManager.SIGNATURE_MATCH) {
            try {
                context.startActivity(Intent().setClassName(agent, "com.supernova.agent.AgentActivity"))
                return
            } catch (_: ActivityNotFoundException) {
                // The Agent may have been disabled or removed during the check.
            } catch (_: SecurityException) {
                // A managed profile may block the launch.
            }
        }
        Toast.makeText(context, R.string.agent_unavailable, Toast.LENGTH_LONG).show()
    }
}
