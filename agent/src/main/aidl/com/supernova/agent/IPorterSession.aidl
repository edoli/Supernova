package com.supernova.agent;

import android.content.ComponentName;
import android.view.Surface;

// Deliberately narrow. The caller cannot forward Binder transactions or submit commands.
interface IPorterSession {
    int getServerUid();
    int testDisplay();
    oneway void stop();
    const int PREVIEW_WIDTH = 720;
    const int PREVIEW_HEIGHT = 1280;
    const int PREVIEW_DPI = 320;
    int openPreview(in ComponentName activity, in Surface output);
    void closePreview(int displayId);
}
