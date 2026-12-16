package com.supernova.agent

import android.app.NotificationManager
import android.app.PictureInPictureParams
import android.content.ComponentName
import android.content.res.Configuration
import android.provider.Settings
import android.util.Rational
import android.view.KeyEvent
import android.view.MotionEvent
import android.widget.EditText
import android.text.InputFilter
import androidx.lifecycle.Lifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import android.content.Intent
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.os.SystemClock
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
import kotlinx.coroutines.CompletableDeferred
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
    private var lastFrameAt = 0L
    private val commands = Dispatchers.IO.limitedParallelism(1)
    @Volatile private var activeId = -1
    private var transferring = false
    private var lastMove = 0L
    private var incoming: ScreenTask? = null
    private var chatRun = false
    private val coach by lazy {
        PreviewCoach(this, object : VirtualControl {
            override val display get() = activeId
            override fun available() = canControl() && receivedFrame
            override fun capture() = ui.live.getBitmap(WIDTH, HEIGHT)
            override suspend fun isTarget(): Boolean {
                val id = activeId
                return withContext(commands) {
                    id > 0 && activeId == id && SessionProvider.connectedSession()?.isPreviewTarget(id) == true
                }
            }
            override suspend fun applyStep(step: DisplayStep, pkg: String): Boolean {
                if (!available() || selected?.packageName != pkg) return false
                val server = SessionProvider.connectedSession() ?: return false
                val id = activeId
                return withContext(commands) {
                    activeId == id && unlocked() && server.isPreviewTarget(id) && step.perform(server, id, pkg)
                }
            }
        }, { ui.status.text = it }) { running ->
            ui.stopRun.isVisible = running
            ui.tools.isVisible = !running
            ui.footer.isVisible = !running
        }
    }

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
        if (intent.getBooleanExtra("chooseOnly", false)) {
            supportActionBar?.setTitle(R.string.run_pick)
            ui.pickerHint.setText(R.string.run_pick_help)
            loadApps()
            return
        }
        intent.getStringExtra("run")?.let { id ->
            val task = pending?.takeIf { it.first == id }?.second ?: return finish()
            pending = null
            if (DisplayKeeper.held != null || SessionProvider.connectedSession() == null) return finish()
            incoming = task
            chatRun = intent.getBooleanExtra("returnResult", false)
            task.owner?.let { owner ->
                lifecycleScope.launch {
                    owner.join()
                    if (!isFinishing) {
                        incoming = null
                        coach.stop()
                        finish()
                    }
                }
            }
        }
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
        bindControls()
        val held = DisplayKeeper.held
        val task = incoming
        when {
            task != null -> showApp(task.app, task.name)
            held != null -> showApp(held.app, held.label)
            else -> loadApps()
        }
    }

    private fun showApp(app: ComponentName, label: String) {
        selected = app
        supportActionBar?.title = label
        androidx.core.view.WindowCompat.getInsetsController(window, ui.root).hide(WindowInsetsCompat.Type.ime())
        ui.picker.isVisible = false
        ui.preview.isVisible = true
    }

    private fun canControl() = activeId > 0 && !transferring && !ui.frame.isVisible &&
        !isFinishing && !isInPictureInPictureMode && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && unlocked()

    private fun send(action: suspend (IPorterSession, Int) -> Boolean) {
        if (!canControl()) return
        val server = SessionProvider.connectedSession() ?: return
        val id = activeId
        lifecycleScope.launch {
            val sent = withContext(commands) {
                runCatching { activeId == id && unlocked() && action(server, id) }.getOrDefault(false)
            }
            if (!sent && id == activeId) ui.status.setText(R.string.input_error)
        }
    }

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun bindControls() {
        ui.live.setOnTouchListener { view, event ->
            if (coach.running || incoming != null) return@setOnTouchListener true
            if (!canControl()) return@setOnTouchListener false
            val action = if (event.pointerCount > 1) MotionEvent.ACTION_CANCEL else event.actionMasked
            if (action == MotionEvent.ACTION_MOVE && event.eventTime - lastMove < 12) return@setOnTouchListener true
            lastMove = event.eventTime
            val x = (event.x * WIDTH / view.width).coerceIn(0f, WIDTH - 1f)
            val y = (event.y * HEIGHT / view.height).coerceIn(0f, HEIGHT - 1f)
            send { server, id -> server.previewTouch(id, action, x, y) }
            true
        }
        ui.back.setOnClickListener { send { s, id -> s.previewKey(id, KeyEvent.KEYCODE_BACK) } }
        ui.enter.setOnClickListener { send { s, id -> s.previewKey(id, KeyEvent.KEYCODE_ENTER) } }
        ui.erase.setOnClickListener { send { s, id -> s.previewKey(id, KeyEvent.KEYCODE_DEL) } }
        ui.type.setOnClickListener {
            val field = EditText(this).apply {
                importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO
                isSaveEnabled = false
                filters = arrayOf(InputFilter.LengthFilter(2048))
            }
            MaterialAlertDialogBuilder(this).setTitle(R.string.input_text).setMessage(R.string.input_hint)
                .setView(field).setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.input_text) { _, _ ->
                    val text = field.text.toString()
                    send { s, id -> s.previewText(id, text) }
                }.setNeutralButton(R.string.input_replace) { _, _ ->
                    val access = PreviewAccessibility.connected ?: return@setNeutralButton offerAccess()
                    val text = field.text.toString()
                    val pkg = selected?.packageName ?: return@setNeutralButton
                    send { _, id -> access.replaceText(id, pkg, text) }
                }.show()
        }
        ui.inspect.setOnClickListener {
            val access = PreviewAccessibility.connected ?: return@setOnClickListener offerAccess()
            val id = activeId
            val pkg = selected?.packageName ?: return@setOnClickListener
            lifecycleScope.launch {
                val info = withContext(commands) { runCatching { access.describe(id, pkg) }.getOrDefault("") }
                if (canControl()) MaterialAlertDialogBuilder(this@PreviewActivity)
                    .setTitle(R.string.inspect).setMessage(info.ifEmpty { getString(R.string.inspect_none) })
                    .setPositiveButton(android.R.string.ok, null).show()
            }
        }
        ui.pip.isVisible = packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_PICTURE_IN_PICTURE)
        ui.pip.setOnClickListener {
            if (canControl()) runCatching {
                enterPictureInPictureMode(PictureInPictureParams.Builder().setAspectRatio(Rational(WIDTH, HEIGHT)).build())
            }
        }
        ui.keep.setOnClickListener { detach() }
        ui.assist.setOnClickListener { selected?.let { coach.start(it, ui.toolbar.title.toString()) } }
        ui.stopRun.setOnClickListener {
            incoming = null
            coach.stop()
            if (chatRun) finish()
        }
    }

    private fun offerAccess() {
        MaterialAlertDialogBuilder(this).setMessage(R.string.inspect_access_description)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.inspect_enable) { _, _ ->
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }.show()
    }

    override fun onPictureInPictureModeChanged(enabled: Boolean, config: Configuration) {
        super.onPictureInPictureModeChanged(enabled, config)
        listOf(ui.toolbar, ui.tools, ui.footer, ui.status).forEach { it.isVisible = !enabled }
    }

    private fun detach() {
        if (!canControl()) return
        if (!getSystemService(NotificationManager::class.java).areNotificationsEnabled()) {
            Toast.makeText(this, R.string.require_notifications, Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
            return
        }
        val server = SessionProvider.connectedSession() ?: return
        val id = activeId
        val app = selected ?: return
        transferring = true
        lifecycleScope.launch {
            val preview = HeldPreview(server, id, app, ui.toolbar.title.toString())
            try {
                check(withContext(commands) { server.replaceSurface(id, preview.sink.surface) })
                check(!isFinishing && activeId == id)
                DisplayKeeper.keep(this@PreviewActivity, preview)
                activeId = -1
            } catch (_: Exception) {
                preview.sink.close()
                Toast.makeText(this@PreviewActivity, R.string.preview_unavailable, Toast.LENGTH_SHORT).show()
            }
            finish()
        }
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
                if (intent.getBooleanExtra("chooseOnly", false)) {
                    setResult(RESULT_OK, Intent().putExtra("component", entry.component.flattenToString()))
                    finish()
                    return@setOnItemClickListener
                }
                if (selected != null) return@setOnItemClickListener
                showApp(entry.component, entry.label)
            }
        }
    }

    private suspend fun confirmExistingWindow(unknown: Boolean): Boolean {
        val answer = CompletableDeferred<Boolean>()
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(if (unknown) R.string.preview_unknown_title else R.string.preview_existing_title)
            .setMessage(getString(R.string.preview_move_warning, ui.toolbar.title))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.preview_open_anyway) { _, _ -> answer.complete(true) }
            .setOnDismissListener { answer.complete(false) }
            .show()
        return try {
            answer.await() && !isFinishing && unlocked() && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        } finally {
            dialog.dismiss()
        }
    }

    private fun blocked(reason: Int) {
        if (!returnToChat(getString(reason))) {
            Toast.makeText(this, reason, Toast.LENGTH_LONG).show()
            finish()
        }
    }

    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
        val target = selected ?: return
        val server = SessionProvider.connectedSession() ?: return finish()
        texture.setDefaultBufferSize(WIDTH, HEIGHT)
        session = lifecycleScope.launch {
            val held = DisplayKeeper.take(this@PreviewActivity)
            val output = Surface(texture)
            try {
                // Assign inside IO so cancellation during the Binder call still closes the display.
                if (held == null) {
                    withContext(commands) { activeId = server.openPreview(target, output, false) }
                    if (activeId == IPorterSession.PREVIEW_IN_USE || activeId == IPorterSession.PREVIEW_UNVERIFIED) {
                        val unknown = activeId == IPorterSession.PREVIEW_UNVERIFIED
                        // incoming can be cleared on pause. An automation request must never
                        // turn into a manual override, even when its owner has stopped.
                        if (intent.hasExtra("run")) {
                            blocked(if (unknown) R.string.preview_unknown_stop else R.string.preview_existing_stop)
                            return@launch
                        }
                        if (!confirmExistingWindow(unknown)) {
                            finish()
                            return@launch
                        }
                        withContext(commands) { activeId = server.openPreview(target, output, true) }
                    }
                    check(activeId > 0)
                } else {
                    activeId = held.id
                    try {
                        check(held.server === server && held.app == target && unlocked())
                        check(withContext(commands) { server.replaceSurface(held.id, output) })
                    } finally {
                        held.sink.close()
                    }
                }
                if (incoming != null) {
                    ui.tools.isVisible = false
                    ui.footer.isVisible = false
                    ui.stopRun.isVisible = true
                    val ready = kotlinx.coroutines.withTimeoutOrNull(8000) {
                        while (incoming != null && (!receivedFrame || !canControl())) delay(100)
                        if (incoming == null) return@withTimeoutOrNull false
                        // A first frame can still be a splash or a partially animated task.
                        // Wait for a quiet interval, bounded for continuously rendered apps.
                        delay(900)
                        val deadline = SystemClock.elapsedRealtime() + 1500
                        while (incoming != null && SystemClock.elapsedRealtime() < deadline &&
                            SystemClock.elapsedRealtime() - lastFrameAt < 300) delay(75)
                        true
                    } == true
                    val start = incoming
                    incoming = null
                    if (start != null && ready && canControl()) {
                        if (!withContext(commands) { server.isPreviewTarget(activeId) }) {
                            blocked(R.string.preview_target_lost)
                            return@launch
                        }
                        coach.run(start)
                    } else if (chatRun) returnToChat(getString(R.string.preview_unavailable))
                    else {
                        ui.tools.isVisible = true
                        ui.footer.isVisible = true
                        ui.stopRun.isVisible = false
                    }
                } else {
                    // A splash may launch the main activity elsewhere. Allow a slow transition
                    // before reporting failure. Do not poll during normal use.
                    val frameDeadline = SystemClock.elapsedRealtime() + 8000
                    delay(1200)
                    if (!withContext(commands) { server.isPreviewTarget(activeId) }) {
                        delay(1800)
                        if (!transferring && !withContext(commands) { server.isPreviewTarget(activeId) }) {
                            blocked(R.string.preview_target_lost)
                            return@launch
                        }
                    }
                    if (!receivedFrame) delay(frameDeadline - SystemClock.elapsedRealtime())
                }
                if (!receivedFrame) ui.status.setText(R.string.frame_missing)
                awaitCancellation()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                ui.status.setText(R.string.preview_unavailable)
                ui.capture.isEnabled = false
                returnToChat(getString(R.string.preview_unavailable))
            } finally {
                val id = activeId
                activeId = -1
                withContext(NonCancellable + commands) {
                    try {
                        if (id > 0) (held?.server ?: server).closePreview(id)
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
        lastFrameAt = SystemClock.elapsedRealtime()
        if (receivedFrame) return
        receivedFrame = true
        ui.capture.isEnabled = true
        ui.status.setText(R.string.live_preview)
    }

    private fun toggleFrame() {
        if (transferring) return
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
        ui.tools.isVisible = !ui.frame.isVisible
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
            coach.stop()
            session?.cancel()
            ui.frame.setImageDrawable(null)
            finish()
        }
    }

    override fun onPause() {
        super.onPause()
        if (selected != null) {
            incoming = null
            coach.stop()
        }
    }

    internal fun returnToChat(message: String): Boolean {
        if (!chatRun) return false
        setResult(RESULT_OK, Intent().putExtra("result", message))
        finish()
        return true
    }

    companion object {
        private const val WIDTH = IPorterSession.PREVIEW_WIDTH
        private const val HEIGHT = IPorterSession.PREVIEW_HEIGHT
        private var pending: Pair<String, ScreenTask>? = null

        internal fun openTask(host: AppCompatActivity, task: ScreenTask) {
            host.startActivity(taskIntent(host, task))
        }

        internal fun taskIntent(host: AppCompatActivity, task: ScreenTask): Intent {
            val id = java.util.UUID.randomUUID().toString()
            pending = id to task
            return Intent(host, PreviewActivity::class.java).putExtra("run", id)
        }
    }
}
