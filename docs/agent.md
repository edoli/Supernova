# Supernova Agent

The launcher opens **Settings → Labs → Supernova Agent** after verifying the companion's signing certificate. Install both APKs from the same build type and signing key. The companion has no drawer icon. Its settings screen accepts no actions from intents. Android 11 or later and the primary Android user are required for the companion.

## Chat tools

The chat screen is the default entry point. Open the menu to browse conversations
or manage settings. Both launcher drafts and shared text start a fresh chat.
Previously saved tasks are imported as separate conversations, preserving work IDs.
The chat list is local and shared between accounts on the device. With managed
Codex sign-in, each interactive conversation has its own native thread.
The Agent starts a short-lived app-server process for each planning call,
restores just the matching thread and supplies fresh tool instructions.
Codex handles context compaction. A new chat starts an independent thread.
Requests have their own approval scope and tool state. Earlier tool results
provide context and never authorize a new operation.

The Agent stages Codex session files outside Android backup and publishes
the updated copy when the chat turn succeeds. Cancellation discards the
working copy. Deleting a chat or evicting it removes its thread. Signing
out clears native threads for that login. A new or missing thread can be
seeded from the chat transcript (up to 12 complete pairs and 9,000 characters).
Scheduled and standalone research calls keep their own text-only request
and do not run interactive tools. The next chat turn can reference their results.
The save icon below a reply opens the document export menu.

Start a draft with `/ai ` in launcher search. In Full autonomy, Send immediately
starts the request. Long-press Send to review, change options or schedule.
Other modes show a review first. Full autonomy allows reads, sharing their
results with OpenAI, web research and requested app launches without prompts.
Each file or calendar change and explicit Porter start or stop requires approval.
Ordinary chat can request device information,
media counts or metadata, shared files, calendar
events, current and saved notifications, launchable apps, Porter and
web research. Device data tools work without Porter. Only virtual displays
and Porter commands require wireless pairing. See the [user guide](../agent/README.md)
and [privacy details](../PRIVACY.md#optional-supernova-agent).

`AgentLoop` validates one structured call at a time and passes bounded results
to the next model turn. `ChatAgent` checks the session and routes calls to
Android APIs. It accepts a shell proposal only through `porter_shell`, which
always requires a foreground review. Intent and provider tools use typed
fields. Opening an app and web research finish the tool loop.
Reopening history and executing
a scheduled request do not replay actions.

`porter_shell` uses the existing paired, manager-only Porter session.
The model supplies Android shell text in `query`. The user approves the exact
text locally and reviews the result separately before returning it to the
planner. Approval covers the entire block, including pipelines and additional
lines. A fresh non-interactive shell starts in `/` with closed standard input.
Porter drains stdout and stderr independently, retaining up to 8 KiB of each
and clipping again to fit the observation budget. The result also reports
exit status, clipping and control character replacement. There is no separate
per-command timeout. Cancellation, session loss or the overall
task deadline triggers process group cleanup.
Changes and detached work may persist. The native model runtime's own shell
and unified execution features stay disabled.

App tools share the launcher's Korean and English names. `app_search` accepts
aliases and returns an `item` for each installed launcher entry. In Full
autonomy, the planner can use a uniquely named target or choose an entry
returned by a search in this request. A follow-up can refer to the previous
app without naming it again. Unresolved targets return `app_search_required`
or `app_not_found` to the planner. Only manual and selective modes show the
app picker for ambiguous names.

The `read-messages` skill uses `notifications` for active alerts and
`notification_history` for previous, removed or time-bounded alerts.
Use the app's resolved `item` to constrain the package, `query` for sender
or content and local `from` inclusive and `until` exclusive for message
or posting times. `destination=removed` restricts results to observed
removals, including app cancellations. Neither tool establishes read
status. Neither opens the app.

The opt-in listener queues new posts and removals locally. It skips the
Agent's own alerts, secret notifications and group summaries and handles
MessagingStyle updates per message. It does not import system history.
The app-private SQLite database relies on Android storage protection.
It stores source package names, senders, titles and text in separate columns.

Date, app and removal filters use indexed columns. The first page reads
at most one extra matching row to detect more results. SQLite checks
literal substrings in case-folded text, including short Korean queries.
This avoids loading every candidate into Kotlin. A broad text-only query
can still scan all retained entries. Searches enforce the retention
boundary independently of daily WorkManager cleanup.
The `notification-history` debug probe runs on synthetic notifications
with notification access disabled and does not require Porter.

The drawer opens `NotificationTimelineActivity` for local, paginated browsing.
The timeline shares the history query and privacy filters with the Agent tool.
Pages use timestamp and row ID as the cursor. A user-selected set goes through
an explicit review, then a single text-only chat request. The raw array stays
out of the saved question. The `timeline` instrumentation probe needs an
isolated debug emulator with listener access enabled and recording off. It
uses synthetic notifications and stops before sending anything.

### Skydive screen automation

Use **Tools → Skydive app control** to pick one app, or explicitly request
in-app work in immediate chat. Chat resolves the exact `app_search` item
before `app_control`. Its `query` is a standalone objective for the selected
app, including the meaning of an unambiguous follow-up. The review shows the
actual objective. Skydive returns a result to Codex with the app, goal,
status, action count and answer. Codex can then use other requested tools.
No screen image or accessibility tree passes back to Codex. Partial or
blocked results allow a final explanation only. The standalone tool still
returns the result directly. Each task requires a
managed Codex account and explicit sharing approval. The only screen planner is
Skydive. WebRTC sessions are scoped to one approved task. Normal chat,
research and data tools retain their usual routes.
See [implementation and device tests](agent-screen-automation.ko.md).

Choose a virtual display or the phone screen. The Agent automatically selects
how to read the app and shows what it may share before you approve the task.

- A virtual display requires Porter. Start it before using the tool menu.
  In chat you can approve a temporary start of a paired server. A failed
  virtual task never switches to the phone screen.
- The phone screen uses Porter only if already connected on a supported
  Android 14+ device. Otherwise the Agent requires the **Supernova app
  controls** accessibility service and sends no screenshots. Connecting
  Porter later cannot expand that approval. Allow notifications for review
  and cancellation, and keep the app full screen.

A turn must start unlocked. Granted background tools and an approved private
display can continue after lock while the original Porter connection and
visible target are available. Phone screen access expires on screen off.
An answer already in flight can finish without more phone observations or
input. New prompts still require a foreground, unlocked UI. The foreground
service uses a time-limited partial wake lock and releases it during review.

On either display, the Agent first tries the connected accessibility service.
When that service is off on Android 14+ and Porter is available for this task,
Porter tries a read-only `UiAutomation` connection. It checks the target app and
display, leaves other accessibility services running and changes no settings.
The Agent sends visible labels and a numbered layout when those suffice.
It may send approved screenshots if the layout is unavailable, incomplete or
cannot answer a visual question.

On the phone, the Agent prefers accessibility actions and can continue using
them if Porter is unavailable and the target app can still be verified.
Each Porter gesture by coordinates requires review. Phone text entry requires
the Agent accessibility service.

Large observations may include only selected rows of screen text. While
Skydive is deciding, the Agent updates the same connection with the latest
changed text or approved image, skipping intermediate states. A delayed
response can trigger a frame refresh. The Agent checks the current target
and permissions before acting. A replaced target can trigger a new decision
on that connection. Screen changes have no retry count limit. The task's
time and input budgets still apply. One separate recovery attempt is
available for a connection, timeout, stale command or request size error
during planning. Result verification cannot issue further input.

In chat, **try again** immediately after an approved app lookup restores
the goal only for the same chat and sign-in session. The Agent checks the
installed launcher entry and asks you to approve sharing again. It does not
replay earlier actions. For unclear requests or changes such as sending or
deleting a message, specify the app and task again.

### Skills in immediate chat

In **Manage skills** you can edit, enable, reset, import and export text-only
`SKILL.md` workflows. Built-ins live in `agent/src/main/assets/skills`.
User overrides and enablement are local to the companion. The request
review offers Automatic, No skill and explicit selection. A leading
`$skill-name` preselects the matching enabled entry.

Automatic selection exposes only names and descriptions during the first
planning turn. The optional `use_skill` result resolves one enabled name
against the reviewed snapshot before a phone action can occur. Results
from tools cannot load or change skills. Each subsequent model turn,
including a delegated web search, uses the same selection.
The existing Android approval gates still govern all device operations.

For native Codex accounts, the engine follows the [Codex App Server skill
protocol](https://learn.chatgpt.com/docs/app-server#skills). It stages only the chosen Markdown in
an ephemeral Codex home. It verifies the name, enabled state, path and
contents using `skills/list`, then sends a typed `skill` item with the
text marker on `turn/start`. The legacy Responses route supplies the chosen
workflow as input text. Explicit `/web` and scheduled tasks do not apply
chat skills. The ARM64 offline Codex test checks
discovery and cleanup without sending a user request.

### Storage

Chat file tools prefer a live Porter session. Otherwise they use Android
all-files access (`MANAGE_EXTERNAL_STORAGE`) or offer the folder picker.
The Agent settings screen displays which path is active and links to
Android special access settings. A file request alone never starts Porter.
Both broad paths run the same `SharedDisk` implementation. The server
checks the manager UID and validates relative paths on its side of Binder.
It accepts bounded searches, text reads and previewed file operations.
Before applying an edit, the selected backend rebuilds the plan and
checks its fingerprint. A disconnected write is never replayed on another
backend. A chosen document tree remains scoped to that tree for the request.

Use `-e tools all-files` on an isolated emulator with all-files access
enabled for the debug Agent. Run `-e tools porter-files` with that access
both enabled and disabled to check routing. These tests use random temporary
subdirectories in Documents and stop the test server on completion.

For integration tests use a disposable emulator with the debug APK and
androidTest APK installed. Run `adb shell am instrument -w -e tools media com.supernova.agent.debug.test/com.supernova.agent.PorterSessionTest`.
Other probe values are `calendar`, `notifications` and `folder-SupernovaTest123`.
Use test permissions, an isolated test folder of that name in Documents
and test notifications only. The probes create and remove test data.

## First connection for virtual displays

1. On a trusted Wi-Fi network, enable Wireless debugging in Developer options.
2. Open the conversation menu and choose **Settings → Pairing and diagnostics → Pair via notification**. Allow the notification and choose **Pair device with pairing code** in Android settings.
3. Keep that dialog open. Reply to the Agent notification with the six digits on the phone. The code is never saved by Agent. Alternatively use split screen and enter the code directly.
4. Return to Agent and choose **Start server**. The server is ready after the Agent receives and verifies a live Binder from UID 2000. If service discovery fails, enter the local port manually. The temporary pairing port differs from the connection port.
5. **Open an app on a virtual display** opens a searchable list of launcher entries. Select an app to preview it. **Test virtual display** still runs the quick blank-display check.
6. **Capture frame** freezes the current image in memory. **Back to live** drops it and returns to the live feed. The app keeps running during the freeze.
7. **End preview** or leave the preview screen to release the display. **Stop server** ends the session and pauses automatic recovery until the next successful start. To revoke the pairing, forget Supernova Agent in Wireless debugging. Stop the server first.

## Preview behavior

The Agent supplies a Surface to Porter. The server verifies a launchable, exported component for the primary user and opens it on one private 720 × 1280 display at 320 dpi. The preview accepts manual input. Porter restricts preview input to that private display. The optional accessibility service supports inspecting elements and replacing text on request. See [privacy details](../PRIVACY.md#optional-supernova-agent).

On supported phones, Porter creates a private trusted display with independent focus so the phone keeps keyboard focus during preview input. It uses the original private display settings if the shell lacks permission or the combined focus flags are unavailable. See the [S23 Ultra routing experiment](agent-display-experiment.ko.md) for the device-specific results.

Porter checks for existing tasks across displays before launch. If there is a conflict or the check is inconclusive, the preview asks before continuing. Android may move the original window and close it when the display ends. Save important work first. Porter checks the target before new gestures, keys and text. It never redirects preview input to the phone.

Apps that require a particular display or block capture may show a blank or incomplete preview. Unless explicitly kept, the display closes when the preview activity stops, including on rotation or switching apps.

Automatic recovery is off by default. When enabled, WorkManager schedules best-effort checks at intervals of at least 15 minutes. Battery restrictions, reboot and Wi-Fi availability can delay recovery. Agent does not enable debugging, open an ADB TCP port, or change system settings. The session ends when the Agent process dies. Pairing does not give the launcher network access.

## Build and test

Install Android SDK 37, NDK 27.0.12077973 and CMake 3.22.1. The project uses JDK 17.

```powershell
.\gradlew.bat :app:assembleRelease :agent:assembleRelease :agent:test :agent:lintRelease
.\gradlew.bat :agent:assembleRelease :agent:assembleReleaseAndroidTest -PagentTestRelease
```

For a release device test, sign the matching Agent and test APKs with the same key. Install the test APK with `adb install -r -t`. Run the instrumented test only when the server is stopped. Android instrumentation restarts the Agent process.

```powershell
adb shell am instrument -w com.supernova.agent.test/com.supernova.agent.PorterSessionTest
```

The test checks the first native pairing message using a temporary loopback peer. It starts the packaged starter through the already authorized test shell, checks the server identity and verifies three display create/release cycles. It checks rejection of a non-launcher component, starts a separate test APK activity and checks the foreground package. A scripted two-step task requires one simulated review and verifies the pixels after each input. The test releases the preview and waits for Binder death after stopping the server. This does not authorize a new wireless debugging key. Check real pairing, wireless startup, loss of connectivity and post-reboot recovery separately.

On a phone with independent display focus, an additional routing test uses the debug APK and its matching test APK. It checks rejection of an existing task, an explicit retry and a splash screen that opens a `singleTask` activity. The pixel and input checks run on that second activity.

```powershell
adb shell am start -W --display 0 -n com.supernova.agent.debug.test/com.supernova.agent.fixture.PhoneProbe
adb shell input keyevent KEYCODE_HOME
adb shell am instrument -w -e routing true com.supernova.agent.debug.test/com.supernova.agent.PorterSessionTest
adb shell am force-stop com.supernova.agent.debug.test
```

For an existing destination window, run the following checks on an unlocked
test phone with the debug Agent accessibility service off. The first check
exercises the Porter input loop. The second directly tests the retained display
and viewer components with scripted input and no AI. Both expect a white upper panel
from the original activity. A new instance would have a red upper panel.

```powershell
foreach ($probe in @("routing", "tools")) {
    $value = if ($probe -eq "routing") { "reuse" } else { "auto-preview" }
    adb shell am start -W --display 0 -n com.supernova.agent.debug.test/com.supernova.agent.fixture.ColorActivity --ez phoneStart true
    adb shell input keyevent KEYCODE_HOME
    adb shell am instrument -w -e $probe $value com.supernova.agent.debug.test/com.supernova.agent.PorterSessionTest
    adb shell am force-stop com.supernova.agent.debug.test
}
```

See the [Porter import notes](../third-party/porter/README.md) for provenance and the scope of the fork.
