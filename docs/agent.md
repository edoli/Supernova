# Supernova Agent

The launcher opens **Settings → Labs → Supernova Agent** after verifying the companion's signing certificate. Install both APKs from the same build type and signing key. The companion has no drawer icon. Its settings screen accepts no actions from intents. Android 11 or later and the primary Android user are required for the companion.

## First connection

1. On a trusted Wi-Fi network, enable Wireless debugging in Developer options.
2. Choose **Pair via notification** in Agent. Allow the notification and choose **Pair device with pairing code** in Android settings.
3. Keep that dialog open. Reply to the Agent notification with the six digits on the phone. The code is never saved by Agent. Alternatively use split screen and enter the code directly.
4. Return to Agent and choose **Start server**. The server is ready after the Agent receives and verifies a live Binder from UID 2000. If service discovery fails, enter the local port manually. The temporary pairing port differs from the connection port.
5. **Open an app on a virtual display** opens a searchable list of launcher entries. Select an app to preview it. **Test virtual display** still runs the quick blank-display check.
6. **Capture frame** freezes the current image in memory. **Back to live** drops it and returns to the live feed. The app keeps running during the freeze.
7. **End preview** or leave the preview screen to release the display. **Stop server** ends the session and pauses automatic recovery until the next successful start. To revoke the pairing, forget Supernova Agent in Wireless debugging. Stop the server first.

## Preview behavior

The Agent supplies a Surface to Porter. The server verifies a launchable, exported component for the primary user and opens it on one private 720 × 1280 display at 320 dpi. Only the display's own content is rendered. No phone screen mirroring, input forwarding, file export or model upload is involved. The preview is read-only. A frame is copied from the TextureView only on request.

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

The test checks the first native pairing message using a temporary loopback peer. It starts the packaged starter through the already authorized test shell, checks the server identity and verifies three display create/release cycles. It checks rejection of a non-launcher component, starts a separate test APK activity, verifies the red and blue regions in its rendered frame, releases the preview and waits for Binder death after stopping the server. This does not authorize a new wireless debugging key. Check real pairing, wireless startup, loss of connectivity and post-reboot recovery separately.

See the [Porter import notes](../third-party/porter/README.md) for provenance and the scope of the fork.
