package com.supernova.launcher.ui

import android.content.Context
import android.view.MotionEvent
import com.supernova.launcher.data.LauncherPrefs
import com.supernova.launcher.gesture.Gesture
import com.supernova.launcher.gesture.GestureBinding
import com.supernova.launcher.gesture.GestureSurface
import com.supernova.launcher.gesture.HomeGestureDetector

internal class DrawerGestures(context: Context, private val drawer: DrawerController) {
    data class Match(val gesture: Gesture, val binding: GestureBinding)

    private var bindings = emptyMap<Gesture, GestureBinding>()
    private var match: Match? = null
    private var ownsMultiTouch = false
    private val detector = HomeGestureDetector(
        context,
        onGesture = { gesture ->
            val binding = bindings[gesture]
            if (binding != null && match == null) match = Match(gesture, binding)
            binding != null
        },
        canScroll = { false },
        pressOnItem = drawer::gestureStartsOnItem
    ).apply {
        // The drawer can start closing or pulling a tab at its edge as soon
        // as the finger passes touch slop. Claim assigned swipes first.
        edgeSwipesOnMove = true
    }

    fun onTouch(
        event: MotionEvent,
        prefs: LauncherPrefs,
        allowStart: Boolean,
        onClaimMultiTouch: () -> Unit,
        onMatch: (Match) -> Unit
    ): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            ownsMultiTouch = false
            val enabled = allowStart && prefs.drawerGestureBindings.isNotEmpty()
            bindings = if (enabled && drawer.gestureStartsInContent(event)) {
                GestureSurface.DRAWER.overrides(prefs).filterKeys { !drawer.scrollOwnsGesture(it) }
            } else {
                emptyMap()
            }
        }
        return when {
            bindings.isEmpty() -> false
            !ownsMultiTouch && drawer.isGestureScrollActive() -> {
                cancel(event)
                false
            }
            else -> detect(event, onClaimMultiTouch, onMatch)
        }
    }

    private fun detect(
        event: MotionEvent,
        onClaimMultiTouch: () -> Unit,
        onMatch: (Match) -> Unit
    ): Boolean {
        val secondFingerDown = event.actionMasked == MotionEvent.ACTION_POINTER_DOWN && event.pointerCount == 2
        if (secondFingerDown && !ownsMultiTouch && bindings.keys.any { it.usesTwoFingers }) {
            // Once two fingers are tracking a custom gesture, leave the list
            // on the same scroll position as it was when the second landed.
            ownsMultiTouch = true
            onClaimMultiTouch()
        }
        match = null
        detector.onTouchEvent(event)
        val found = match
        val consumed = found != null || ownsMultiTouch
        if (found != null) {
            cancel(event)
            onMatch(found)
        }
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            bindings = emptyMap()
            ownsMultiTouch = false
        }
        return consumed
    }

    private fun cancel(event: MotionEvent) {
        bindings = emptyMap()
        val cancel = MotionEvent.obtain(event)
        cancel.action = MotionEvent.ACTION_CANCEL
        detector.onTouchEvent(cancel)
        detector.takeSwipedMidStream()
        cancel.recycle()
    }
}
