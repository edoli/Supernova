package com.supernova.launcher.data

// Visibility and launch history are per launchable activity and profile.
internal fun LaunchableApp.activityKey(): String = "$userSerial/$packageName/$className"

internal fun LaunchableApp.isVisibleOutsidePrivateSpace(hidden: Set<String>): Boolean =
    !privateSpace && activityKey() !in hidden

internal fun LaunchableApp.withLabelOverride(override: AppOverride?): LaunchableApp =
    if (override == null) this else copy(
        label = override.customLabel ?: label,
        hideLabel = override.hideLabel
    )
