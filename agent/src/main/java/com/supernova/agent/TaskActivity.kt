package com.supernova.agent

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.Intent
import android.content.SharedPreferences
import android.os.Bundle
import android.speech.RecognizerIntent
import android.text.InputFilter
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.text.DateFormat
import java.util.Calendar
import java.util.Date

internal object TaskPrompt {
    private const val WEB = "/web"

    fun parse(input: String, previous: String? = null): JSONObject? {
        val draft = input.trim()
        val web = draft.startsWith(WEB, ignoreCase = true) &&
            (draft.length == WEB.length || draft[WEB.length].isWhitespace())
        val question = if (web) draft.drop(WEB.length).trimStart() else draft
        if (question.isEmpty()) return null
        val text = if (previous == null) question else "$question\n\n---\n$previous"
        return JSONObject().put("mode", if (web) "research" else "chat").put("prompt", text)
    }

    fun restore(request: JSONObject): String {
        val text = request.optString("prompt")
        return if (request.optString("mode") == "research") "$WEB $text" else text
    }
}

internal class TaskActivity : ToolActivity(R.string.workspace) {
    private var enabledSkills = emptyList<AgentSkill>()
    private val interaction = AgentInteraction(this)
    private var interactive: Job? = null
    private var working = false
    private val tasks by lazy { Tasks(applicationContext) }
    private var selected: String? = null
    private lateinit var prompt: EditText
    private lateinit var follow: MaterialCheckBox
    private lateinit var result: TextView
    private lateinit var state: TextView
    private lateinit var connection: MaterialButton
    private lateinit var usage: MaterialButton
    private var account: PlanAccount? = null
    private var firstLogin = false
    private lateinit var cancel: MaterialButton
    private lateinit var exports: LinearLayout
    private var report: Report? = null
    private var saving: String? = null
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == selected || key == null) render()
    }
    private val voice = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        it.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.let(prompt::append)
    }
    private val save = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { response ->
        val uri = response.data?.data ?: return@registerForActivityResult
        if (response.resultCode != RESULT_OK) return@registerForActivityResult
        val doc = report ?: return@registerForActivityResult
        val format = saving ?: return@registerForActivityResult
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    checkNotNull(contentResolver.openOutputStream(uri, "wt")).use { stream ->
                        when (format) {
                            "html" -> stream.write(doc.html().toByteArray())
                            "pdf" -> doc.pdf(stream)
                            "pptx" -> Presentation.write(doc, stream)
                            else -> error("format")
                        }
                    }
                }.isSuccess
            }
            toast(if (ok) R.string.saved else R.string.save_error)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val incoming = draft(intent)
        savedInstanceState?.let { saving = it.getString("format") }
        selected = if (savedInstanceState != null) savedInstanceState.getString("id")
            else if (incoming == null) tasks.history().firstOrNull()?.getString("id") else null
        connection = button(R.string.connecting, primary = true) { openAccount() }
        usage = button(R.string.plan_usage) { managePlan() }
        usage.isVisible = false
        label(R.string.workspace_tip)
        prompt = EditText(this).apply {
            minLines = 3
            maxLines = 7
            filters = arrayOf(InputFilter.LengthFilter(6000))
            setHint(R.string.task_hint)
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            setText(savedInstanceState?.getString("draft") ?: incoming ?: currentPrompt())
            content.addView(this, -1, -2)
        }
        follow = MaterialCheckBox(this).apply {
            setText(R.string.follow)
            content.addView(this, -1, -2)
        }
        val actions = row()
        button(R.string.voice, actions) {
            if (working) return@button
            runCatching {
                voice.launch(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM))
            }.onFailure { toast(R.string.voice_missing) }
        }
        button(R.string.task_send, actions, true) { review() }
        button(R.string.run_title) {
            if (working) return@button
            startActivity(Intent(this, AutomationActivity::class.java)
                .putExtra("draft", prompt.text.toString().trim().take(2000)))
        }
        val nav = row()
        button(R.string.new_task, nav) { choose(null) }
        button(R.string.history, nav) { history() }
        state = label().apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        cancel = button(R.string.task_stop) {
            if (working) {
                interactive?.cancel()
                return@button
            }
            selected?.let { lifecycleScope.launch(Dispatchers.IO) { tasks.cancel(it) } }
        }
        exports = row()
        mapOf("html" to "text/html", "pdf" to "application/pdf",
            "pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation").forEach { (format, mime) ->
            button(0, exports) {
                saving = format
                val title = report?.title.orEmpty().filter { it.isLetterOrDigit() || it == ' ' }.trim().take(55)
                save.launch(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType(mime).putExtra(Intent.EXTRA_TITLE, "${title.ifEmpty { "Supernova" }}.$format"))
            }.text = format.uppercase()
        }
        result = label().apply { setTextIsSelectable(true) }
    }

    private fun current() = selected?.let(tasks::get)

    private fun draft(intent: Intent): String? = if (intent.action == Intent.ACTION_SEND)
        intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString() else intent.getStringExtra("draft")

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (working) return
        setIntent(intent)
        draft(intent)?.let {
            choose(null)
            prompt.setText(it)
            scroll.scrollTo(0, 0)
        }
    }

    private fun currentPrompt() = current()?.optJSONObject("request")?.let(TaskPrompt::restore).orEmpty()

    private fun choose(id: String?) {
        if (working) return
        selected = id
        prompt.setText(currentPrompt())
        follow.isChecked = false
        render()
    }

    override fun onStart() {
        super.onStart()
        refreshAccount()
        tasks.prefs.registerOnSharedPreferenceChangeListener(listener)
        render()
    }

    override fun onStop() {
        tasks.prefs.unregisterOnSharedPreferenceChangeListener(listener)
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("format", saving)
        outState.putString("id", selected)
        outState.putString("draft", prompt.text.toString())
    }

    private fun openAccount() {
        startActivity(Intent(this, ChatGptActivity::class.java).putExtra("login", firstLogin))
    }

    private fun refreshAccount() {
        connection.setText(R.string.connecting)
        connection.isEnabled = false
        account = null
        lifecycleScope.launch {
            val accounts = runCatching { PlanAccounts(applicationContext).list() }.getOrNull()
            enabledSkills = withContext(Dispatchers.IO) {
                SkillStore(applicationContext).list().filter { it.enabled }.map { it.skill }
            }
            firstLogin = accounts?.entries?.isEmpty() == true
            val active = accounts?.active
            account = active
            connection.text = when {
                active != null -> getString(R.string.plan_status, active.model.ifBlank {
                    getString(if (active.managed) R.string.codex_auto_model else R.string.auto_model)
                })
                firstLogin -> getString(if (CodexEngine.available(this@TaskActivity)) R.string.codex_login else R.string.continue_chatgpt)
                else -> getString(R.string.open_account)
            }
            usage.isVisible = active != null
            connection.isEnabled = !working
        }
    }

    private fun review() {
        if (working) return toast(R.string.run_busy)
        val active = account ?: return openAccount()
        val previous = if (follow.isChecked) report?.plain()?.take(9000) else null
        val raw = prompt.text.toString()
        val draft = TaskPrompt.parse(raw, previous)
        if (draft == null) { prompt.requestFocus(); return }
        val request = active.bind(draft)
        val text = request.getString("prompt")
        val mention = SkillChoice.mention(raw)
        if (mention != null && enabledSkills.none { it.name == mention }) return toast(R.string.skill_missing)
        interaction.review(active, text, request.getString("mode") == "research", enabledSkills, mention,
            { schedule(request) }) { options ->
            if (options == null) submit(request, System.currentTimeMillis())
            else runChat(active, raw.trim(), previous, options)
        }
    }

    private fun runChat(active: PlanAccount, goal: String, previous: String?, options: AgentOptions) {
        if (working || !unlocked()) return
        selected = null
        report = null
        render()
        working = true
        connection.isEnabled = false
        usage.isEnabled = false
        prompt.isEnabled = false
        follow.isChecked = false
        cancel.isVisible = true
        scroll.post { scroll.smoothScrollTo(0, state.top) }
        interactive = lifecycleScope.launch {
            val objective = SkillChoice.mention(goal)?.let { goal.drop(it.length + 1).trim().ifEmpty { goal } } ?: goal
            val agent = ChatAgent(this@TaskActivity, interaction, active, options, objective) { state.text = it }
            var failure = 0
            try {
                val response = agent.run(previous)
                response.report()
                val request = JSONObject().put("prompt", goal).put("mode", "chat")
                selected = withContext(Dispatchers.IO) { tasks.completed(request, response) }
            } catch (e: CancellationException) {
                failure = R.string.task_cancelled
                throw e
            } catch (e: ToolStopped) {
                failure = e.messageId
            } catch (e: PlanFailure) {
                failure = when (e.reason) {
                    "sensitive" -> R.string.run_sensitive
                    "scope" -> R.string.run_scope
                    "run_busy" -> R.string.run_busy
                    "run_alerts" -> R.string.run_alerts
                    else -> planMessage(e.reason)
                }
            } catch (_: SecurityException) { failure = R.string.tool_permission_denied }
            catch (_: TooManyFiles) { failure = R.string.tool_too_large }
            catch (_: Exception) { failure = R.string.tool_failed }
            finally {
                working = false
                connection.isEnabled = true
                usage.isEnabled = true
                prompt.isEnabled = true
                render()
                if (failure != 0) state.text = listOf(agent.receipt(), getString(failure))
                    .filter { it.isNotBlank() }.joinToString("\n")
                scroll.post { scroll.smoothScrollTo(0, state.top) }
            }
        }
    }

    private fun schedule(request: JSONObject) {
        val whenTo = Calendar.getInstance().apply { add(Calendar.MINUTE, 5) }
        DatePickerDialog(this, { _, year, month, day ->
            TimePickerDialog(this, { _, hour, minute ->
                whenTo.set(year, month, day, hour, minute, 0)
                val time = whenTo.timeInMillis
                if (time <= System.currentTimeMillis()) { toast(R.string.schedule); return@TimePickerDialog }
                confirm(R.string.schedule, DateFormat.getDateTimeInstance().format(Date(time)) + "\n" +
                    getString(R.string.scheduled_help), R.string.schedule) { submit(request, time) }
            }, whenTo.get(Calendar.HOUR_OF_DAY), whenTo.get(Calendar.MINUTE), true).show()
        }, whenTo.get(Calendar.YEAR), whenTo.get(Calendar.MONTH), whenTo.get(Calendar.DAY_OF_MONTH)).show()
    }

    private fun submit(request: JSONObject, time: Long) {
        lifecycleScope.launch {
            try {
                selected = withContext(Dispatchers.IO) { tasks.submit(request, time) }
                follow.isChecked = false
                render()
                scroll.post { scroll.smoothScrollTo(0, state.top) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) { toast(R.string.task_failed) }
        }
    }

    private fun render() {
        if (working) return
        val job = current()
        val status = job?.optString("state")
        report = job?.optJSONObject("result")?.report()
        state.text = when (status) {
            "queued" -> getString(R.string.scheduled, DateFormat.getDateTimeInstance().format(Date(job.getLong("time"))))
            "running" -> getString(R.string.task_wait)
            "cancelled" -> getString(R.string.task_cancelled)
            "done" -> {
                val steps = job.optJSONObject("result")?.optJSONArray("toolsUsed")
                val trace = if (steps == null) "" else (0 until steps.length()).joinToString(" → ") { steps.getString(it) }
                listOf(trace, getString(R.string.task_done)).filter { it.isNotBlank() }.joinToString("\n")
            }
            null -> ""
            else -> getString(planMessage(status))
        }
        cancel.isVisible = status == "running" || status == "queued"
        exports.isVisible = report != null
        follow.isVisible = report != null
        result.text = report?.plain()
    }

    private fun history() {
        if (working) return toast(R.string.run_busy)
        val recent = tasks.history()
        if (recent.isEmpty()) return toast(R.string.history_none)
        val rows = recent.map {
            val date = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(it.getLong("created")))
            date + "  " + it.getJSONObject("request").getString("prompt").take(64)
        }.toTypedArray()
        MaterialAlertDialogBuilder(this).setTitle(R.string.history)
            .setItems(rows) { _, i -> choose(recent[i].getString("id")) }
            .setNegativeButton(android.R.string.cancel, null)
            .setNeutralButton(R.string.clear_history) { _, _ ->
                confirm(R.string.clear_history, getString(R.string.clear_check), R.string.clear_history) {
                    lifecycleScope.launch {
                        withContext(Dispatchers.IO) { tasks.clear() }
                        choose(null)
                    }
                }
            }.show()
    }

    private fun toast(id: Int) = Toast.makeText(this, id, Toast.LENGTH_LONG).show()
}
