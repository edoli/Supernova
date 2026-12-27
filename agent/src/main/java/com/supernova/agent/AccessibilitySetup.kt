package com.supernova.agent

import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch

// Only Android's settings UI can turn the service on or off. Some devices only expose the list.
internal inline fun Context.openControlSettings(start: (Intent) -> Unit): Boolean {
    val service = ComponentName(this, PreviewAccessibility::class.java)
    val details = Intent("android.settings.ACCESSIBILITY_DETAILS_SETTINGS")
        .setPackage("com.android.settings")
        .putExtra(Intent.EXTRA_COMPONENT_NAME, service.flattenToString())
    // Android Settings may use this hint to highlight the service in its list.
    val key = ":settings:fragment_args_key"
    val shortName = service.flattenToShortString()
    val list = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
        .putExtra(key, shortName)
        .putExtra(":settings:show_fragment_args", Bundle().apply { putString(key, shortName) })
    val settings = packageManager.resolveActivity(list, PackageManager.MATCH_SYSTEM_ONLY or PackageManager.MATCH_DEFAULT_ONLY)
    list.setPackage(settings?.activityInfo?.packageName ?: "com.android.settings")
    for (intent in listOf(details, list)) {
        val permission = packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.permission
        if (permission != null && checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) continue
        try {
            start(intent)
            return true
        } catch (_: ActivityNotFoundException) {
            continue
        } catch (_: SecurityException) {
            continue
        }
    }
    return false
}

internal fun Context.controlAccessExplanation(): String {
    val detail = getString(R.string.inspect_access_description)
    return if (PreviewAccessibility.connected != null) detail
        else detail + "\n\n" + getString(R.string.inspect_setup_help)
}

internal fun AppCompatActivity.offerControlAccess() {
    MaterialAlertDialogBuilder(this).setTitle(R.string.inspect_access)
        .setMessage(controlAccessExplanation())
        .setNegativeButton(android.R.string.cancel, null)
        .setPositiveButton(R.string.inspect_enable) { _, _ ->
            if (!openControlSettings { startActivity(it) })
                Toast.makeText(this, R.string.inspect_setup_help, Toast.LENGTH_LONG).show()
        }.show()
}

internal fun AppCompatActivity.observeControlAccess(button: TextView) {
    button.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    lifecycleScope.launch {
        repeatOnLifecycle(Lifecycle.State.STARTED) {
            PreviewAccessibility.connection.collect { connection ->
                button.setText(if (connection == null) R.string.inspect_setup else R.string.inspect_connected)
            }
        }
    }
}
