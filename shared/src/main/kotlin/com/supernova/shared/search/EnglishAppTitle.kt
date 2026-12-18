package com.supernova.shared.search

import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.res.Configuration
import android.os.Build

internal fun Context.englishAppTitle(app: ApplicationInfo, config: Configuration, activity: ActivityInfo? = null): String? =
    runCatching {
        activity?.nonLocalizedLabel?.let { return@runCatching it }
        val labelId = activity?.labelRes?.takeIf { it != 0 } ?: run {
            app.nonLocalizedLabel?.let { return@runCatching it }
            app.labelRes
        }
        if (labelId == 0) return@runCatching null
        val resources = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            packageManager.getResourcesForApplication(app, config)
        } else {
            createPackageContext(app.packageName, 0)
                .createConfigurationContext(config).resources
        }
        resources.getText(labelId)
    }.getOrNull()?.toString()?.trim()?.takeIf { it.isNotEmpty() }
