package com.supernova.agent

import android.content.ComponentName
import android.content.Intent
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.view.Surface
import android.view.TextureView
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.supernova.agent.databinding.ActivityPreviewBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.Collator

class PreviewActivity : AppCompatActivity(), TextureView.SurfaceTextureListener {
    private lateinit var ui: ActivityPreviewBinding
    private var selected: ComponentName? = null
    private var session: Job? = null
    private var receivedFrame = false

    private data class Entry(val component: ComponentName, val label: String) {
        override fun toString() = label
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        ui = ActivityPreviewBinding.inflate(layoutInflater)
        setContentView(ui.root)
        ViewCompat.setOnApplyWindowInsetsListener(ui.root) { view, insets ->
            val area = insets.getInsets(WindowInsetsCompat.Type.systemBars() or
                WindowInsetsCompat.Type.ime() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(area.left, area.top, area.right, area.bottom)
            insets
        }
        setSupportActionBar(ui.toolbar)
        supportActionBar?.apply {
            setTitle(R.string.preview_title)
            setDisplayHomeAsUpEnabled(true)
        }
        ui.toolbar.setNavigationOnClickListener { finish() }
        ui.closePreview.setOnClickListener { finish() }
        ui.capture.setOnClickListener { toggleFrame() }
        ui.live.surfaceTextureListener = this
        ui.viewport.addOnLayoutChangeListener { _, left, top, right, bottom, _, _, _, _ ->
            val w = right - left
            val h = bottom - top
            if (w > 0 && h > 0) ui.live.updateLayoutParams {
                width = minOf(w, h * WIDTH / HEIGHT)
                height = minOf(h, w * HEIGHT / WIDTH)
            }
        }
        lifecycleScope.launch {
            SessionProvider.session.first { it == null }
            if (!isFinishing) {
                Toast.makeText(this@PreviewActivity, R.string.preview_offline, Toast.LENGTH_SHORT).show()
                finish()
            }
        }
        loadApps()
    }

    private fun loadApps() {
        lifecycleScope.launch {
            val entries = withContext(Dispatchers.IO) {
                val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                val order = Collator.getInstance()
                packageManager.queryIntentActivities(main, 0).asSequence()
                    .filter { it.activityInfo.exported && it.activityInfo.enabled &&
                        it.activityInfo.permission.isNullOrEmpty() && it.activityInfo.packageName != packageName }
                    .map { Entry(ComponentName(it.activityInfo.packageName, it.activityInfo.name),
                        it.loadLabel(packageManager).toString()) }
                    .distinctBy { it.component }
                    .sortedWith { a, b -> order.compare(a.label, b.label) }
                    .toList()
            }
            ui.empty.setText(R.string.no_apps)
            ui.apps.emptyView = ui.empty
            val adapter = ArrayAdapter<Entry>(this@PreviewActivity, android.R.layout.simple_list_item_1)
            ui.apps.adapter = adapter
            fun filter() {
                val query = ui.search.text.toString().trim()
                adapter.setNotifyOnChange(false)
                adapter.clear()
                adapter.addAll(entries.filter {
                    it.label.contains(query, true) || it.component.packageName.contains(query, true)
                })
                adapter.notifyDataSetChanged()
            }
            ui.search.doAfterTextChanged { filter() }
            filter()
            ui.apps.setOnItemClickListener { _, _, position, _ ->
                val entry = adapter.getItem(position) ?: return@setOnItemClickListener
                if (selected != null) return@setOnItemClickListener
                selected = entry.component
                supportActionBar?.title = entry.label
                ViewCompat.getWindowInsetsController(ui.root)?.hide(WindowInsetsCompat.Type.ime())
                ui.picker.isVisible = false
                ui.preview.isVisible = true
            }
        }
    }

    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
        val target = selected ?: return
        val server = SessionProvider.connectedSession() ?: return finish()
        texture.setDefaultBufferSize(WIDTH, HEIGHT)
        session = lifecycleScope.launch {
            var displayId = -1
            val output = Surface(texture)
            try {
                // Assign inside IO so cancellation during the Binder call still closes the display.
                withContext(Dispatchers.IO) { displayId = server.openPreview(target, output) }
                delay(8000)
                if (!receivedFrame) ui.status.setText(R.string.frame_missing)
                awaitCancellation()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                ui.status.setText(R.string.preview_unavailable)
                ui.capture.isEnabled = false
            } finally {
                withContext(NonCancellable + Dispatchers.IO) {
                    try {
                        if (displayId > 0) server.closePreview(displayId)
                    } catch (_: android.os.RemoteException) {
                        // Display ownership dies with the remote server.
                    } finally {
                        output.release()
                    }
                }
            }
        }
    }

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
        if (receivedFrame) return
        receivedFrame = true
        ui.capture.isEnabled = true
        ui.status.setText(R.string.live_preview)
    }

    private fun toggleFrame() {
        if (ui.frame.isVisible) {
            ui.frame.isVisible = false
            ui.frame.setImageDrawable(null)
            ui.status.setText(R.string.live_preview)
            ui.capture.setText(R.string.capture_frame)
        } else {
            val frame = ui.live.getBitmap(WIDTH, HEIGHT)
            if (frame == null) {
                ui.status.setText(R.string.capture_failed)
                return
            }
            ui.frame.setImageBitmap(frame)
            ui.frame.isVisible = true
            ui.status.setText(R.string.frame_captured)
            ui.capture.setText(R.string.resume_preview)
        }
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
        surface.setDefaultBufferSize(WIDTH, HEIGHT)
    }

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        session?.cancel()
        if (!isFinishing) finish()
        return true
    }

    override fun onStop() {
        super.onStop()
        if (selected != null) {
            session?.cancel()
            ui.frame.setImageDrawable(null)
            finish()
        }
    }

    private companion object {
        const val WIDTH = IPorterSession.PREVIEW_WIDTH
        const val HEIGHT = IPorterSession.PREVIEW_HEIGHT
    }
}
