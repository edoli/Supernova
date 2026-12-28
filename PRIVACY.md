# Privacy policy

Effective 16 December 2026. Applies to the Supernova launcher app
(`com.supernova.launcher`) wherever it is installed from: Google Play,
F-Droid or GitHub.

## In short

Supernova collects no data. It has no internet permission, no analytics, no
ads, no accounts and no tracking. Everything it reads stays on your phone,
and nothing is sent to the developer.

## Optional Supernova Agent

The [companion app](agent/README.md) has a separate package and permissions.
Opening it from the launcher can pass a draft containing your query or the
selected personal app's name and package. In Full autonomy, tapping Send
immediately starts the request. Long-press Send to review or schedule it.
Other modes show a review first. Text and tool results go directly
from the phone to OpenAI using the selected ChatGPT plan. Research requests
use web search. A scheduled request runs later using the approved text and
session. The Agent asks for non-stored Responses and keeps up to 20 conversations
on this phone. When space is needed, it removes the oldest conversation without
pending work. Long-press a conversation to delete it or use the bin in the
conversation list to remove all of them. This also cancels their scheduled
requests. The standalone folder organizer works offline.

An immediate chat can make several requests to OpenAI using the goal, local
time, conversation context and tool results. With managed Codex sign-in,
each chat automatically continues its own thread. Earlier requests, model
responses and tool results can be included again. The Agent keeps the native
thread in private app storage excluded from Android backup. Deleting a chat
removes its thread. Signing out removes the threads for that login. Start a
new chat for a separate context. When starting from an existing transcript
or making a one-off request, the Agent can include up to 12 recent question
and answer pairs from that chat, limited to 9,000 characters.
Device history stays on this phone when you switch accounts. Check the selected
account before continuing a conversation. Manual mode requests
approval for each tool. In selective mode the Agent can send device status,
Porter status and media counts with their filters and scope after the initial
confirmation. Counting images does not upload images or their filenames.
In manual and selective modes you can review private results before sending
them. Full autonomy sends results to OpenAI without further prompts, including
media metadata, file paths, text excerpts, app names, calendar entries and
current or saved notification text. It can search the web, look up installed apps
and launch an app you request.

For a screen task the Agent asks for separate sharing approval, including in
Full autonomy. It uses the selected Codex sign-in to connect directly to
OpenAI Skydive over an unofficial WebRTC connection. This can consume plan
usage and may pose an account restriction risk. The task goal, app identity,
recent steps, visible text and positions can include private messages and
other personal information. In chat, Codex prepares a task instruction for
your review. It receives the app identity, instruction, status, action count
and Skydive answer to continue your request. That answer can contain private
information. Screen images and the full control list stay out of this handoff.

The Agent automatically selects how to read the chosen app. On either
display it first uses the Agent accessibility service when connected.
On Android 14+, if the service is off and Porter is available for the approved
task, Porter can read visible controls and text through Android `UiAutomation`.
This read-only connection is limited to the approved task and uses the
same checks on the app and display. It leaves other accessibility services
running and does not change accessibility settings.

When those details suffice, the Agent sends text and a rendered map of
controls to Skydive. For large layouts it may send only some rows of text.
If the controls are unavailable or incomplete, or the task needs visual
information, it can send screenshots of the selected app only when the task
approval covers them. A virtual display requires Porter. In chat you can
approve starting a paired server for that virtual task.

On the phone screen, the Agent only uses Porter if it is already connected
on a supported Android 14+ device. Otherwise the task uses accessibility
alone and shares no screenshots, even if Porter connects later. If Porter
becomes unavailable, the Agent can continue through accessibility only
when it can verify the selected app. Each Porter touch gesture on the
phone screen requires a separate review. Phone text entry requires the
Agent accessibility service.

Locking your phone does not cancel an active Agent task. Previously
granted tools may continue working and sharing results. An approved
virtual display may keep sharing screen content and controlling the
selected app while locked. On supported devices Porter uses its existing
permissions to create a private display with its own lock state for the
duration of that approved task. It can request power for that private
display alone. This leaves your phone locked. The Agent stops reading and
controlling the physical screen when it turns off. New approvals require
an unlocked interface.
The foreground service can keep the CPU awake within the task time limit
without turning on the screen. It releases this wake lock during review.

The connection does not capture microphone audio. During an approved task,
the Agent samples the selected app while waiting for a decision. Changed
text or approved images may be sent over the same Skydive connection,
including content that appeared after the previous input. A delayed response
can cause the latest frame to be sent again. Sampling pauses during input
approval. A planning or connection error may require a new session with
the same model.
Skydive has a separate service connection, so the Responses storage setting
does not establish its retention policy.

The Agent marks app control requests in local chat records. For eligible
approved lookups, it also stores the goal, app package, launcher activity
and local sign-in session identifier with the request. A failed turn can
retain these details temporarily in memory. An explicit retry uses only
the preceding lookup in the same chat and sign-in session. It requires new
sharing approval and does not send the previous answer or replay past input.

File and calendar changes require approval for each operation. The results
can be sent back to OpenAI and changes in synced accounts may propagate to
other devices.
The final answer can contain private information and is saved with the task.

Skills are optional text instructions saved on the phone. In automatic
mode the first planning request sends the names and descriptions of
enabled skills to OpenAI. A selected skill's text is shared with OpenAI
for that task, including any web research. Choose No skill during
review to omit this information. The selected name can appear in task
history. Imported skills are active after you save them. Review their text
first and leave out private information. Exported copies remain where
you saved them after you remove the local skill.

Android permissions are requested as needed. A running Porter server gives
chat file tools read and write access to shared storage even when Android
all-files access is off. Otherwise the Agent can use all-files access if
you enable it in Android settings, or work inside a folder you choose.
All-files access also allows media queries across shared storage. To limit
chat to a selected folder, stop Porter and turn off all-files access.

After wireless debugging pairing, the Agent can ask to start Porter for a
request. The server runs with Android shell privileges. Diagnostics return
selected battery measurements, memory statistics and display settings.
The running app list can include package names, process importance and
cached status. In selective mode you review this list before sharing it
with OpenAI. In Full autonomy the list is sent without another prompt.
Display changes and force-stopping a user-installed app always require
individual confirmation. Their results can include previous and new values
or the app package and stop status. Force-stopping can interrupt notifications
and discard unsaved work.

The model can also propose arbitrary Android shell commands. You review the
exact command on the phone before execution in every approval mode. A single
approval covers every operation in the displayed script. Shell commands can
read data, change settings, delete files or transfer data over the network.
The limits on individual file and settings tools do not restrict shell code.
The Agent asks separately before sending the command and captured output
to OpenAI, including errors and exit status. Declining that step stops the
conversation turn. It cannot undo changes or transfers made by the command.
Approved results may appear in answers and recent conversation history.

The folder picker can retain access for undo after batch organization.
If enabled, notification access lets Android deliver notifications to the
Agent service. By default it reads current alerts on request and filters
likely sensitive content. Notification history is a separate opt-in.
When enabled, it saves new previews locally even when the screen is off.
The app-private SQLite database uses Android storage protection. It
stores titles, senders, text, source packages, notification identifiers,
timestamps and searchable text without additional app-level encryption.
Anyone who obtains a readable copy of the database can read those fields.
History is excluded from backup. Choose apps and a retention period
of 1, 7, 30 or 90 days.
Expired records are excluded from results immediately and removed by
periodic cleanup. Turning history off deletes the saved entries.

The optional history filter can miss sensitive text. If disabled, even
verification codes exposed by apps may be stored and shared in search
results. Collection and browsing the timeline, including local search, send
nothing to OpenAI. If you ask about a selection, you review and explicitly
send your question and the selected previews, including source and times.
The question and answer are saved in a new conversation. The answer may
quote the previews. Searches requested from chat use the same approval
mode as other private reads. Clearing notification history
does not erase Agent conversations. Notification tools never open a chat.
A separately approved screen task can open a conversation and mark it read.
Revoke notification access in Android Settings to stop delivery and
block Agent searches of existing history.

The Agent requests Android SMS read permission on demand. It can search
existing inbox and sent SMS on the device, including messages received
before installation. It does not archive the inbox, mark messages as read,
send SMS or delete them. Revoke SMS permission in Android Settings to stop
these searches. The launcher does not request this permission.

Your question goes to OpenAI for planning, including any numbers or text
you enter. The Agent filters SMS locally and asks you to review the results
before sharing them with OpenAI in every mode, including Full autonomy.
Search results can include excerpts, timestamps, direction, read status
and the last four digits of a number. Count results omit addresses and text.
The sensitive content filter can miss codes or personal information and
can exclude ordinary messages. Approved excerpts may appear in saved
answers and recent conversation context.

Scheduled requests do not run these phone tools.

A turn you start in chat can continue when you switch apps or close the
conversation. A foreground service runs until completion, cancellation or
the task time limit. Use the notification or return to the Agent to stop it.

You can manually open and operate an app on a private virtual display using
Porter. Android may move an existing window and close it when the display ends.
The optional Agent accessibility service can inspect that app's visible
elements and replace text in a focused field on your request. These manual
controls work locally. Run settings allow you to disable, view or clear
local screen action history. When enabled it retains up to 20 records of time,
package, mode, step types and outcome. Task answers in chat are stored separately.

New accounts on ARM64 use the bundled Codex App Server for sign-in, token
renewal, model selection and inference. Codex opens a browser sign-in flow
with a local callback or requests a device code. An authenticated loopback
tunnel supplies Android DNS and connectivity to OpenAI HTTPS hosts. Codex
handles TLS. Existing direct ChatGPT sessions retain the previous connection
method. On other architectures the Agent calls OpenAI directly.

The Agent encrypts stored credentials with Android Keystore and excludes them
from backup. It restores the selected Codex credential file to a private
temporary workspace while the engine runs. It removes that workspace on
exit or before the next run after an unexpected exit. The offline engine
check uses no saved session. Signing out requests sign-out from the provider
and clears local credentials. Account identifiers and task history remain.

## What Supernova reads locally

Each of these is used only on the device, only for the feature named, and
most are off until you turn the feature on.

| Access | Used for | When it is asked for |
| --- | --- | --- |
| Installed apps (`QUERY_ALL_PACKAGES`) | Showing your apps in the drawer, on the home screen and in search, and the Activities picker | Granted at install; a launcher needs it to work |
| Contacts (`READ_CONTACTS`) | Contacts in search results and the feed's contacts card | Only when you turn on contact search or that card |
| Calendar (`READ_CALENDAR`) | The feed's upcoming events card | Only when you add that card |
| Alarms (`SET_ALARM`) | Opening the alarm list when you tap a clock widget. Supernova does not create or change alarms. | Granted at install |
| Notification access | Notification badges, notifications in an app's long-press menu, and the feed's media card | Only when you turn on one of these |
| Accessibility service | Locking the screen, opening Recent apps and opening Quick settings from a gesture. It reads no screen content and nothing you type | Only after you agree in Supernova's dialog and switch it on in Android's settings |
| Device admin (force lock only) | Locking the screen from a gesture, as an alternative to the accessibility service. It can't wipe data or change passwords | Only if you choose this lock method |
| Phone (`CALL_PHONE`) | Direct dial shortcuts placed on the home screen | The first time you tap one |
| Post notifications | The "Test notification badge" row in Settings | Only when you tap that row |
| Private space apps (`ACCESS_HIDDEN_PROFILES`) | Showing Android 15+ private space apps while Supernova is your home app | Granted at install |
| Set wallpaper, close apps, request uninstall | Setting a wallpaper you picked, the optional Close app row, and uninstalling an app you chose | Granted at install; used only when you take that action |

## What Supernova stores locally

Your layout, settings, icons, folders, drawer groups, automatic backups and
a crash log are kept in Supernova's private app storage on your phone.
Fonts you import for clocks are copied to private storage on this device.
Layout backups include the font reference, but not the font file.
Uninstalling Supernova, or clearing its storage, deletes them.

## When something leaves your phone

Only when you do it yourself:

- **Web search.** Tapping a web search result opens your browser with your
  query on the search engine you picked. From then on that search engine's
  and that browser's privacy policies apply.
- **Sharing.** Export backup and Share crash log hand a file to the app you
  choose. The crash log holds the error, the app version and the device
  model, and is sent only if you share it.
- **Report an issue** opens a new GitHub issue in your browser with the app
  version, Android version and device model filled in. You can edit or
  remove these before posting.
- **Android backup.** If Android's own backup is on, it may back up your
  Supernova layout and settings or copy them to a new phone. Search history,
  app usage, automatic snapshots and crash logs stay in local app storage.

## Children

Supernova is not aimed at children and collects no data from anyone.

## Changes

Changes to this policy are published in this file in the source repository,
with a new effective date. Its history is public.

## Contact

Questions: open an issue at https://github.com/tanujnotes/Supernova/issues.
