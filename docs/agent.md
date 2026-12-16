# Supernova Agent

The launcher opens **Settings → Labs → Supernova Agent** after verifying the companion's signing certificate. Install both APKs from the same build type and signing key. The companion has no drawer icon. Its settings screen accepts no actions from intents. Android 11 or later and the primary Android user are required for the companion.

## Chat tools

Start a draft with `/ai ` in launcher search. Review the goal and choose the
approval mode before sending. Ordinary chat can request device information,
media counts or metadata, shared files, calendar
events, current notifications, launchable apps, screen control, Porter and
web research. Device data tools work without Porter. Only virtual displays
and Porter commands require wireless pairing. See the [user guide](../agent/README.md)
and [privacy details](../PRIVACY.md#optional-supernova-agent).

`AgentLoop` validates one structured call at a time and passes bounded results
to the next model turn. `ChatAgent` checks the session and routes calls to
Android APIs. The model cannot supply shell commands, raw intents or provider
URIs. Opening an app, screen control and web research finish the tool loop.
The foreground task owns the screen session. Reopening history and executing
a scheduled request do not replay actions.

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
including a delegated web search or screen task, uses the same selection.
The existing Android approval gates still govern all device operations.

For native Codex accounts, the engine follows the [Codex App Server skill
protocol](https://learn.chatgpt.com/docs/app-server#skills). It stages only the chosen Markdown in
an ephemeral Codex home. It verifies the name, enabled state, path and
contents using `skills/list`, then sends a typed `skill` item with the
text marker on `turn/start`. The legacy Responses route supplies the chosen
workflow as input text. Explicit `/web`, scheduled tasks, and standalone
screen tasks do not apply chat skills. The ARM64 offline Codex test checks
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
2. Choose **Pair via notification** in Agent. Allow the notification and choose **Pair device with pairing code** in Android settings.
3. Keep that dialog open. Reply to the Agent notification with the six digits on the phone. The code is never saved by Agent. Alternatively use split screen and enter the code directly.
4. Return to Agent and choose **Start server**. The server is ready after the Agent receives and verifies a live Binder from UID 2000. If service discovery fails, enter the local port manually. The temporary pairing port differs from the connection port.
5. **Open an app on a virtual display** opens a searchable list of launcher entries. Select an app to preview it. **Test virtual display** still runs the quick blank-display check.
6. **Capture frame** freezes the current image in memory. **Back to live** drops it and returns to the live feed. The app keeps running during the freeze.
7. **End preview** or leave the preview screen to release the display. **Stop server** ends the session and pauses automatic recovery until the next successful start. To revoke the pairing, forget Supernova Agent in Wireless debugging. Stop the server first.

## Preview behavior

The Agent supplies a Surface to Porter. The server verifies a launchable, exported component for the primary user and opens it on one private 720 × 1280 display at 320 dpi. The preview accepts manual input and can run a user-approved task. Porter restricts input to its private display. Phone tasks use the optional Agent accessibility service and require a stop notification.

**App control** opens a task for one selected app. **Run settings** sets defaults for new tasks. Manual mode asks before every action. Selective mode runs routine navigation and requests approval for sensitive or unclear actions. Full autonomy uses task-specific grants and stops on recognized sensitive actions outside those grants. Classification can make mistakes. Each step sends a fresh observation to OpenAI. See [privacy details](../PRIVACY.md#optional-supernova-agent).

Android may reuse an existing app task. Close important work before previewing an app. Apps that require a particular display or block capture may show a blank or incomplete preview. The display belongs to the visible preview session and closes when the activity stops, including on rotation or switching apps.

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

See the [Porter import notes](../third-party/porter/README.md) for provenance and the scope of the fork.
