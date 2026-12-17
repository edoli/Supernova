package com.supernova.agent.fixture

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.Display
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.LinearLayout

// A launcher splash followed by a singleTask destination reproduces the display switch.
class RoutingIntro : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.decorView.postDelayed({
            if (!isFinishing && !isDestroyed) {
                startActivity(Intent(this, ColorActivity::class.java))
                finish()
            }
        }, 320)
    }
}

// A separate test-only launcher entry with deterministic pixels and no personal content.
class ColorActivity : Activity() {
    // Launched in the test APK process, where the target app's Kotlin runtime is unavailable.
    private var top: View? = null
    private var dragged = false
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val original = intent?.getBooleanExtra("phoneStart", false) == true
        if (!original && (display?.displayId ?: Display.DEFAULT_DISPLAY) == Display.DEFAULT_DISPLAY) {
            finish()
            return
        }
        val bars = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        // The splash only launches a red destination. White proves the original phone task moved.
        for (color in intArrayOf(if (original) Color.WHITE else Color.RED, Color.BLUE)) {
            val bar = View(this).apply { setBackgroundColor(color) }
            bars.addView(bar, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        }
        setContentView(bars)
        top = bars.getChildAt(0)
    }

    override fun dispatchTouchEvent(event: MotionEvent?): Boolean {
        if (event == null) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> dragged = false
            MotionEvent.ACTION_MOVE -> dragged = true
            MotionEvent.ACTION_UP -> top?.setBackgroundColor(when {
                dragged -> Color.CYAN
                event.eventTime - event.downTime > 500 -> Color.YELLOW
                else -> Color.GREEN
            })
        }
        return true
    }

    override fun dispatchKeyEvent(event: KeyEvent?): Boolean {
        if (event == null) return false
        if (event.action == KeyEvent.ACTION_UP) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_ENTER -> top?.setBackgroundColor(Color.MAGENTA)
                KeyEvent.KEYCODE_A -> top?.setBackgroundColor(Color.WHITE)
            }
        }
        return true
    }
}
