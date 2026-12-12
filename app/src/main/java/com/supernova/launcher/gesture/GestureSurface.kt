package com.supernova.launcher.gesture

import com.supernova.launcher.data.LauncherPrefs
import com.supernova.launcher.data.Pref

enum class GestureSurface {
    HOME, DOCK, DRAWER;

    val preference get() = when (this) {
        HOME -> Pref.gestureBindings
        DOCK -> Pref.dockGestureBindings
        DRAWER -> Pref.drawerGestureBindings
    }

    fun overrides(prefs: LauncherPrefs): Map<Gesture, GestureBinding> = GestureDefaults.decodeOverrides(
        when (this) {
            HOME -> prefs.gestureBindings
            DOCK -> prefs.dockGestureBindings
            DRAWER -> prefs.drawerGestureBindings
        }
    )

    fun binding(prefs: LauncherPrefs, gesture: Gesture): GestureBinding? =
        overrides(prefs)[gesture] ?: when (this) {
            HOME -> GestureDefaults.bindings[gesture]
            DOCK -> HOME.binding(prefs, gesture)
            DRAWER -> null
        }

    fun swipeUpOpensDrawer(prefs: LauncherPrefs): Boolean =
        binding(prefs, Gesture.SWIPE_UP)?.action == GestureAction.OPEN_DRAWER
}
