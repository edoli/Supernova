package com.supernova.launcher.ui

import android.animation.ValueAnimator
import android.graphics.Outline
import android.view.View
import android.view.ViewOutlineProvider
import androidx.core.animation.doOnEnd
import androidx.core.view.doOnPreDraw
import com.supernova.launcher.data.LauncherPrefs
import com.supernova.launcher.data.SearchWindowMode
import com.supernova.launcher.data.SearchWindowTransition
import com.supernova.launcher.databinding.ViewSearchOverlayBinding
import kotlin.math.roundToInt

internal class SearchWindowMotion(
    ui: ViewSearchOverlayBinding,
    private val backdrop: View
) {
    private val panel = ui.root
    private val results = ui.searchResults
    private var expansionAnimator: ValueAnimator? = null

    fun show(prefs: LauncherPrefs) {
        panel.animate().cancel()
        backdrop.animate().cancel()
        val floating = prefs.searchWindowMode == SearchWindowMode.WINDOW
        restoreOutline(floating)
        panel.visibility = View.VISIBLE
        backdrop.visibility = if (floating) View.VISIBLE else View.GONE
        panel.alpha = 1f
        panel.translationY = 0f
        backdrop.alpha = 1f
        if (!Animations.enabled(prefs)) return

        val expand = prefs.searchWindowTransition == SearchWindowTransition.EXPAND_FROM_TOP
        val duration = Animations.duration(prefs, if (expand) EXPAND_MS else SLIDE_MS)
        if (expand) {
            expandFromTop(duration, floating)
        } else {
            panel.alpha = 0f
            panel.translationY = panel.dp(SLIDE_IN_DP)
            panel.animate().alpha(1f).translationY(0f).setDuration(duration).setInterpolator(Motion.OUT).start()
        }
        if (floating) {
            backdrop.alpha = 0f
            backdrop.animate().alpha(1f).setDuration(duration).setInterpolator(Motion.OUT).start()
        }
    }

    fun hide(prefs: LauncherPrefs) {
        panel.animate().cancel()
        backdrop.animate().cancel()
        // If the panel is still opening, fade the visible portion out.
        val expansion = expansionAnimator
        expansionAnimator = null
        expansion?.cancel()
        val floating = prefs.searchWindowMode == SearchWindowMode.WINDOW
        if (!Animations.enabled(prefs)) {
            finishHide(floating)
            backdrop.visibility = View.GONE
            return
        }

        val offset = if (prefs.searchWindowTransition == SearchWindowTransition.SLIDE_UP) panel.dp(SLIDE_OUT_DP) else 0f
        val duration = Animations.duration(prefs, HIDE_MS)
        panel.animate().alpha(0f).translationY(offset).setDuration(duration).setInterpolator(Motion.OUT)
            .withEndAction { finishHide(floating) }
            .start()
        if (backdrop.visibility == View.VISIBLE) {
            backdrop.animate().alpha(0f).setDuration(duration).setInterpolator(Motion.OUT)
                .withEndAction { backdrop.visibility = View.GONE }
                .start()
        }
    }

    private fun expandFromTop(durationMs: Long, floating: Boolean) {
        var progress = 0f
        panel.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                BACKGROUND.getOutline(view, outline)
                // Keep the field and rows still while exposing the results
                // from the field down to the panel's current lower edge.
                val resultsTop = results.top.coerceIn(0, view.height)
                val bottom = resultsTop + ((view.height - resultsTop) * progress).roundToInt()
                outline.setRoundRect(0, 0, view.width, bottom, outline.radius.coerceAtLeast(0f))
            }
        }
        panel.clipToOutline = true
        val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            interpolator = Motion.MOVE
            addUpdateListener {
                progress = it.animatedFraction
                panel.invalidateOutline()
            }
        }
        expansionAnimator = animator
        animator.doOnEnd {
            if (expansionAnimator === animator) {
                expansionAnimator = null
                restoreOutline(floating)
            }
        }
        panel.doOnPreDraw {
            if (expansionAnimator === animator) {
                panel.invalidateOutline()
                animator.start()
            }
        }
    }

    private fun finishHide(floating: Boolean) {
        panel.alpha = 0f
        panel.visibility = View.GONE
        restoreOutline(floating)
    }

    private fun restoreOutline(floating: Boolean) {
        panel.outlineProvider = ViewOutlineProvider.BACKGROUND
        panel.clipToOutline = floating
    }

    private companion object {
        const val EXPAND_MS = 210L
        const val SLIDE_MS = 160L
        const val HIDE_MS = 140L
        const val SLIDE_IN_DP = 24f
        const val SLIDE_OUT_DP = 16f
    }
}
