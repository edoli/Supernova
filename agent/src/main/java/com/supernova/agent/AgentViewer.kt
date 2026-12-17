package com.supernova.agent

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.view.Gravity
import android.view.WindowManager
import android.widget.ImageView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** A read-only, opt-in observer. Closing this activity leaves the running turn untouched. */
internal class AgentViewer : AppCompatActivity() {
    private val interaction = AgentInteraction(this)
    private val image by lazy { ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val work = AgentWork.active?.takeIf { it.id == intent.action } ?: return finish()
        val display = work.preview ?: return finish()
        val panel = stack().apply { setBackgroundColor(getColor(R.color.ch_bg)) }
        val bar = stack(false).apply { gravity = Gravity.CENTER_VERTICAL }
        bar.place(glyph(R.drawable.ch_close, R.string.bg_hide) { finish() }, 48, 48)
        val status = caption(15, true).apply { setText(R.string.bg_view) }
        bar.place(status, 0, -2, 1f, start = 8)
        bar.place(glyph(R.drawable.ch_stop, R.string.task_stop) { work.stop() }, 48, 48)
        panel.place(bar, top = 4, start = 8, end = 8)
        panel.place(image, -1, 0, 1f, top = 8, bottom = 12)
        setContentView(panel)
        ViewCompat.setOnApplyWindowInsetsListener(panel) { view, insets ->
            val space = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(space.left, space.top, space.right, space.bottom)
            insets
        }
        lifecycleScope.launch {
            AgentWork.state.collect {
                if (it?.id != work.id || !it.preview) finish()
                else status.text = work.progressText ?: getString(R.string.bg_working)
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                var last = -1L
                var bitmap: Bitmap? = null
                try {
                    while (work.preview === display && !isFinishing && unlocked()) {
                        if (last != display.version) {
                            if (!runCatching { display.isTarget() }.getOrDefault(false)) break
                            bitmap = display.copyFrame(bitmap) ?: break
                            last = display.version
                            image.setImageBitmap(bitmap)
                            image.invalidate()
                        }
                        delay(150)
                    }
                    finish()
                } finally {
                    image.setImageDrawable(null)
                }
            }
        }
    }

    companion object {
        fun intent(context: Context, id: String) = Intent(context, AgentViewer::class.java)
            .setAction(id).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
    }
}
