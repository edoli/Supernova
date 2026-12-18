package com.supernova.agent

import android.content.Intent
import android.text.InputFilter
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date
import java.util.UUID

internal fun AlertDialog.secureShow(): AlertDialog {
    window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    show()
    return this
}

internal fun LinearLayout.preview(row: AlertRow, detail: Boolean) = with(context) {
    val alert = row.alert
    val date = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
    place(caption(14, true, R.color.ch_accent).apply { text = row.app.label }, top = 14)
    place(caption(13, color = R.color.ch_faint).apply {
        text = getString(R.string.timeline_source_time, alert.pkg, date.format(Date(alert.time)))
    }, top = 2)
    if (alert.heading.isNotBlank()) place(caption(16, true).apply { text = alert.heading }, top = 10)
    if (alert.text.isNotEmpty()) place(caption(16).apply {
        text = alert.text
        setTextIsSelectable(detail)
    }, top = 5)
    if (alert.removed != null) {
        place(caption(13, color = R.color.ch_faint).apply {
            text = getString(R.string.timeline_removed_at, date.format(Date(alert.removed)))
        }, top = 10)
        if (detail) place(caption(13, color = R.color.ch_faint).apply {
            setText(R.string.timeline_removed_help)
        }, top = 2)
    }
}

internal fun AppCompatActivity.reviewAlerts(rows: List<AlertRow>): AlertDialog {
    val alerts = rows.map { it.alert }
    val question = EditText(this).apply {
        setHint(R.string.timeline_question)
        setText(R.string.timeline_default_question)
        filters = arrayOf(InputFilter.LengthFilter(1500))
        isSaveEnabled = false
        importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO
        imeOptions = imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
    }
    val panel = stack().apply {
        setPadding(px(24), px(8), px(24), px(22))
        place(caption(14, color = R.color.ch_faint).apply { setText(R.string.timeline_notice) })
        place(question, top = 10)
        rows.forEach { preview(it, detail = false) }
    }
    val dialog = MaterialAlertDialogBuilder(this).setTitle(R.string.timeline_review)
        .setView(ScrollView(this).apply { addView(panel) })
        .setNegativeButton(android.R.string.cancel, null)
        .setPositiveButton(R.string.timeline_send, null).create().secureShow()
    val send = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
    send.setOnClickListener {
        val goal = question.text.toString().trim().ifBlank { getString(R.string.timeline_default_question) }
        val request = alertRequest(goal, alerts)
        if (request == null) {
            Toast.makeText(this, R.string.timeline_shorten, Toast.LENGTH_LONG).show()
            return@setOnClickListener
        }
        send.isEnabled = false
        lifecycleScope.launch {
            try {
                val account = PlanAccounts(applicationContext).list().active
                if (!dialog.isShowing || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) || !unlocked()) return@launch
                if (account?.signedIn != true) {
                    startActivity(Intent(this@reviewAlerts, ChatGptActivity::class.java))
                    return@launch
                }
                if (!hasAlertAccess()) {
                    Toast.makeText(this@reviewAlerts, R.string.timeline_denied, Toast.LENGTH_LONG).show()
                    return@launch
                }
                // The model sees only the approved snapshot in a single text turn. No device tool loop.
                val started = AgentWork.start(this@reviewAlerts, UUID.randomUUID().toString(), goal,
                    RunSettings(this@reviewAlerts).read().notify) {
                    PlanResponses.request(context, account.bind(request))
                }
                if (!started) {
                    Toast.makeText(this@reviewAlerts, R.string.run_busy, Toast.LENGTH_SHORT).show()
                    return@launch
                }
                dialog.dismiss()
                startActivity(Intent(this@reviewAlerts, AgentActivity::class.java)
                    .setAction(AgentWork.state.value?.id)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                Toast.makeText(this@reviewAlerts, R.string.task_failed, Toast.LENGTH_LONG).show()
            } finally {
                send.isEnabled = true
            }
        }
    }
    return dialog
}
