package com.supernova.agent

import android.os.Bundle
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder

internal abstract class ToolActivity(private val heading: Int) : AppCompatActivity() {
    protected lateinit var content: LinearLayout
    protected lateinit var scroll: ScrollView
    protected fun dp(n: Int) = (resources.displayMetrics.density * n).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val area = insets.getInsets(WindowInsetsCompat.Type.systemBars() or
                WindowInsetsCompat.Type.ime() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(area.left, area.top, area.right, area.bottom)
            insets
        }
        val bar = MaterialToolbar(this)
        root.addView(bar, -1, -2)
        setSupportActionBar(bar)
        supportActionBar?.apply { setTitle(heading); setDisplayHomeAsUpEnabled(true) }
        bar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }
        scroll = ScrollView(this)
        root.addView(scroll, -1, -1)
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), dp(32))
        }
        scroll.addView(content, -1, -2)
    }

    protected fun label(id: Int? = null) = TextView(this).apply {
        textSize = 15f
        setLineSpacing(dp(3).toFloat(), 1f)
        setPadding(0, dp(10), 0, dp(10))
        if (id != null) setText(id)
        content.addView(this, -1, -2)
    }

    protected fun row() = LinearLayout(this).also { content.addView(it, -1, -2) }

    protected fun button(id: Int, group: LinearLayout = content, primary: Boolean = false,
                         click: () -> Unit): MaterialButton {
        val style = if (primary) com.google.android.material.R.attr.materialButtonStyle
            else com.google.android.material.R.attr.materialButtonOutlinedStyle
        return MaterialButton(this, null, style).apply {
            if (id != 0) setText(id)
            setOnClickListener { click() }
            minimumHeight = dp(48)
            minWidth = 0
            if (group === content) group.addView(this, -1, -2)
            else group.addView(this, LinearLayout.LayoutParams(0, -2, 1f).apply {
                marginEnd = dp(4)
            })
        }
    }

    protected fun confirm(title: Int, message: String, positive: Int, yes: () -> Unit) {
        MaterialAlertDialogBuilder(this).setTitle(title).setMessage(message)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(positive) { _, _ -> yes() }.show()
    }
}
