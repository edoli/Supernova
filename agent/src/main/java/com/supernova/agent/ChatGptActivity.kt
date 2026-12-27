package com.supernova.agent

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.browser.customtabs.CustomTabsIntent
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal fun Context.managePlan() {
    CustomTabsIntent.Builder().build().launchUrl(this, Uri.parse("https://chatgpt.com/settings/usage"))
}

internal fun planMessage(reason: String?) = when (reason) {
    "skydive_login" -> R.string.skydive_login
    "skydive" -> R.string.skydive_failed
    "skydive_blocked" -> R.string.skydive_blocked
    "skydive_connection" -> R.string.skydive_connection
    "skydive_protocol" -> R.string.skydive_protocol
    "skydive_unsupported" -> R.string.skydive_unsupported
    "skydive_service" -> R.string.skydive_service
    "skydive_size" -> R.string.skydive_size
    "skydive_stale" -> EndReason.STALE.title
    "skydive_timeout" -> R.string.skydive_timeout
    "skill" -> R.string.skill_missing
    "permission" -> R.string.plan_permission
    "login" -> R.string.plan_login
    "limit" -> R.string.plan_limit
    "network" -> R.string.plan_network
    "model" -> R.string.plan_model
    "identity" -> R.string.plan_identity
    "denied" -> R.string.plan_denied
    "login_limit" -> R.string.codex_login_limit
    "login_callback" -> R.string.codex_login_callback
    "login_exchange" -> R.string.codex_login_exchange
    "login_storage" -> R.string.codex_login_storage
    "login_incomplete" -> R.string.codex_login_incomplete
    "login_busy" -> R.string.signin_busy
    "timeout" -> R.string.plan_timeout
    "engine" -> R.string.codex_error
    "search" -> R.string.task_search_failed
    else -> R.string.task_failed
}

internal class ChatGptActivity : ToolActivity(R.string.plan_title) {
    private val accounts by lazy { PlanAccounts(this) }
    private var action: Job? = null
    private var engineChecked = false
    private val native by lazy { CodexEngine.available(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        refresh(intent.getBooleanExtra("login", false) && savedInstanceState == null)
    }

    private fun refresh(start: Boolean = false, error: Int? = null) {
        lifecycleScope.launch {
            val state = try {
                accounts.list()
            } catch (_: Exception) {
                content.removeAllViews()
                label(R.string.plan_identity)
                return@launch
            }
            content.removeAllViews()
            label(if (native) R.string.codex_info else R.string.plan_info)
            if (error != null) label(error)
            val selected = state.active
            if (selected != null) {
                label().text = getString(R.string.active_account, selected.label)
                button(0, primary = true) { models(selected) }.text = getString(R.string.select_model,
                    selected.model.ifBlank { getString(if (selected.managed) R.string.codex_auto_model else R.string.auto_model) })
                button(R.string.plan_usage) { managePlan() }
                button(if (selected.managed) R.string.codex_relogin else R.string.plan_reauth) { login(selected.id) }
                button(R.string.plan_sign_out) {
                    confirm(R.string.plan_sign_out, getString(R.string.plan_sign_out_check), R.string.plan_sign_out) {
                        runAction { if (!accounts.logout(selected)) message(R.string.plan_revoke_failed) }
                    }
                }
            }
            for (account in state.entries.filter { it.id != selected?.id }) {
                val title = if (account.signedIn) R.string.plan_switch else R.string.plan_reauth
                button(0) {
                    if (account.signedIn) runAction { accounts.select(account.id) }
                    else login(account.id)
                }.text = getString(title) + " · " + account.label
            }
            val new = state.entries.isEmpty()
            val loginLabel = when {
                native -> if (new) R.string.codex_login else R.string.codex_account_add
                new -> R.string.continue_chatgpt
                else -> R.string.plan_add
            }
            button(loginLabel, primary = selected == null) { login(null) }
            if (native) {
                button(R.string.codex_device) { login(null, device = true) }
                label().text = getString(R.string.codex_ready, BuildConfig.CODEX_VERSION)
                if (engineChecked) label(R.string.codex_ok)
                button(R.string.codex_test) {
                    engineChecked = false
                    runAction {
                        CodexEngine.checkEngine(this@ChatGptActivity)
                        engineChecked = true
                    }
                }
            } else label(R.string.codex_fallback)
            if (start && new) login(null)
        }
    }

    private fun login(id: String?, device: Boolean = false) {
        val managed = if (id == null) native else id.startsWith("codex:")
        fun open(link: String) = CustomTabsIntent.Builder().build().launchUrl(this, Uri.parse(link))
        val status = when {
            device -> R.string.codex_device_wait
            managed -> R.string.codex_login_wait
            else -> R.string.plan_browser
        }
        runAction(status) {
            val welcome = LoginKeeper.during(this) {
                if (managed) {
                    accounts.loginCodex(id, device) { link, code ->
                        if (code == null) open(link)
                        else {
                            content.removeAllViews()
                            label().text = getString(R.string.codex_device_help, code)
                            button(R.string.codex_verify, primary = true) { open(link) }
                            cancelLoginButton()
                        }
                    }
                } else {
                    accounts.login(id, getString(R.string.plan_return)) { link -> open(link) }
                }
            }
            if (welcome) {
                MaterialAlertDialogBuilder(this).setTitle(R.string.plan_title).setMessage(R.string.plan_welcome)
                    .setNeutralButton(R.string.plan_usage) { _, _ -> managePlan() }
                    .setPositiveButton(android.R.string.ok, null).show()
            }
        }
    }

    private fun models(account: PlanAccount) {
        runAction {
            val choices = accounts.models(account.session)
            val default = if (account.managed) R.string.codex_auto_model else R.string.auto_model
            val labels = listOf(getString(default)) + choices.map { it.label }
            val checked = choices.indexOfFirst { it.slug == account.model } + 1
            MaterialAlertDialogBuilder(this).setTitle(R.string.plan_title)
                .setSingleChoiceItems(labels.toTypedArray(), checked) { dialog, i ->
                    dialog.dismiss()
                    runAction { accounts.setModel(account, choices.getOrNull(i - 1)?.slug.orEmpty()) }
                }.setNegativeButton(android.R.string.cancel, null).show()
        }
    }

    private fun runAction(status: Int = R.string.busy, block: suspend () -> Unit) {
        if (action?.isActive == true) return
        content.removeAllViews()
        label(status)
        action = lifecycleScope.launch {
            val error = try {
                block()
                null
            } catch (e: CancellationException) {
                if (!isFinishing && !isDestroyed) refresh()
                throw e
            } catch (e: PlanFailure) {
                planMessage(e.reason)
            } catch (_: Exception) {
                R.string.plan_error
            }
            refresh(error = error)
        }
        if (status != R.string.busy) cancelLoginButton()
    }

    private fun cancelLoginButton() {
        button(android.R.string.cancel) {
            action?.cancel()
        }
    }

    private fun message(id: Int) = Toast.makeText(this, id, Toast.LENGTH_LONG).show()
}
