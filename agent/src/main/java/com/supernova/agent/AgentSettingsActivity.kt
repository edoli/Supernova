package com.supernova.agent

import android.Manifest
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.service.quicksettings.TileService
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.supernova.agent.databinding.ActivityAgentBinding
import eu.darken.porter.manager.adb.AdbPairingRequiredException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// Opening this screen never starts the server. No actions or parameters are accepted from intents.
internal class AgentSettingsActivity : AppCompatActivity() {
    private lateinit var ui: ActivityAgentBinding
    private val manager by lazy { PorterManager(applicationContext) }
    private var busy = false
    private val notifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) showPairing() else message(R.string.notifications_off)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        ui = ActivityAgentBinding.inflate(layoutInflater)
        setContentView(ui.root)
        ViewCompat.setOnApplyWindowInsetsListener(ui.root) { view, insets ->
            val area = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime()
                or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(area.left, area.top, area.right, area.bottom)
            insets
        }
        setSupportActionBar(ui.toolbar)
        supportActionBar?.apply {
            setTitle(R.string.chat_settings)
            setDisplayHomeAsUpEnabled(true)
        }
        ui.toolbar.setNavigationOnClickListener { finish() }
        ui.skills.setOnClickListener { startActivity(Intent(this, SkillsActivity::class.java)) }
        ui.notificationHistory.setOnClickListener { startActivity(Intent(this, NotificationHistoryActivity::class.java)) }
        ui.account.setOnClickListener { startActivity(Intent(this, ChatGptActivity::class.java)) }
        ui.fileAccess.setOnClickListener {
            runCatching { startActivity(storageSettings()) }.onFailure { message(R.string.manual_storage) }
        }
        ui.runSettings.setOnClickListener { startActivity(Intent(this, RunSettingsActivity::class.java)) }
        ui.controlAccess.setOnClickListener { offerControlAccess() }
        observeControlAccess(ui.controlAccess)
        ui.more.setOnClickListener { ui.extras.isVisible = !ui.extras.isVisible }
        ui.manual.setOnClickListener { ui.ports.isVisible = !ui.ports.isVisible }
        ui.notifyPair.setOnClickListener {
            if (Build.VERSION.SDK_INT >= 33 && !getSystemService(NotificationManager::class.java).areNotificationsEnabled()) {
                notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else showPairing()
        }
        ui.pair.setOnClickListener {
            val code = ui.code.text.toString()
            ui.code.text.clear()
            runAction {
                if (manager.pair(code, parsePort(ui.pairPort.text.toString()))) {
                    ui.pairPort.text.clear()
                    message(R.string.pair_success)
                } else message(R.string.pair_failed)
            }
        }
        ui.toggle.setOnClickListener {
            runAction {
                if (SessionProvider.session.value != null) {
                    manager.stop()
                    message(R.string.stopped)
                } else {
                    manager.start(parsePort(ui.connectPort.text.toString()))
                    message(R.string.ready)
                }
            }
        }
        ui.preview.setOnClickListener { startActivity(Intent(this, PreviewActivity::class.java)) }
        ui.test.setOnClickListener {
            runAction {
                val id = withContext(Dispatchers.IO) { SessionProvider.session.value?.testDisplay() ?: -1 }
                if (id > 0) message(R.string.test_done, id) else message(R.string.test_failed)
            }
        }
        ui.extras.isVisible = !manager.paired && SessionProvider.session.value == null
        ui.recover.isChecked = manager.autoRecover
        ui.recover.setOnCheckedChangeListener { _, checked ->
            lifecycleScope.launch { manager.setRecovery(checked) }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                SessionProvider.session.collect { render() }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    private fun render() {
        val running = SessionProvider.session.value != null
        ui.fileAccess.setText(if (android.os.Environment.isExternalStorageManager())
            R.string.storage_enabled else R.string.storage_access)
        ui.fileScope.text = storageDescription()
        ui.status.setText(if (running) R.string.state_on else R.string.state_off)
        ui.toggle.setText(if (running) R.string.stop else R.string.start)
        ui.test.isEnabled = running && !busy
        ui.preview.isEnabled = running && !busy
        ui.toggle.isEnabled = !busy
        ui.pair.isEnabled = !busy && !running
        ui.notifyPair.isEnabled = !busy && !running
        ui.paired.isVisible = manager.paired
    }

    private fun runAction(block: suspend () -> Unit) {
        if (busy) return
        lifecycleScope.launch {
            busy = true
            render()
            message(R.string.busy)
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message(failureText(e))
            } catch (_: LinkageError) {
                message(R.string.failed)
            } finally {
                busy = false
                render()
            }
        }
    }

    private fun message(text: Int, vararg args: Any) {
        ui.message.text = getString(text, *args)
        ui.message.isVisible = true
        if (ui.ports.isVisible) Toast.makeText(this, ui.message.text, Toast.LENGTH_SHORT).show()
    }

    private fun showPairing() {
        if (!PairingReply.prompt(this)) {
            message(R.string.notifications_off)
            return
        }
        val settings = "com.android.settings"
        val wireless = Intent(TileService.ACTION_QS_TILE_PREFERENCES).setPackage(settings)
            .putExtra(Intent.EXTRA_COMPONENT_NAME,
                ComponentName(settings, "$settings.development.qstile.DevelopmentTiles\$WirelessDebugging"))
        runCatching { startActivity(wireless) }
            .recoverCatching { startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)) }
            .onFailure { message(R.string.manual_setup) }
    }
}

internal fun failureText(e: Exception) = when (e) {
    is AdbPairingRequiredException -> R.string.need_pair
    is PorterManager.NoPort -> R.string.no_port
    is PorterManager.NoServer -> R.string.no_server
    is IllegalArgumentException -> R.string.bad_input
    else -> R.string.failed
}
