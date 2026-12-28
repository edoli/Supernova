package com.supernova.agent;

import android.content.ComponentName;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.os.Bundle;
import android.view.Surface;
import com.supernova.agent.IFileCheck;

// Private, manager-UID-only interface. Commands require a separate on-device review.
interface IPorterSession {
    int getServerUid();
    int testDisplay();
    oneway void stop();
    const int PREVIEW_WIDTH = 720;
    const int PREVIEW_HEIGHT = 1280;
    const int PREVIEW_DPI = 320;
    // Positive display ID on success. A negative result has not started the app.
    const int PREVIEW_IN_USE = -1;
    const int PREVIEW_UNVERIFIED = -2;
    int openPreview(in ComponentName activity, in Surface output, boolean allowExistingTask);
    void closePreview(int displayId);
    boolean previewTouch(int displayId, int action, float x, float y);
    boolean previewKey(int displayId, int keyCode);
    boolean previewText(int displayId, String text);
    boolean replaceSurface(int displayId, in Surface output);
    boolean isPreviewTarget(int displayId);
    String findSharedFiles(String directory, String query, String order, int limit, IFileCheck check);
    String readSharedText(String path);
    String previewSharedEdit(String kind, String item, String destination, String text, IFileCheck check);
    String applySharedEdit(String kind, String item, String destination, String text, String fingerprint, IFileCheck check);
    // Primary-user diagnostics and individually reviewed changes.
    String readDiagnostics(String topic);
    String listRunningApps(int limit);
    int readDisplaySetting(String key);
    int updateDisplaySetting(String key, int expected, int value);
    int stoppableAppUid(String packageName);
    boolean stopUserApp(String packageName, int expectedUid);
    String runReviewedShell(String command, IFileCheck check);
    // Physical-display operations are scoped to a validated foreground app and its safe bounds.
    @nullable Rect phoneArea(String pkg);
    @nullable Bitmap capturePhone(String pkg, in Rect area);
    boolean phoneGesture(String pkg, in Rect area, String kind, int x, int y, int endX, int endY, IFileCheck check);
    // Read-only labels and bounds for a single approved run. No node handles cross IPC.
    @nullable Bundle screenTree(int displayId, String pkg, in @nullable Rect area, IFileCheck owner);
    void releaseScreenTree(IFileCheck owner);
    // Return the safe crop and the app window it belongs to from one WMS observation.
    @nullable Rect phoneRegion(String pkg, out Rect window);
    // A private output for an approved Agent task only. Never used by the manual viewer.
    int openTaskDisplay(in ComponentName activity, in Surface output, boolean allowExistingTask);
    // A transient power transition on this session's independent display only.
    boolean awaitTaskPower(int displayId, boolean restore);
}
