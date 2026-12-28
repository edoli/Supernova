package com.supernova.agent

import android.Manifest.permission
import android.app.NotificationManager
import android.content.Intent
import android.os.Build
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/** One instance per approved request. A shell proposal is reviewed separately for execution and sharing. */
internal class ChatAgent(
    private val work: AgentWork,
    private val account: PlanAccount,
    private val options: AgentOptions,
    private val goal: String
) {
    private val context = work.context
    private suspend fun requirePermissions(vararg names: String) {
        if (!names.all(context::granted)) work.ask { this.requirePermissions(*names) }
    }

    private val calendar = AgentCalendar(context)
    private val porter = PorterManager(context)
    private var files: AgentFiles? = null
    private var usedSharedStorage = false
    private var temporaryPorter: IPorterSession? = null
    private var history: String? = null
    private val loop = AgentLoop(options)
    private val directory by lazy { AppDirectory(context.launchableApps(), goal) }
    private suspend fun apps() = io { directory }
    private val skills = SkillSession(options.skills)
    private val receipts = mutableListOf<String>()
    private val manual = options.run.mode == ApprovalMode.MANUAL
    private fun text(res: Int) = context.getString(res)
    private fun stopped(id: Int): Nothing = throw ToolStopped(id)

    suspend fun run(previous: String?, retry: ScreenRetry? = null): JSONObject {
        history = previous.takeIf { retry == null }
        return try {
            fun activate(skill: AgentSkill) {
                receipts += context.getString(R.string.skill_used, skill.name)
            }
            skills.selected?.let(::activate)
            val report = if (retry != null) retryLookup(retry) else loop.run(goal, previous, { prompt ->
                val scope = when {
                    files != null -> "picked folder only"
                    currentStorage() == StorageRoute.PICK -> "offer Android all-files settings or a folder picker on first file call"
                    else -> "shared storage"
                }
                skills.plan(JSONObject(prompt).put("fileScope", scope), ::activate) { input, offer ->
                    work.progress((receipts + text(R.string.task_wait)).joinToString("\n"))
                    request("agent", input.toString(), offer)
                }
            }, ::execute)
            report.put("toolsUsed", JSONArray(receipts))
        } finally {
            temporaryPorter?.let { session ->
                withContext(NonCancellable) {
                    withTimeoutOrNull(5000) { runCatching { porter.releaseTemporary(session) } }
                }
            }
        }
    }

    // Re-resolve only the approved launcher locally. Never ask another model to reconstruct a goal.
    private suspend fun retryLookup(retry: ScreenRetry): JSONObject =
        withTimeoutOrNull(options.run.minutes * 60_000L) {
            if (options.run.steps < 2) stopped(R.string.run_limit)
            val gate = options.gate(DeviceTool.APP_SEARCH)
            if (gate == Gate.STOP) stopped(R.string.tool_not_granted)
            if (manual) review(retry.search, retry.search.arguments(), gate)
            val item = io { retry.find(directory) } ?: stopped(R.string.retry_app_goal)
            loop.trace += DeviceTool.APP_SEARCH
            receipts += text(DeviceTool.APP_SEARCH.title)
            val call = ToolCall(DeviceTool.APP_CONTROL, item = item)
            val result = execute(call, options.gate(call.tool))
            if (result.data.has("error")) stopped(R.string.retry_app_goal)
            // Preserve the exact lookup scope. Let Codex report the result, but
            // neither offer nor execute further tools for this shortcut.
            val prompt = JSONObject().put("goal", goal).put("finalAnswerOnly", true)
                .put("observations", JSONArray().put(JSONObject().put("tool", call.tool.key)
                    .put("item", item).put("result", result.data)))
            request("agent", prompt.toString()).also {
                if (it.getJSONObject("action").getString("kind") != "none") stopped(R.string.retry_app_goal)
                it.remove("action")
            }
        } ?: stopped(R.string.run_timeout)

    fun receipt() = receipts.joinToString("\n")

    private suspend fun request(mode: String, prompt: String, offer: Boolean = false): JSONObject {
        val task = account.bind(JSONObject().put("mode", mode).put("prompt", prompt))
        if (mode == "research") task.put("previous", history)
        return PlanResponses.request(context, task, skills.selected, offer,
            thread = work.thread.takeIf { mode == "agent" })
    }

    private suspend fun review(call: ToolCall, detail: String, gate: Gate, warning: Int? = null) {
        if (gate == Gate.STOP) stopped(R.string.tool_not_granted)
        if (gate == Gate.REVIEW) work.ask { confirm(call.tool.title,
            listOfNotNull(goal, detail, warning?.let(::text)).filter { it.isNotBlank() }.joinToString("\n\n")) }
        currentCoroutineContext().ensureActive()
    }

    private suspend fun execute(call: ToolCall, gate: Gate): ToolOutput {
        // AgentWork.start requires an unlocked phone. A running turn can use
        // granted APIs in the background. AgentInteraction gates prompts and launches.
        currentCoroutineContext().ensureActive()
        if (PlanAccounts(context).list().active?.session != account.session) throw PlanFailure("login")
        val title = text(call.tool.title)
        if (call.tool != DeviceTool.APP_CONTROL && call.tool.access != ToolAccess.READ &&
            !call.tool.access.sharesDetails) work.approvedLookup = null
        work.progress((receipts + context.getString(R.string.agent_running, title)).joinToString("\n"))
        val privateRead = call.tool.access.sharesDetails
        if (call.tool.access == ToolAccess.READ || (privateRead && manual)) review(call, call.arguments(), gate)
        val result = when (call.tool) {
            DeviceTool.DEVICE -> io { context.deviceInfo() }
            DeviceTool.MEDIA_COUNT, DeviceTool.MEDIA_ALBUMS, DeviceTool.MEDIA_LIST -> {
                val reader = MediaQuery(call)
                if (!reader.allowed(context)) {
                    if (Build.VERSION.SDK_INT >= 34 && reader.partialPossible)
                        requirePermissions(reader.permissionName, permission.READ_MEDIA_VISUAL_USER_SELECTED)
                    else requirePermissions(reader.permissionName)
                }
                io { reader.read(context) }
            }
            DeviceTool.FILE_SEARCH, DeviceTool.FILE_READ, DeviceTool.FILE_WRITE, DeviceTool.FOLDER_CREATE,
            DeviceTool.FILE_COPY, DeviceTool.FILE_MOVE, DeviceTool.FILE_RENAME, DeviceTool.FILE_DELETE,
            DeviceTool.FILE_ORGANIZE -> fileCall(call, gate)
            DeviceTool.CALENDARS, DeviceTool.EVENTS, DeviceTool.EVENT_ADD, DeviceTool.EVENT_UPDATE,
            DeviceTool.EVENT_DELETE -> calendarCall(call, gate)
            DeviceTool.NOTIFICATIONS, DeviceTool.NOTIFICATION_HISTORY -> notifications(call, gate)
            DeviceTool.SMS_SEARCH, DeviceTool.SMS_COUNT -> sms(call)
            DeviceTool.APP_SEARCH -> io { directory.lookup(call) }
            DeviceTool.APP_OPEN, DeviceTool.APP_CONTROL -> {
                if (loop.trace.any { it.access == ToolAccess.SMS } ||
                    (call.tool == DeviceTool.APP_OPEN && (skills.selected?.name == "read-messages" ||
                        loop.trace.any { it.access == ToolAccess.ALERTS }))) {
                    stopped(R.string.tool_not_granted)
                }
                val target = if (call.tool == DeviceTool.APP_CONTROL) {
                    apps().searchResult(call.item) ?: return ToolOutput(JSONObject().put("error", "app_search_required"))
                } else {
                    apps().resolve(call.item, gate, pick = ::pickApp)
                        ?: return ToolOutput(directory.unresolved(call.item, gate))
                }
                app(call, gate, target)
            }
            DeviceTool.PORTER_STATUS -> porterStatus()
            DeviceTool.PORTER_SHELL -> shell(call, gate)
            DeviceTool.PORTER_DIAGNOSTICS, DeviceTool.PORTER_RUNNING_APPS, DeviceTool.PORTER_GET_SETTING,
            DeviceTool.PORTER_SET_SETTING, DeviceTool.PORTER_FORCE_STOP -> porterAction(call, gate)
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
            val preview = if (call.tool.access == ToolAccess.SMS) context.smsReview(result) else result.toString(2)
            work.ask { confirm(call.tool.title, text(R.string.agent_share) + "\n\n" + preview, R.string.send_now) }
        }
        val count = result.optInt("count", -1)
        val note = if (call.tool == DeviceTool.MEDIA_COUNT && count >= 0) {
            val kind = when (call.item) {
                "video" -> R.string.agent_videos
                "audio" -> R.string.agent_audio
                else -> R.string.agent_images
            }
            val scope = if (result.optString("scope").startsWith("selected")) text(R.string.agent_partial) else ""
            context.getString(R.string.agent_count, text(kind), count) + " " + scope
        } else call.tool.receiptStorage(result)?.let { "$title · " + text(it.title) } ?: title
        receipts += note.trim()
        val terminal = call.tool in setOf(DeviceTool.WEB_SEARCH, DeviceTool.APP_OPEN)
        if (terminal) work.thread?.externalAnswer = true
        return ToolOutput(result, terminal)
    }

    private suspend fun <T> io(block: suspend () -> T) = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        block()
    }

    private suspend fun fileCall(call: ToolCall, gate: Gate): JSONObject {
        if (files == null && currentStorage() == StorageRoute.PICK) {
            // Do not silently reinterpret a shared-storage path under a new working directory.
            if (usedSharedStorage) stopped(R.string.storage_disconnected)
            val choice = work.ask { choose(R.string.storage_choose, listOf(text(R.string.storage_allow), text(R.string.choose_folder))) }
            if (choice == 0) {
                work.ask { open(context.storageSettings()) }
                if (currentStorage() == StorageRoute.PICK) stopped(R.string.tool_permission_denied)
            } else {
                if (options.run.mode != ApprovalMode.AUTO) {
                    work.ask { confirm(R.string.choose_folder, listOf(goal, text(R.string.agent_folder)).joinToString("\n\n"), R.string.choose_folder) }
                }
                files = AgentFiles(context, work.ask { chooseFolder() })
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
        requirePermissions(*required)
        if (!required.all(context::granted)) stopped(R.string.tool_permission_denied)
        if (call.tool == DeviceTool.CALENDARS) return io { calendar.list() }
        if (call.tool == DeviceTool.EVENTS) return io { calendar.search(call) }
        val book = if (call.tool == DeviceTool.EVENT_ADD) {
            val books = io { calendar.choices(call) }
            if (books.isEmpty()) stopped(R.string.tool_no_calendar)
            if (books.size == 1) books.first() else books[work.ask { choose(R.string.tool_calendars, books.map { it.name }) }]
        } else null
        val plan = io { calendar.plan(call, book) }
        review(call, plan.summary, gate, R.string.agent_sync)
        return io { plan.execute() }
    }

    private suspend fun sms(call: ToolCall): JSONObject {
        val query = SmsQuery.parse(call) ?: stopped(R.string.sms_invalid_filter)
        requirePermissions(permission.READ_SMS)
        return io { query.read(context) }
    }

    private suspend fun notifications(call: ToolCall, gate: Gate): JSONObject {
        val filter = apps().notifications(call, gate, ::pickApp)
            ?: return directory.unresolved(call.item.ifBlank { call.query }, gate)
        if (call.tool == DeviceTool.NOTIFICATION_HISTORY) return io {
            if (!context.hasAlertAccess()) JSONObject().put("error", "notification_access_unavailable")
            else NotificationHistory.get(context).search(filter, call)
        }
        if (AgentNotifications.current == null) {
            // Let the model report the limited scope without opening the app or prompting for more access.
            if (filter.packageName != null) return JSONObject().put("error", "notification_access_unavailable")
            work.ask { confirm(R.string.tool_alerts, text(R.string.agent_alert_access), R.string.inspect_enable) }
            val intent = context.alertAccessIntent()
            work.ask { open(intent) }
        }
        return io { AgentNotifications.current?.list(filter, call.limit) ?: stopped(R.string.tool_permission_denied) }
    }

    private suspend fun shell(call: ToolCall, gate: Gate): JSONObject {
        val start = SessionProvider.connectedSession() == null
        suspend fun checkOwner() {
            currentCoroutineContext().ensureActive()
            if (PlanAccounts(context).list().active?.session != account.session) throw PlanFailure("login")
        }
        return ShellCommand.perform(call, gate, approve = { command ->
            if (start && !porter.paired) stopped(R.string.agent_pair_first)
            work.ask { reviewShell(command, startPorter = start) }
            checkOwner()
            if (start) startPorter(temporary = true)
        }, execute = { command ->
            checkOwner()
            val server = SessionProvider.connectedSession() ?: stopped(R.string.agent_start_failed)
            io {
                val job = currentCoroutineContext()
                val check = server.taskCheck()
                try {
                    JSONObject(server.runReviewedShell(command, check))
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    job.ensureActive()
                    stopped(R.string.shell_failed)
                }
            }
        }, share = { output ->
            checkOwner()
            work.ask { reviewShell(call.query, output = output) }
            checkOwner()
        })
    }

    private suspend fun porterAction(call: ToolCall, gate: Gate): JSONObject {
        val action = PorterAction(call)
        val target = if (call.tool == DeviceTool.PORTER_FORCE_STOP) {
            apps().searchResult(call.item) ?: return JSONObject().put("error", "app_search_required")
        } else null
        if (SessionProvider.connectedSession() == null) {
            if (!porter.paired) stopped(R.string.agent_pair_first)
            work.ask { confirm(R.string.tool_start_server, listOf(goal, text(call.tool.title),
                text(R.string.porter_temporary)).joinToString("\n\n")) }
            currentCoroutineContext().ensureActive()
            startPorter(temporary = true)
        }
        val server = SessionProvider.connectedSession() ?: stopped(R.string.agent_start_failed)
        suspend fun approve(detail: String, warning: Int) {
            if (gate != Gate.REVIEW) stopped(R.string.tool_not_granted)
            review(call, detail, gate, warning)
            if (server !== SessionProvider.connectedSession()) stopped(R.string.porter_unverified)
            if (PlanAccounts(context).list().active?.session != account.session) throw PlanFailure("login")
        }
        return io {
            try {
                action.execute(server, target, { key, before, next ->
                    approve(text(key.title) + "\n" + key.format(context, before) + " → " + key.format(context, next),
                        R.string.porter_setting_warning)
                }, { app ->
                    approve(app.name + "\n" + app.packageName, R.string.porter_stop_warning)
                })
            } catch (error: CancellationException) {
                throw error
            } catch (error: ToolStopped) {
                throw error
            } catch (error: PlanFailure) {
                throw error
            } catch (_: Exception) {
                stopped(if (call.tool.access == ToolAccess.SERVER) R.string.porter_unverified else R.string.porter_query_failed)
            }
        }
    }

    private fun porterStatus(): JSONObject {
        val connected = SessionProvider.connectedSession() != null
        val phone = ScreenRoute(TargetScreen.PHONE, Build.VERSION.SDK_INT, connected)
        return JSONObject().put("paired", porter.paired)
            .put("fileAccess", currentStorage().name)
            .put("allFilesGranted", android.os.Environment.isExternalStorageManager())
            .put("running", connected)
            .put("phoneControls", SCREEN_AUTOMATION_ENABLED && (PreviewAccessibility.connected != null || phone.image))
            .put("privateDisplayHeld", DisplayKeeper.held != null)
    }

    private suspend fun startPorter(temporary: Boolean = false) {
        if (temporary && SessionProvider.connectedSession() != null) return
        if (!porter.paired) stopped(R.string.agent_pair_first)
        try {
            if (temporary) porter.start(null) { temporaryPorter = it } else porter.start(null)
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { stopped(R.string.agent_start_failed) }
    }

    private suspend fun pickApp(choices: List<Launchable>) =
        choices[work.ask { choose(R.string.run_pick, choices.map { it.name + "\n" + it.app.flattenToShortString() }) }]

    private suspend fun app(call: ToolCall, gate: Gate, target: Launchable): JSONObject {
        val label = target.name + " (" + target.app.packageName + ")"
        if (call.tool == DeviceTool.APP_OPEN) {
            review(call, label, gate)
            work.ask { launchApp(Intent.makeMainActivity(target.app).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            return answer(context.getString(R.string.agent_opened, target.name))
        }
        work.screenRequest = true
        if (gate != Gate.REVIEW) stopped(R.string.tool_not_granted)
        if (!account.managed) stopped(R.string.skydive_login)
        val objective = call.screenObjective(goal.takeIf { directory.named(target) })
            ?: return JSONObject().put("error", "app_objective_required")
        if (RunSession.active != null) stopped(R.string.run_busy)
        val connected = SessionProvider.connectedSession()
        val route = ScreenRoute(options.run.screen, Build.VERSION.SDK_INT, connected != null)
        val consent = when {
            route.virtual -> R.string.run_images_consent
            route.image -> R.string.run_phone_porter_consent
            else -> R.string.run_nodes_consent
        }
        val remaining = loop.remainingSteps
        val notice = listOfNotNull(label, context.getString(R.string.chat_app_objective, objective),
            account.label, text(options.run.screen.title), text(options.run.mode.title),
            context.getString(R.string.run_budget, options.run.minutes, remaining),
            if (route.needsPorterStart) text(R.string.agent_temporary_server) else null,
            if (options.run.allowWindowMove) context.getString(R.string.preview_move_warning, target.name) else null,
            text(consent), text(R.string.chat_app_result))
        review(call, notice.joinToString("\n\n"), gate)
        // Only a single, explicitly named, read-only request can be replayed.
        work.approvedLookup = if (directory.named(target) && DeviceTool.APP_CONTROL !in loop.trace &&
            ScreenRetry.approved(objective, target, account.session) != null)
            ScreenRetry.approved(goal, target, account.session) else null
        if (!route.virtual) {
            if (Build.VERSION.SDK_INT >= 33) requirePermissions(permission.POST_NOTIFICATIONS)
            if (!context.getSystemService(NotificationManager::class.java).areNotificationsEnabled()) stopped(R.string.run_alerts)
        }
        val image = route.approvedImages(connected === SessionProvider.connectedSession())
        if (route.virtual) {
            if (DisplayKeeper.held != null) stopped(R.string.run_held)
            // Only an explicitly approved virtual task can start a temporary screen server.
            if (route.needsPorterStart) startPorter(temporary = true)
            val server = SessionProvider.connectedSession() ?: stopped(R.string.preview_offline)
            if (connected != null && connected !== server) stopped(R.string.preview_offline)
        } else if (!image && PreviewAccessibility.connected == null) {
            work.ask {
                confirm(R.string.inspect_access, context.controlAccessExplanation(), R.string.inspect_enable)
                if (!context.openControlSettings { open(it) }) stopped(R.string.inspect_setup_help)
            }
            // Service binding can trail the settings activity's return.
            withTimeoutOrNull(2_000) { PreviewAccessibility.connection.first { it != null } }
                ?: stopped(R.string.inspect_setup_help)
        }
        currentCoroutineContext().ensureActive()
        if (!route.virtual && !context.unlocked()) stopped(R.string.tool_locked)
        val task = ScreenTask(target.app, target.name, objective, image, account, options.run.copy(steps = remaining),
            if (route.virtual) SessionProvider.connectedSession() else connected)
        val screen = work.runScreen(task)
        if (screen.result.reason == EndReason.CANCELLED) stopped(R.string.task_cancelled)
        work.screenProgress(text(R.string.task_wait))
        return screen.observation(target, objective)
    }
}
