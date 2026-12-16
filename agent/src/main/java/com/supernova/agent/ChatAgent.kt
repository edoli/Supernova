package com.supernova.agent

import android.Manifest.permission
import android.app.Activity
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import org.json.JSONArray
import org.json.JSONObject

/** One instance per approved request. Only typed actions, no shell, raw intents or provider URIs from the model. */
internal class ChatAgent(
    private val host: AppCompatActivity,
    private val ui: AgentInteraction,
    private val account: PlanAccount,
    private val options: AgentOptions,
    private val goal: String,
    private val progress: (String) -> Unit
) {
    private val context = host.applicationContext
    private val calendar = AgentCalendar(context)
    private val porter = PorterManager(context)
    private var files: AgentFiles? = null
    private var usedSharedStorage = false
    private var startedPorter = false
    private val loop = AgentLoop(options)
    private val skills = SkillSession(options.skills)
    private val receipts = mutableListOf<String>()
    private val manual = options.run.mode == ApprovalMode.MANUAL
    private fun text(res: Int) = host.getString(res)
    private fun stopped(id: Int): Nothing = throw ToolStopped(id)
    private companion object {
        val chatLock = Mutex()
    }

    suspend fun run(previous: String?): JSONObject {
        if (!chatLock.tryLock()) stopped(R.string.run_busy)
        return try {
            fun activate(skill: AgentSkill) {
                receipts += host.getString(R.string.skill_used, skill.name)
            }
            skills.selected?.let(::activate)
            val report = loop.run(goal, previous, { prompt ->
                ui.foreground()
                val scope = when {
                    files != null -> "picked folder only"
                    currentStorage() == StorageRoute.PICK -> "offer Android all-files settings or a folder picker on first file call"
                    else -> "shared storage"
                }
                skills.plan(JSONObject(prompt).put("fileScope", scope), ::activate) { input, offer ->
                    ui.foreground()
                    progress((receipts + text(R.string.task_wait)).joinToString("\n"))
                    request("agent", input.toString(), offer)
                }
            }, ::execute)
            report.put("toolsUsed", JSONArray(receipts))
        } finally {
            try {
                if (startedPorter) withContext(NonCancellable) {
                    withTimeoutOrNull(5000) { runCatching { porter.stop() } }
                }
            } finally {
                chatLock.unlock()
            }
        }
    }

    fun receipt() = receipts.joinToString("\n")

    private suspend fun request(mode: String, prompt: String, offer: Boolean = false): JSONObject {
        val task = account.bind(JSONObject().put("mode", mode).put("prompt", prompt))
        return PlanResponses.request(context, task, skills.selected, offer)
    }

    private suspend fun review(call: ToolCall, detail: String, gate: Gate, warning: Int? = null) {
        if (gate == Gate.STOP) stopped(R.string.tool_not_granted)
        if (gate == Gate.REVIEW) ui.confirm(call.tool.title,
            listOfNotNull(goal, detail, warning?.let(::text)).filter { it.isNotBlank() }.joinToString("\n\n"))
        ui.foreground()
    }

    private suspend fun execute(call: ToolCall, gate: Gate): ToolOutput {
        ui.foreground()
        if (PlanAccounts(context).list().active?.session != account.session) throw PlanFailure("login")
        val title = text(call.tool.title)
        progress((receipts + host.getString(R.string.agent_running, title)).joinToString("\n"))
        val privateRead = call.tool.access.sharesDetails
        if (call.tool.access == ToolAccess.READ || (privateRead && manual)) review(call, call.arguments(), gate)
        val result = when (call.tool) {
            DeviceTool.DEVICE -> io { context.deviceInfo() }
            DeviceTool.MEDIA_COUNT, DeviceTool.MEDIA_ALBUMS, DeviceTool.MEDIA_LIST -> {
                val reader = MediaQuery(call)
                if (!reader.allowed(host)) {
                    if (Build.VERSION.SDK_INT >= 34 && reader.partialPossible)
                        ui.requirePermissions(reader.permissionName, permission.READ_MEDIA_VISUAL_USER_SELECTED)
                    else ui.requirePermissions(reader.permissionName)
                }
                io { reader.read(context) }
            }
            DeviceTool.FILE_SEARCH, DeviceTool.FILE_READ, DeviceTool.FILE_WRITE, DeviceTool.FOLDER_CREATE,
            DeviceTool.FILE_COPY, DeviceTool.FILE_MOVE, DeviceTool.FILE_RENAME, DeviceTool.FILE_DELETE,
            DeviceTool.FILE_ORGANIZE -> fileCall(call, gate)
            DeviceTool.CALENDARS, DeviceTool.EVENTS, DeviceTool.EVENT_ADD, DeviceTool.EVENT_UPDATE,
            DeviceTool.EVENT_DELETE -> calendarCall(call, gate)
            DeviceTool.NOTIFICATIONS -> notifications(call)
            DeviceTool.APP_SEARCH -> io {
                val apps = context.launchableApps(call.query)
                JSONObject().put("count", apps.size).put("items", JSONArray(apps.take(call.limit).map {
                    JSONObject().put("name", it.name).put("package", it.app.packageName)
                }))
            }
            DeviceTool.APP_OPEN, DeviceTool.APP_CONTROL -> app(call, gate)
            DeviceTool.PORTER_STATUS -> porterStatus()
            DeviceTool.PORTER_START, DeviceTool.PORTER_STOP, DeviceTool.PORTER_TEST -> {
                review(call, call.arguments(), gate, R.string.agent_server)
                when (call.tool) {
                    DeviceTool.PORTER_START -> { startPorter(); porterStatus() }
                    DeviceTool.PORTER_STOP -> {
                        if (DisplayKeeper.held != null || RunSession.active != null) stopped(R.string.run_busy)
                        porter.stop()
                        porterStatus()
                    }
                    else -> io {
                        val id = SessionProvider.connectedSession()?.testDisplay() ?: stopped(R.string.preview_offline)
                        JSONObject().put("createdAndReleased", id > 0)
                    }
                }
            }
            DeviceTool.WEB_SEARCH -> {
                review(call, text(R.string.task_web_detail), gate)
                request("research", goal)
            }
        }
        if (privateRead && gate == Gate.REVIEW) {
            // Review the actual data before sharing. Denial ends this task, with no retry through another tool.
            ui.confirm(call.tool.title, text(R.string.agent_share) + "\n\n" + result.toString(2), R.string.send_now)
        }
        val count = result.optInt("count", -1)
        val note = if (call.tool == DeviceTool.MEDIA_COUNT && count >= 0) {
            val kind = when (call.item) {
                "video" -> R.string.agent_videos
                "audio" -> R.string.agent_audio
                else -> R.string.agent_images
            }
            val scope = if (result.optString("scope").startsWith("selected")) text(R.string.agent_partial) else ""
            host.getString(R.string.agent_count, text(kind), count) + " " + scope
        } else call.tool.receiptStorage(result)?.let { "$title · " + text(it.title) } ?: title
        receipts += note.trim()
        val terminal = call.tool in setOf(DeviceTool.WEB_SEARCH, DeviceTool.APP_OPEN, DeviceTool.APP_CONTROL)
        return ToolOutput(result, terminal)
    }

    private suspend fun <T> io(block: suspend () -> T) = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        if (!context.unlocked()) stopped(R.string.tool_locked)
        block()
    }

    private suspend fun fileCall(call: ToolCall, gate: Gate): JSONObject {
        if (files == null && currentStorage() == StorageRoute.PICK) {
            // Do not silently reinterpret a shared-storage path under a new working directory.
            if (usedSharedStorage) stopped(R.string.storage_disconnected)
            val choice = ui.choose(R.string.storage_choose, listOf(text(R.string.storage_allow), text(R.string.choose_folder)))
            if (choice == 0) {
                ui.open(host.storageSettings())
                if (currentStorage() == StorageRoute.PICK) stopped(R.string.tool_permission_denied)
            } else {
                ui.confirm(R.string.choose_folder, listOf(goal, text(R.string.agent_folder)).joinToString("\n\n"), R.string.choose_folder)
                files = AgentFiles(context, ui.chooseFolder())
            }
        }
        val tree = files
        val shared = if (tree == null) SharedStorage(context, SessionProvider.connectedSession()) else null
        val route = shared?.route ?: StorageRoute.PICK
        usedSharedStorage = shared != null
        val result = if (call.tool.access == ToolAccess.FILES) io {
            when {
                shared != null -> shared.query(call)
                call.tool == DeviceTool.FILE_SEARCH -> checkNotNull(tree).search(call)
                else -> checkNotNull(tree).read(call)
            }
        } else {
            val plan = io { shared?.plan(call) ?: checkNotNull(tree).plan(call) }
            review(call, text(route.title) + "\n" + plan.summary, gate,
                if (call.tool == DeviceTool.FILE_DELETE) R.string.agent_permanent else null)
            io { plan.execute() }
        }
        return result.put("fileAccess", route.name)
    }

    private suspend fun calendarCall(call: ToolCall, gate: Gate): JSONObject {
        val writing = call.tool !in setOf(DeviceTool.CALENDARS, DeviceTool.EVENTS)
        val required = if (writing) arrayOf(permission.READ_CALENDAR, permission.WRITE_CALENDAR)
            else arrayOf(permission.READ_CALENDAR)
        ui.requirePermissions(*required)
        if (!required.all(context::granted)) stopped(R.string.tool_permission_denied)
        if (call.tool == DeviceTool.CALENDARS) return io { calendar.list() }
        if (call.tool == DeviceTool.EVENTS) return io { calendar.search(call) }
        val book = if (call.tool == DeviceTool.EVENT_ADD) {
            val books = io { calendar.choices(call) }
            if (books.isEmpty()) stopped(R.string.tool_no_calendar)
            if (books.size == 1) books.first() else books[ui.choose(R.string.tool_calendars, books.map { it.name })]
        } else null
        val plan = io { calendar.plan(call, book) }
        review(call, plan.summary, gate, R.string.agent_sync)
        return io { plan.execute() }
    }

    private suspend fun notifications(call: ToolCall): JSONObject {
        if (AgentNotifications.current == null) {
            ui.confirm(R.string.tool_alerts, text(R.string.agent_alert_access), R.string.inspect_enable)
            val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME,
                    ComponentName(context, AgentNotifications::class.java).flattenToString())
            ui.open(if (intent.resolveActivity(context.packageManager) == null)
                Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS) else intent)
        }
        return io { AgentNotifications.current?.list(call) ?: stopped(R.string.tool_permission_denied) }
    }

    private fun porterStatus() = JSONObject().put("paired", porter.paired)
        .put("fileAccess", currentStorage().name)
        .put("allFilesGranted", android.os.Environment.isExternalStorageManager())
        .put("running", SessionProvider.connectedSession() != null)
        .put("phoneControls", PreviewAccessibility.connected != null)
        .put("privateDisplayHeld", DisplayKeeper.held != null)

    private suspend fun startPorter() {
        if (SessionProvider.connectedSession() != null) return
        if (!porter.paired) stopped(R.string.agent_pair_first)
        try {
            porter.start(null)
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { stopped(R.string.agent_start_failed) }
    }

    private suspend fun app(call: ToolCall, gate: Gate): JSONObject {
        val key = call.item.trim()
        if (key.isBlank()) stopped(R.string.tool_app_missing)
        val apps = io { context.launchableApps(key) }
        val exact = apps.filter { it.name.equals(key, true) || it.app.packageName.equals(key, true) }
        val candidates = exact.ifEmpty { apps }
        if (candidates.isEmpty()) stopped(R.string.tool_app_missing)
        val target = candidates.singleOrNull() ?: candidates[ui.choose(R.string.run_pick, candidates.map {
            it.name + "\n" + it.app.flattenToShortString()
        })]
        val label = target.name + " (" + target.app.packageName + ")"
        if (gate == Gate.RUN && !goal.contains(target.name, true) && !goal.contains(target.app.packageName, true))
            stopped(R.string.run_scope)
        if (call.tool == DeviceTool.APP_OPEN) {
            review(call, label, gate)
            host.startActivity(Intent.makeMainActivity(target.app).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return answer(host.getString(R.string.agent_opened, target.name))
        }
        if (RunSession.active != null) stopped(R.string.run_busy)
        val virtual = options.run.screen == TargetScreen.VIRTUAL
        val image = virtual && PreviewAccessibility.connected == null
        val start = virtual && SessionProvider.connectedSession() == null
        val notice = listOfNotNull(label, text(options.run.screen.title), text(options.run.mode.title),
            if (start) text(R.string.agent_temporary_server) else null,
            text(if (image) R.string.run_images_consent else R.string.run_nodes_consent))
        review(call, notice.joinToString("\n\n"), gate)
        if (virtual) {
            if (DisplayKeeper.held != null) stopped(R.string.run_held)
            if (start) {
                if (gate == Gate.RUN && ToolAccess.SERVER !in options.grants) stopped(R.string.tool_not_granted)
                startPorter()
                startedPorter = true
            }
        } else {
            if (PreviewAccessibility.connected == null) {
                ui.confirm(R.string.inspect_access, text(R.string.inspect_access_description), R.string.inspect_enable)
                ui.open(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
            if (PreviewAccessibility.connected == null) stopped(R.string.tool_permission_denied)
            if (Build.VERSION.SDK_INT >= 33) ui.requirePermissions(permission.POST_NOTIFICATIONS)
            if (!context.getSystemService(NotificationManager::class.java).areNotificationsEnabled()) stopped(R.string.run_alerts)
        }
        ui.foreground()
        val remaining = options.run.steps - loop.trace.size
        val task = ScreenTask(target.app, target.name, goal, image, account, options.run.copy(steps = remaining),
            owner = currentCoroutineContext().job, skill = skills.selected)
        if (virtual) {
            val result = try {
                ui.open(PreviewActivity.taskIntent(host, task).putExtra("returnResult", true))
            } finally {
                if (RunSession.active?.task === task) RunSession.active?.stop()
            }
            if (result.resultCode != Activity.RESULT_OK) throw CancellationException()
            return answer(result.data?.getStringExtra("result") ?: stopped(R.string.preview_unavailable))
        }
        val run = RunSession(task, context)
        val actions = AutomationLoop(task.options)
        var reason = EndReason.CANCELLED
        return try {
            val result = ScreenRunner(host, run, null, progress).execute(actions)
            reason = result.reason
            answer(listOf(text(reason.title), host.getString(R.string.run_performed, actions.actions.size), result.answer)
                .joinToString("\n"))
        } finally {
            RunSettings(context).record(task, actions.actions, reason)
            if (run.ready.isCompleted) run.report(reason, chat = true)
        }
    }
}
