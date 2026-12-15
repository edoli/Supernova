package com.supernova.agent.fixture

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.view.Display
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.LinearLayout

// A separate test-only launcher entry with deterministic pixels and no personal content.
class ColorActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if ((display?.displayId ?: Display.DEFAULT_DISPLAY) == Display.DEFAULT_DISPLAY) {
            finish()
            return
        }
        val bars = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        for (color in intArrayOf(Color.RED, Color.BLUE)) {
            val bar = View(this).apply { setBackgroundColor(color) }
            bars.addView(bar, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        }
        setContentView(bars)
    }
}
