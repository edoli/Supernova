package com.supernova.agent

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.speech.RecognizerIntent
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.ImageView
import android.widget.Toast
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.GravityCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.drawerlayout.widget.DrawerLayout
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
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
import java.util.UUID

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

internal open class TaskActivity : AppCompatActivity() {
    private lateinit var ui: ChatLayout
    internal val interaction = AgentInteraction(this)
    private val tasks by lazy { Tasks(applicationContext) }
    private val adapter = ChatAdapter(this)
    private var enabledSkills = emptyList<AgentSkill>()
    private var account: PlanAccount? = null
    private var firstLogin = false
    private var autoSend = false
    private var chat = UUID.randomUUID().toString()
    private var summaries = emptyList<ChatSummary>()
    private var turns = emptyList<Turn>()
    private var limit = PAGE
    var hasEarlier = false
        private set
    private var loading: Job? = null
    private var ready = false
    private var transient: Turn? = null
    private var observed: String? = null
    private var saving: String? = null
    private var exportId: String? = null
    private val working get() = AgentWork.active != null
    private val prompt get() = ui.input

    private val voice = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (!working) it.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.let(prompt::append)
    }
    private val save = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { response ->
        val uri = response.data?.data ?: return@registerForActivityResult
        if (response.resultCode != RESULT_OK) return@registerForActivityResult
        val id = exportId ?: return@registerForActivityResult
        val format = saving ?: return@registerForActivityResult
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    val doc = checkNotNull(tasks.get(id)?.getJSONObject("result")?.report())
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
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        ui = ChatLayout(this)
        setContentView(ui.drawer)
        ui.list.adapter = adapter
        ViewCompat.setOnApplyWindowInsetsListener(ui.drawer) { _, insets ->
            val areas = insets.getInsets(WindowInsetsCompat.Type.systemBars() or
                WindowInsetsCompat.Type.ime() or WindowInsetsCompat.Type.displayCutout())
            for (panel in listOf(ui.main, ui.side)) panel.setPadding(areas.left, areas.top, areas.right, areas.bottom)
            insets
        }
        val close = onBackPressedDispatcher.addCallback(this, false) { ui.drawer.closeDrawers() }
        ui.drawer.addDrawerListener(object : DrawerLayout.SimpleDrawerListener() {
            override fun onDrawerOpened(drawerView: View) { close.isEnabled = true }
            override fun onDrawerClosed(drawerView: View) { close.isEnabled = false }
        })
        savedInstanceState?.let {
            saving = it.getString("format")
            exportId = it.getString("exportId")
            chat = it.getString("chat") ?: chat
        }
        setDraft(savedInstanceState?.getString("draft") ?: draft(intent).orEmpty())
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { tasks.changes.collect { refresh() } }
                AgentWork.state.collect { state -> state?.let(::observeTurn) }
            }
        }
    }

    private fun draft(intent: Intent): String? = when {
        this is AgentActivity -> null
        intent.action == Intent.ACTION_SEND -> intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
        else -> intent.getStringExtra("draft")
    }?.take(6000)

    private fun observeTurn(state: AgentState) {
        val returning = intent.action == state.id
        // An unread result from another chat must not replace an explicit new chat.
        val showResult = AgentWork.unviewed == state.id && prompt.text.isEmpty() &&
            (intent.action != ACTION_NEW_CHAT || chat == state.chat)
        if (!state.running && observed != state.id && !returning && !showResult) return
        if (returning) intent.action = null
        if (chat != state.chat) {
            chat = state.chat
            limit = PAGE
            turns = emptyList()
            ready = false
            setDraft("")
            refresh()
        }
        observed = if (state.running) state.id else null
        transient = state.turn
        if (!state.running) {
            AgentWork.viewed(state.id)
            if (state.turn != null && prompt.text.isEmpty()) setDraft(state.turn.question)
            ready = false
            refresh()
        }
        render(scroll = false)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action != null && intent.action == AgentWork.state.value?.id) {
            setIntent(intent)
            AgentWork.state.value?.let(::observeTurn)
            return
        }
        if (working) return
        setIntent(intent)
        if (this is AgentActivity && intent.action == ACTION_NEW_CHAT) newChat()
        else draft(intent)?.let { newChat(); setDraft(it) }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("format", saving)
        outState.putString("exportId", exportId)
        outState.putString("chat", chat)
        outState.putString("draft", prompt.text.toString())
    }

    override fun onStart() {
        super.onStart()
        val mode = RunSettings(this).read().mode
        ui.mode.setText(mode.title)
        autoSend = mode == ApprovalMode.AUTO
        ui.autoHint.isVisible = autoSend
        lifecycleScope.launch {
            val accounts = runCatching { PlanAccounts(applicationContext).list() }.getOrNull()
            enabledSkills = withContext(Dispatchers.IO) {
                SkillStore(applicationContext).list().filter { it.enabled }.map { it.skill }
            }
            firstLogin = accounts?.entries?.isEmpty() == true
            account = accounts?.active
            ui.account.text = account?.label ?: getString(R.string.chat_login)
            ui.model.text = account?.let {
                it.model.ifBlank { if (it.managed) "Codex" else "ChatGPT" }
            } ?: getString(R.string.chat_login)
            ui.model.isVisible = true
            updateTitle()
        }
    }

    private fun updateTitle() {
        val name = summaries.find { it.id == chat }?.title
        ui.title.textSize = if (name == null) 19f else 16f
        ui.title.text = name ?: getString(R.string.title)
        ui.title.contentDescription = ui.title.text.toString() + ", " + getString(R.string.chat_model)
    }

    fun hideKeyboard() {
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(prompt.windowToken, 0)
    }

    private fun setDraft(value: String) {
        prompt.setText(value)
        prompt.setSelection(prompt.length())
    }

    private fun navigate(screen: Class<*>) {
        if (working) return toast(R.string.run_busy)
        ui.drawer.closeDrawers()
        startActivity(Intent(this, screen))
    }

    fun settings() = navigate(AgentSettingsActivity::class.java)
    fun notificationTimeline() = navigate(NotificationTimelineActivity::class.java)
    fun openRunSettings() = navigate(RunSettingsActivity::class.java)
    fun openAccount() {
        if (working) return toast(R.string.run_busy)
        ui.drawer.closeDrawers()
        startActivity(Intent(this, ChatGptActivity::class.java).putExtra("login", firstLogin))
    }

    fun showAccountMenu() {
        ChatSheet(this).apply {
            item(R.drawable.ch_user, R.string.chat_model, ::openAccount)
            if (account != null) item(R.drawable.ch_globe, R.string.chat_usage) { managePlan() }
            item(R.drawable.ch_settings, R.string.chat_settings, ::settings)
        }.show()
    }

    fun showTools() {
        if (working) return
        hideKeyboard()
        ChatSheet(this).apply {
            if (prompt.text.isNotBlank() && autoSend) {
                item(R.drawable.ch_shield, R.string.review_schedule, ::reviewDraft)
            }
            item(R.drawable.ch_globe, R.string.chat_web) {
                val text = prompt.text.toString()
                setDraft(if (text.startsWith("/web ")) text.drop(5) else "/web $text")
                prompt.requestFocus()
                prompt.post { getSystemService(InputMethodManager::class.java).showSoftInput(prompt, 0) }
            }
            if (SCREEN_AUTOMATION_ENABLED) item(R.drawable.ch_display, R.string.run_title) {
                startActivity(Intent(this@TaskActivity, AutomationActivity::class.java)
                    .putExtra("draft", prompt.text.toString()))
            }
            item(R.drawable.ch_display, R.string.preview_start) {
                if (SessionProvider.connectedSession() != null) navigate(PreviewActivity::class.java)
                else { toast(R.string.preview_offline); settings() }
            }
            item(R.drawable.ch_mark, R.string.chat_skills) { navigate(SkillsActivity::class.java) }
            item(R.drawable.ch_folder, R.string.files) { navigate(FilesActivity::class.java) }
        }.show()
    }

    fun viewDisplay() {
        val work = AgentWork.active ?: return
        if (work.preview != null && unlocked()) startActivity(AgentViewer.intent(this, work.id))
    }

    fun dictate() {
        if (working) return
        runCatching {
            voice.launch(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM))
        }.onFailure { toast(R.string.voice_missing) }
    }

    fun export(turn: Turn) {
        val doc = turn.report ?: return
        val formats = listOf("html" to "text/html", "pdf" to "application/pdf",
            "pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation")
        MaterialAlertDialogBuilder(this).setTitle(R.string.chat_export)
            .setItems(formats.map { it.first.uppercase() }.toTypedArray()) { _, index ->
                val (format, mime) = formats[index]
                saving = format
                exportId = turn.id
                val name = doc.title.filter { it.isLetterOrDigit() || it == ' ' }.trim().take(55)
                save.launch(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType(mime).putExtra(Intent.EXTRA_TITLE, "${name.ifEmpty { "Supernova" }}.$format"))
            }.show()
    }

    fun openHistory() {
        hideKeyboard()
        ui.search.text.clear()
        ui.historyScroll.scrollTo(0, 0)
        ui.drawer.openDrawer(GravityCompat.START)
    }

    fun newChat() = choose(UUID.randomUUID().toString())

    private fun choose(id: String) {
        if (working) return toast(R.string.run_busy)
        ui.drawer.closeDrawers()
        hideKeyboard()
        if (id == chat) return
        ready = false
        chat = id
        limit = PAGE
        transient = null
        turns = emptyList()
        setDraft("")
        render()
        refresh()
    }

    fun filterHistory() {
        val panel = ui.history
        val query = ui.search.text.toString().trim()
        val rows = summaries.filter { it.title.contains(query, true) || it.preview.contains(query, true) }
        ui.clear.isVisible = summaries.isNotEmpty()
        panel.removeAllViews()
        if (rows.isEmpty()) {
            panel.place(caption(15, color = R.color.ch_faint).apply {
                gravity = Gravity.CENTER
                setText(if (query.isBlank()) R.string.chat_empty else R.string.chat_no_match)
            }, top = 38)
            return
        }
        val midnight = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val today = midnight.timeInMillis
        midnight.add(Calendar.DATE, -1)
        var group = 0
        for (summary in rows) {
            val section = when {
                summary.time >= today -> R.string.chat_today
                summary.time >= midnight.timeInMillis -> R.string.chat_yesterday
                else -> R.string.chat_older
            }
            if (section != group) {
                group = section
                panel.place(caption(13, true, R.color.ch_faint).apply { setText(section) }, top = 18, start = 14, bottom = 6)
            }
            val row = stack().apply {
                background = press(16, if (chat == summary.id) R.color.ch_chip else null)
                setPadding(px(14), px(12), px(14), px(12))
                place(caption(16, true).apply { text = summary.title; oneLine() })
                place(caption(13, color = R.color.ch_faint).apply { text = summary.preview; oneLine() }, top = 3)
                setOnClickListener { choose(summary.id) }
                setOnLongClickListener { remove(summary.id); true }
            }
            panel.place(row)
        }
        panel.place(caption(12, color = R.color.ch_faint).apply { setText(R.string.chat_info) },
            top = 24, start = 14, bottom = 14)
    }

    fun clearAll() = remove(null)

    private fun remove(id: String?) {
        if (working) return toast(R.string.run_busy)
        val title = if (id == null) R.string.clear_history else R.string.chat_delete
        confirm(title, getString(if (id == null) R.string.clear_check else R.string.chat_confirm_delete), title) {
            lifecycleScope.launch {
                withContext(Dispatchers.IO) { tasks.delete(id) }
                if (id == null || id == chat) newChat()
            }
        }
    }

    fun loadMore() {
        limit += PAGE
        refresh(earlier = true)
    }

    private fun refresh(earlier: Boolean = false) {
        loading?.cancel()
        val id = chat
        val count = limit
        loading = lifecycleScope.launch {
            val (recent, messages) = try {
                withContext(Dispatchers.IO) { tasks.conversations() to tasks.messages(id, count + 1) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) { return@launch toast(R.string.chat_error) }
            val old = turns
            val more = hasEarlier
            hasEarlier = messages.size > count
            turns = messages.takeLast(count)
            summaries = recent
            ready = true
            updateTitle()
            filterHistory()
            render(earlier, old != turns, more != hasEarlier)
        }
    }

    private fun render(earlier: Boolean = false, scroll: Boolean = true, pageChanged: Boolean = false) {
        val items = turns + listOfNotNull(transient)
        val previousCount = adapter.itemCount
        val manager = ui.list.layoutManager as LinearLayoutManager
        val canFollow = !ui.list.canScrollVertically(1) || previousCount < items.size
        ui.showMessages(items.isNotEmpty())
        adapter.submitList(items) {
            if (pageChanged && items.isNotEmpty()) adapter.notifyItemChanged(0)
            if (earlier) manager.scrollToPositionWithOffset((items.size - previousCount).coerceAtLeast(0), 0)
            else if (scroll && items.isNotEmpty() && canFollow) manager.scrollToPositionWithOffset(items.lastIndex, 0)
        }
        val stop = canStop()
        ui.send.setImageResource(if (stop) R.drawable.ch_stop else R.drawable.ch_send)
        ui.send.contentDescription = getString(when {
            stop -> R.string.task_stop
            autoSend -> R.string.send_now
            else -> R.string.chat_send
        })
        ui.send.tooltipText = ui.send.contentDescription
        ui.mic.isEnabled = !working
        ui.tools.isEnabled = !working
        ui.viewer.isVisible = AgentWork.active?.preview != null
        ui.tools.isVisible = !ui.viewer.isVisible
        ui.send.isEnabled = ready || stop
        ui.updateSend()
    }

    fun canStop() = working

    fun cancelScheduled(turn: Turn) {
        if (turn.pending) lifecycleScope.launch(Dispatchers.IO) { tasks.cancel(turn.id) }
    }

    fun sendOrStop() {
        if (working) { AgentWork.active?.stop(); return }
        sendDraft(forceReview = false)
    }

    fun reviewDraft() {
        if (!working) sendDraft(forceReview = true)
    }

    private fun sendDraft(forceReview: Boolean) {
        if (!ready) return
        val raw = prompt.text.toString().trim()
        val request = TaskPrompt.parse(raw) ?: run { prompt.requestFocus(); return }
        val active = account ?: return openAccount()
        val mention = SkillChoice.mention(raw)
        if (mention != null && enabledSkills.none { it.name == mention }) return toast(R.string.skill_missing)
        val lastId = turns.lastOrNull()?.id
        val errorId = transient?.id
        val memory = ChatMemory.recent(turns)
        val id = chat
        active.bind(request)
        hideKeyboard()
        interaction.review(active, request.getString("prompt"), request.getString("mode") == "research",
            enabledSkills, mention, memory, forceReview, { previous ->
                if (chat == id) schedule(request.put("previous", previous))
            }) { options, previous ->
            if (chat != id || account?.session != active.session || working) return@review
            if (options == null) submit(request.put("previous", previous), System.currentTimeMillis())
            else runChat(active, raw, previous, options, lastId, errorId)
        }
    }

    private fun runChat(active: PlanAccount, goal: String, previous: String?, options: AgentOptions,
                        lastId: String?, errorId: String?) {
        if (working || !unlocked()) return
        if (!AgentWork.startChat(this, chat, goal, active, previous, options, lastId, errorId)) return toast(R.string.run_busy)
        setDraft("")
        prompt.clearFocus()
        AgentWork.state.value?.let(::observeTurn)
    }

    private fun confirm(title: Int, message: String, positive: Int, yes: () -> Unit) {
        MaterialAlertDialogBuilder(this).setTitle(title).setMessage(message)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(positive) { _, _ -> yes() }.show()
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
        val id = chat
        ready = false
        ui.send.isEnabled = false
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { tasks.submit(id, request, time) }
                if (id == chat) {
                    transient = null
                    setDraft("")
                    refresh()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                toast(R.string.task_failed)
                refresh()
            }
        }
    }

    private fun toast(id: Int) = Toast.makeText(this, id, Toast.LENGTH_LONG).show()

    private companion object { const val PAGE = 30 }
}
