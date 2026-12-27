import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.ActivityManager;
import android.app.UiAutomation;
import android.content.ComponentName;
import android.content.Context;
import android.graphics.Rect;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Locale;

/** Disposable app_process probe. No command accepts a package, selector or input. */
@SuppressWarnings("deprecation")
public final class PorterUiLab {
    static final String PKG = "com.supernova.controlsfixture";
    static final ComponentName BOARD = new ComponentName(PKG, PKG + ".Board");
    static final Rect center = new Rect();
    static String stage = "boot";

    static void require(boolean condition) {
        if (!condition) throw new IllegalStateException();
    }

    static Object service(String api, String name) throws Exception {
        Object binder = Class.forName("android.os.ServiceManager")
                .getMethod("getService", String.class).invoke(null, name);
        return Class.forName(api + "$Stub").getMethod("asInterface", IBinder.class)
                .invoke(null, binder);
    }

    static void preflight(Context shell) throws Exception {
        stage = "unlocked";
        require(shell.getSystemService(PowerManager.class).isInteractive());
        String wm = "android.view.IWindowManager";
        require(Boolean.FALSE.equals(Class.forName(wm).getMethod("isKeyguardLocked")
                .invoke(service(wm, "window"))));
        String trust = "android.app.trust.ITrustManager";
        Object manager = service(trust, "trust");
        try {
            require(Boolean.FALSE.equals(Class.forName(trust).getMethod("isDeviceLocked",
                    int.class, int.class).invoke(manager, 0, 0)));
        } catch (NoSuchMethodException older) {
            require(Boolean.FALSE.equals(Class.forName(trust).getMethod("isDeviceLocked",
                    int.class).invoke(manager, 0)));
        }
        stage = "foreground";
        ActivityManager.RunningTaskInfo task = shell.getSystemService(ActivityManager.class)
                .getRunningTasks(1).get(0);
        Class<?> t = task.getClass();
        require(BOARD.equals(task.topActivity) && t.getField("userId").getInt(task) == 0 &&
                t.getField("displayId").getInt(task) == 0 && t.getField("isFocused").getBoolean(task)
                && Integer.valueOf(1).equals(t.getMethod("getWindowingMode").invoke(task)));
    }

    int step = -1, buttons;
    AccessibilityNodeInfo apple;

    void visit(AccessibilityNodeInfo node) {
        if (node == null || !PKG.contentEquals(node.getPackageName())) return;
        if (node.isVisibleToUser()) {
            String text = String.valueOf(node.getText());
            if ("android.widget.Button".contentEquals(node.getClassName())) {
                require(node.isEnabled() && node.isClickable());
                int key = "Apple".equals(text) ? 1 : "Pear".equals(text) ? 2 : "Mango".equals(text) ? 4 : 0;
                require(key != 0 && (buttons & key) == 0);
                buttons |= key;
                if (key == 1) apple = node;
            }
            if (text.matches("Step [0-9]+")) {
                require(step < 0);
                step = Integer.parseInt(text.substring(5));
            }
        }
        for (int i = 0; i < node.getChildCount(); i++) visit(node.getChild(i));
    }

    static PorterUiLab read(UiAutomation ui) {
        stage = "cache";
        require(ui.clearCache());
        stage = "window";
        List<AccessibilityWindowInfo> windows = ui.getWindowsOnAllDisplays().get(0);
        require(windows != null);
        for (AccessibilityWindowInfo w : windows) {
            if (!w.isFocused() || w.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
            stage = "root";
            AccessibilityNodeInfo root = w.getRoot();
            require(root != null && PKG.contentEquals(root.getPackageName()));
            stage = "tree";
            PorterUiLab tree = new PorterUiLab();
            tree.visit(root);
            require(tree.step >= 0 && tree.buttons == 7);
            Rect bounds = new Rect();
            tree.apple.getBoundsInScreen(bounds);
            require(!bounds.isEmpty());
            if (center.isEmpty()) center.set(bounds);
            require(center.centerX() == bounds.centerX() && center.centerY() == bounds.centerY());
            return tree;
        }
        throw new IllegalStateException();
    }

    static double ms(long start) { return (System.nanoTime() - start) / 1e6; }

    // Run outside all timings while the connection is still active. Never log raw dumps.
    static void verifyServices(int batch) throws Exception {
        stage = "coexistence";
        Process dump = new ProcessBuilder("/system/bin/dumpsys", "accessibility").start();
        boolean launcher = false, agent = false;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(dump.getInputStream()))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.contains("Service[label=")) continue;
                launcher |= line.contains("id=com.supernova.launcher/.SupernovaAccessibilityService,");
                agent |= line.contains("id=com.supernova.agent/.PreviewAccessibility,");
            }
        }
        require(dump.waitFor() == 0);
        System.out.printf("bound,%d,%b,%b%n", batch, launcher, agent);
    }

    static void batch(Context shell, int batch, boolean probe) throws Exception {
        preflight(shell);
        stage = "constructor";
        long start = System.nanoTime();
        Object connection = Class.forName("android.app.UiAutomationConnection").getConstructor().newInstance();
        UiAutomation ui = UiAutomation.class.getConstructor(Looper.class,
                Class.forName("android.app.IUiAutomationConnection")).newInstance(Looper.getMainLooper(), connection);
        Method disconnect = UiAutomation.class.getMethod("disconnect");
        stage = "connect";
        UiAutomation.class.getMethod("connect", int.class)
                .invoke(ui, UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES);
        try {
            stage = "flags";
            AccessibilityServiceInfo info = ui.getServiceInfo();
            info.flags = AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS;
            ui.setServiceInfo(info);
            System.out.printf(Locale.US, "connect,%d,%.3f%n", batch, ms(start));
            for (int i = 1; i <= 10; i++) {
                preflight(shell);
                int step = (batch - 1) * 10 + i;
                long before = System.nanoTime();
                PorterUiLab current = read(ui);
                double readMs = ms(before);
                if (probe) {
                    System.out.printf(Locale.US, "probe,%d,%.3f,%d,%d%n",
                            current.step, readMs, center.centerX(), center.centerY());
                    verifyServices(batch);
                    return;
                }
                stage = "counter";
                require(current.step == step - 1);
                stage = "click";
                long sent = System.nanoTime();
                int polls = 0;
                boolean ok = false;
                try {
                    require(current.apple.performAction(AccessibilityNodeInfo.ACTION_CLICK));
                    while (ms(sent) < 2000) {
                        polls++;
                        int seen = read(ui).step;
                        if (seen == step) { ok = ms(sent) <= 2000; break; }
                        require(seen == step - 1);
                        SystemClock.sleep(20);
                    }
                } finally {
                    System.out.printf(Locale.US, "row,%d,%d,%.3f,%.3f,%d,%b%n",
                            batch, step, readMs, ms(sent), polls, ok);
                }
                require(ok);
            }
            verifyServices(batch);
        } finally {
            disconnect.invoke(ui);
        }
    }

    public static void main(String[] args) {
        try {
            require(android.os.Process.myUid() == 2000);
            Looper.prepareMainLooper();
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object thread = at.getMethod("systemMain").invoke(null);
            Context system = (Context) at.getMethod("getSystemContext").invoke(thread);
            Context shell = system.createPackageContext("com.android.shell", 0);
            new Thread(() -> {
                try {
                    boolean probe = args.length == 0 || !"measure".equals(args[0]);
                    for (int b = 1; b <= (probe ? 1 : 3); b++) batch(shell, b, probe);
                    System.exit(0);
                } catch (Throwable e) { fail(e); }
            }).start();
            Looper.loop();
        } catch (Throwable e) { fail(e); }
    }

    static void fail(Throwable error) {
        while (error.getCause() != null) error = error.getCause();
        System.err.println("failed," + stage + "," + error.getClass().getSimpleName());
        int count = 0;
        for (StackTraceElement frame : error.getStackTrace()) {
            if (++count > 5) break;
            System.err.println(frame);
        }
        System.exit(1);
    }
}
