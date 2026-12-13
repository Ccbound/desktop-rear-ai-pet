package com.mirearpet;

import android.content.ComponentName;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.view.InputEvent;
import android.view.KeyEvent;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStreamReader;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Locale;

/**
 * Privileged shell-process helper executed via Shizuku's newProcess + app_process.
 * Emits detailed step-by-step LOG lines to stdout for real-device debugging.
 */
public final class RearShellHelper {

    private static final class TaskInfo {
        final int rootId;
        final int displayId;
        final boolean visible;
        final String topComponent;
        final int childCount;

        TaskInfo(int rootId, int displayId, boolean visible, String topComponent, int childCount) {
            this.rootId = rootId;
            this.displayId = displayId;
            this.visible = visible;
            this.topComponent = topComponent;
            this.childCount = childCount;
        }
    }

    public static void main(String[] args) {
        try {
            try {
                Looper.prepareMainLooper();
            } catch (Throwable ignored) {}

            if (args == null || args.length < 2) {
                System.out.println("FAIL:invalid_args");
                System.exit(2);
            }

            String mode = args[0];
            String pkg = args[1];
            System.out.println("LOG:start mode=" + mode + " pkg=" + pkg + " uid=" + android.os.Process.myUid());

            Class<?> atmClass = Class.forName("android.app.IActivityTaskManager");
            IBinder atmBinder = (IBinder) Class.forName("android.os.ServiceManager")
                    .getMethod("getService", String.class).invoke(null, "activity_task");
            Object atm = Class.forName("android.app.IActivityTaskManager$Stub")
                    .getMethod("asInterface", IBinder.class).invoke(null, atmBinder);
            if (atm == null) {
                System.out.println("FAIL:atm_null");
                System.exit(1);
            }

            Method getRoots = atmClass.getMethod("getAllRootTaskInfos");
            Method moveRoot = atmClass.getMethod("moveRootTaskToDisplay", int.class, int.class);

            if ("diag".equals(mode)) {
                dumpEnvironment(atm, getRoots, pkg);
                System.out.println("OK:diag");
                System.exit(0);
            }

            if ("withdraw".equals(mode)) {
                handleWithdraw(atm, atmClass, getRoots, moveRoot, pkg);
                return;
            }

            if ("wake".equals(mode)) {
                int targetDisp = args.length >= 3 ? Integer.parseInt(args[2]) : 1;
                if (targetDisp != 1) throw new IllegalArgumentException("invalid rear display");
                ensureRearOn(atm, getRoots, pkg);
                System.out.println("OK:woke:display=" + targetDisp);
                System.exit(0);
            }

            if ("keepalive".equals(mode)) {
                int targetDisp = args.length >= 3 ? Integer.parseInt(args[2]) : 1;
                handleKeepAlive(atm, atmClass, getRoots, moveRoot, pkg, targetDisp);
                return;
            }

            if ("guard_repin".equals(mode) || "guard_start".equals(mode) || "guard_rebuild".equals(mode)) {
                if (args.length < 4) {
                    System.out.println("FAIL:invalid_args");
                    System.exit(2);
                }
                int displayId = Integer.parseInt(args[2]);
                String url = args[3];
                if (displayId != 1) {
                    System.out.println("FAIL:invalid_rear_display");
                    System.exit(2);
                } else if ("guard_repin".equals(mode)) {
                    checkedProjection = true;
                    transition = args.length > 4 && "lock".equals(args[4]);
                    boolean force = args.length > 4 && "notification".equals(args[4]);
                    System.out.println(refront(atm, atmClass, getRoots, pkg, url, force));
                } else {
                    System.out.println(startStrictRear(atm, atmClass, getRoots, pkg, url, false,
                            "guard_rebuild".equals(mode)));
                }
                System.exit(0);
                return;
            }

            if (!"project".equals(mode) || args.length < 4) {
                System.out.println("FAIL:invalid_args");
                System.exit(2);
            }

            int displayId = Integer.parseInt(args[2]);
            String url = args[3];
            if (displayId != 1) throw new IllegalArgumentException("invalid rear display");
            checkedProjection = true;
            if (args.length > 4 && "restore".equals(args[4])) {
                String result = refront(atm, atmClass, getRoots, pkg, url, true);
                // Only a missing or persistently hidden task warrants a full projection.
                if (!result.startsWith("OK:no_rear_task") && !result.startsWith("OK:refront_pending:")
                        && !result.startsWith("FAIL:wrong_display:")) {
                    System.out.println(result);
                    System.exit(result.startsWith("OK:") ? 0 : 1);
                    return;
                }
            }
            handleProject(atm, atmClass, getRoots, moveRoot, pkg, displayId, url);
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            System.out.println("FAIL:exception:" + cause.getClass().getSimpleName() + ":" + oneLine(String.valueOf(cause.getMessage())));
            System.exit(1);
        }
    }

    private static Object[] wakeLockArgs(Method method, IBinder token, int displayId) {
        Class<?>[] types = method.getParameterTypes();
        if (types.length < 7 || types.length > 9 || types[0] != IBinder.class || types[1] != int.class
                || types[2] != String.class || types[3] != String.class
                || types[4] != android.os.WorkSource.class || types[5] != String.class) return null;
        Object[] args = new Object[types.length];
        args[0] = token;
        args[1] = android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK;
        args[2] = "MiRearPet::rear-screen-on";
        args[3] = "com.android.shell";
        // Display id follows historyTag. Newer APIs append callback and flags.
        int displayIndex = -1;
        for (int i = 6; i < types.length; i++) {
            if (types[i] == int.class) {
                if (displayIndex < 0) displayIndex = i;
                else args[i] = 0;
            } else if (types[i] == long.class) args[i] = 0L;
            else if (types[i] == boolean.class) args[i] = false;
            else if (types[i].isPrimitive()) return null;
        }
        if (displayIndex < 0) return null;
        args[displayIndex] = displayId;
        return args;
    }

    private static String signature(Method m) {
        java.util.List<String> names = new java.util.ArrayList<>();
        for (Class<?> type : m.getParameterTypes()) names.add(type.getSimpleName());
        return "(" + String.join(",", names) + ")";
    }

    private static void printSignatures() {
        StringBuilder out = new StringBuilder("IPowerManager.acquireWakeLock:");
        try {
            for (Method m : Class.forName("android.os.IPowerManager").getMethods())
                if ("acquireWakeLock".equals(m.getName())) out.append(" ").append(signature(m));
        } catch (Throwable t) { out.append(t.getClass().getSimpleName()); }
        System.out.println(out);
    }

    private static Method acquireRearWakeLock(Class<?> api, Object power, IBinder token, int displayId) {
        Throwable last = null;
        for (Method m : api.getMethods()) {
            if (!"acquireWakeLock".equals(m.getName())) continue;
            Object[] args = wakeLockArgs(m, token, displayId);
            if (args == null || displayId != 1) continue;
            try {
                m.invoke(power, args);
                System.out.println("WAKELOCK:ACQUIRED sig=" + signature(m) + " displayId=1");
                return m;
            } catch (ReflectiveOperationException | IllegalArgumentException e) {
                last = e.getCause() == null ? e : e.getCause();
            }
        }
        System.out.println(last == null ? "WAKELOCK:NO_MATCH" : "WAKELOCK:INVOKE_FAILED " + oneLine(last.toString()));
        printSignatures();
        return null;
    }

    private static void dumpEnvironment(Object atm, Method getRoots, String pkg) throws Exception {
        dumpRoots("snapshot", atm, getRoots, pkg);
        printSignatures();
        String views = runCmd("sh", "-c", "dumpsys display | grep DisplayViewport");
        for (int id = 0; id <= 1; id++) {
            try {
                Object info = getDisplayInfo(id);
                Class<?> type = info.getClass();
                String active = "?";
                for (String line : views.split("\n")) {
                    java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                            "DisplayViewport\\{[^}]*?\\bdisplayId=" + id + "\\b[^}]*\\}").matcher(line);
                    if (m.find()) {
                        java.util.regex.Matcher a = java.util.regex.Pattern.compile("isActive=(true|false)").matcher(m.group());
                        if (a.find()) active = a.group(1);
                    }
                }
                System.out.println("d" + id + " state=" + type.getField("state").getInt(info)
                        + " isActive=" + active + " size=" + type.getField("logicalWidth").getInt(info)
                        + "x" + type.getField("logicalHeight").getInt(info));
            } catch (Exception e) { System.out.println("d" + id + " unavailable"); }
        }
        String windows = runCmd("sh", "-c", "dumpsys window displays | grep -E 'Display: mDisplayId=|m(CurrentFocus|FocusedApp|ObscuringWindow|LastWakeLockObscuringWindow|TopFullscreenOpaqueWindowState)='");
        boolean rear = false;
        for (String line : windows.split("\n")) {
            String value = line.trim();
            if (value.startsWith("Display: mDisplayId=")) rear = value.matches("Display: mDisplayId=1\\b.*");
            else if (rear && value.startsWith("m")) System.out.println(value);
        }
    }

    private static boolean transition;

    private static String automaticFront(Object atm, Method roots, String pkg) throws Exception {
        boolean woke = false;
        int rootId = -1;
        for (int step = 0; step <= 3; step++) {
            String blocker = findYieldBlocker(atm, roots, pkg, 1);
            if (blocker != null) return "OK:yield:" + blocker;
            TaskInfo task = findTask(atm, roots, pkg, "RearPetActivity");
            if (task == null) return "OK:no_rear_task";
            if (task.displayId != 1) return "FAIL:wrong_display:d=" + task.displayId;
            if (task.visible) return step == 0 ? "OK:already_on_rear"
                    : woke ? "OK:refront_woke_visible" : "OK:refront_visible";
            if (step == 3) break;
            if (step == 0) rootId = task.rootId;
            if (rootId != task.rootId) return "OK:yield:task_changed";
            boolean launcher = false;
            for (Object root : (List<?>) roots.invoke(atm)) {
                Class<?> t = root.getClass();
                if (t.getField("displayId").getInt(root) != 1 || !t.getField("visible").getBoolean(root)) continue;
                ComponentName top = (ComponentName)t.getField("topActivity").get(root);
                if (top == null || !top.getClassName().endsWith("SubScreenLauncher")) return "OK:yield:other_rear";
                launcher = true;
            }
            if (!launcher) return "OK:yield:no_rear_launcher";
            checkpoint(atm, roots, pkg);
            Object info = getDisplayInfo(1);
            if (info == null) return "FAIL:rear_display_missing";
            int state = info.getClass().getField("state").getInt(info);
            if (step == 0) {
                if (state == android.view.Display.STATE_ON) continue;
                if (state != android.view.Display.STATE_DOZE && state != android.view.Display.STATE_DOZE_SUSPEND
                        && !(transition && state == android.view.Display.STATE_OFF)) return "OK:yield:rear_off";
                wakeDisplay(1);
                woke = true;
                for (int i = 0; i < 5 && !rearOn(); i++) SystemClock.sleep(50);
                if (!rearOn()) return "WARN:refront_still_hidden:wake_timeout";
                continue;
            }
            if (state != android.view.Display.STATE_ON) return "WARN:refront_still_hidden:dimmed";
            if (step == 1) tryMoveTaskToFront(rootId, 1);
            else runCmd("am", "start", "--display", "1", "--activity-reorder-to-front",
                    "--activity-single-top", "-n", pkg + "/.RearPetActivity", "--ez", "existing_only", "true",
                    "--ez", "strict_rear", "true", "--ei", "target_display", "1");
            SystemClock.sleep(220);
        }
        return "WARN:refront_still_hidden";
    }

    private static void dumpRoots(String label, Object atm, Method getRoots, String pkg) throws Exception {
        List<?> roots = (List<?>) getRoots.invoke(atm);
        if (roots == null) {
            System.out.println("LOG:roots_" + label + "=null");
            return;
        }
        StringBuilder sb = new StringBuilder();
        int count = 0;
        boolean frontSeen = false;
        for (Object root : roots) {
            Class<?> type = root.getClass();
            int rootId = type.getField("taskId").getInt(root);
            int dId = type.getField("displayId").getInt(root);
            boolean vis = type.getField("visible").getBoolean(root);
            ComponentName top = (ComponentName) type.getField("topActivity").get(root);
            String topStr = top != null ? top.flattenToShortString() : "null";
            String[] names = (String[]) type.getField("childTaskNames").get(root);
            int nChildren = names != null ? names.length : 0;
            boolean relevant = vis || dId != 0 || topStr.contains(pkg) || topStr.contains("subscreen");
            if ("snapshot".equals(label) ? dId == 1 || (dId == 0 && !frontSeen && vis) : relevant && count < 12) {
                if (dId == 0) frontSeen = true;
                sb.append("{id=").append(rootId)
                        .append(",d=").append(dId)
                        .append(",vis=").append(vis)
                        .append(",ch=").append(nChildren)
                        .append(",top=").append(topStr)
                        .append("} ");
                count++;
            }
        }
        System.out.println("LOG:roots_" + label + "(total=" + roots.size() + ")=" + sb.toString().trim());
    }

    /**
     * Persistent shell daemon held while Guard Mode is enabled:
     * 1) Acquires a rear-display-only SCREEN_BRIGHT_WAKE_LOCK on displayId=1
     *    so locking Display 0 does NOT automatically blank Display 1.
     * 2) Listens on stdin for "refront" / "wake" / "pause_lock" / "resume_lock" / "quit" commands with 0% idle CPU.
     */
    private static void handleKeepAlive(Object atm, Class<?> atmClass, Method getRoots, Method moveRoot,
                                        String pkg, int displayId) {
        Object power = null;
        Method acquireMethod = null;
        Method releaseMethod = null;
        android.os.Binder wakeToken = new android.os.Binder();
        boolean lockHeld = false;
        boolean cameraPaused = false;
        try {
            Class<?> smClass = Class.forName("android.os.ServiceManager");
            IBinder powerBinder = (IBinder) smClass.getMethod("getService", String.class).invoke(null, "power");
            Class<?> powerApi = Class.forName("android.os.IPowerManager");
            power = Class.forName("android.os.IPowerManager$Stub")
                    .getMethod("asInterface", IBinder.class).invoke(null, powerBinder);
            releaseMethod = powerApi.getMethod("releaseWakeLock", IBinder.class, int.class);

            if (displayId != 1) return;
            acquireMethod = acquireRearWakeLock(powerApi, power, wakeToken, displayId);
            lockHeld = acquireMethod != null;
        } catch (Throwable t) {
            Throwable c = t.getCause() != null ? t.getCause() : t;
            printSignatures();
            System.out.println("WAKELOCK:INVOKE_FAILED " + c.getClass().getSimpleName() + ":" + oneLine(String.valueOf(c.getMessage()), 160));
        }
        System.out.flush();

        try (BufferedReader br = new BufferedReader(new InputStreamReader(System.in))) {
            String line;
            while ((line = br.readLine()) != null) {
                String cmd = line.trim();
                if ("quit".equals(cmd)) break;
                if ("pause_lock".equals(cmd)) {
                    cameraPaused = true;
                    if (lockHeld && power != null && releaseMethod != null) {
                        try {
                            releaseMethod.invoke(power, wakeToken, 0);
                            lockHeld = false;
                            System.out.println("LOG:rear_wakelock=PAUSED_FOR_CAMERA");
                        } catch (Throwable t) {
                            System.out.println("LOG:rear_wakelock_pause_err=" + oneLine(String.valueOf(t.getMessage()), 120));
                        }
                    }
                    System.out.flush();
                } else if ("resume_lock".equals(cmd)) {
                    cameraPaused = false;
                    if (!lockHeld && power != null) {
                        try {
                            acquireMethod = acquireRearWakeLock(Class.forName("android.os.IPowerManager"), power, wakeToken, displayId);
                            lockHeld = acquireMethod != null;
                        } catch (Throwable t) {
                            System.out.println("LOG:rear_wakelock_resume_err=" + oneLine(String.valueOf(t.getMessage()), 120));
                        }
                    }
                    System.out.flush();
                } else if ("wake".equals(cmd)) {
                    try {
                        if (cameraPaused) {
                            System.out.println("LOG:wake_skip=camera_paused");
                        } else {
                            String blocker = findYieldBlocker(atm, getRoots, pkg, displayId);
                            if (blocker != null) {
                                System.out.println("LOG:wake_skip=" + blocker);
                            } else {
                                wakeDisplay(displayId);
                            }
                        }
                    } catch (Throwable ignored) {}
                    System.out.flush();
                } else if ("refront".equals(cmd)) {
                    try {
                        if (cameraPaused) {
                            System.out.println("LOG:lock_refront_skip=camera_paused");
                            System.out.flush();
                            continue;
                        }
                        String result = refront(atm, atmClass, getRoots, pkg, null, false);
                        System.out.println("LOG:lock_refront=" + result);
                    } catch (Throwable t) {
                        System.out.println("LOG:lock_refront_err=" + oneLine(String.valueOf(t.getMessage()), 140));
                    }
                    System.out.flush();
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (lockHeld && power != null && releaseMethod != null) {
                try {
                    releaseMethod.invoke(power, wakeToken, 0);
                    System.out.println("LOG:rear_wakelock=RELEASED");
                } catch (Throwable ignored) {}
            }
            System.out.flush();
        }
    }

    private static boolean checkedProjection;

    private static void checkpoint(Object atm, Method roots, String pkg) throws Exception {
        String reason = findYieldBlocker(atm, roots, pkg, 1);
        if (reason == null && callIsActive()) reason = "call_active";
        if (reason == null && checkedProjection) {
            System.out.println("CHECK:projection");
            System.out.flush();
            if (System.in.read() != 1) reason = "cancelled";
        }
        if (reason != null) {
            System.out.println("OK:yield:" + reason);
            System.exit(0);
        }
    }

    private static boolean rearOn() throws Exception {
        Object info = getDisplayInfo(1);
        return info != null && info.getClass().getField("state").getInt(info) == android.view.Display.STATE_ON;
    }

    private static void ensureRearOn(Object atm, Method roots, String pkg) throws Exception {
        checkpoint(atm, roots, pkg);
        if (rearOn()) return;
        wakeDisplay(1);
        for (int i = 0; i < 15; ++i) {
            SystemClock.sleep(80);
            if (rearOn()) {
                checkpoint(atm, roots, pkg);
                return;
            }
            if (i == 5) {
                checkpoint(atm, roots, pkg);
                runCmd("input", "-d", "1", "keyevent", "KEYCODE_WAKEUP");
            }
        }
        System.out.println("FAIL:wake_display_off");
        System.exit(1);
    }

    private static String refront(Object atm, Class<?> atmClass, Method getRoots,
                                  String pkg, String url, boolean force) throws Exception {
        if (!force) return automaticFront(atm, getRoots, pkg);
        for (int attempt = 0; attempt <= 2; attempt++) {
            String blocker = findYieldBlocker(atm, getRoots, pkg, 1);
            if (blocker != null) return "OK:yield:" + blocker;
            TaskInfo task = findTask(atm, getRoots, pkg, "RearPetActivity");
            if (task == null) return "OK:no_rear_task";
            if (force) ensureRearOn(atm, getRoots, pkg);
            if (task.displayId != 1) return removeWrongDisplay(atm, atmClass, task);
            if (task.visible) {
                return attempt == 0 ? "OK:already_on_rear" : "OK:refront_silent";
            }
            if (attempt == 2) break;
            if (force) checkpoint(atm, getRoots, pkg);
            task = findTask(atm, getRoots, pkg, "RearPetActivity");
            if (task == null) return "OK:no_rear_task";
            if (task.displayId != 1) return removeWrongDisplay(atm, atmClass, task);
            blocker = findYieldBlocker(atm, getRoots, pkg, 1);
            if (blocker != null) return "OK:yield:" + blocker;
            if (force) checkpoint(atm, getRoots, pkg);
            tryMoveTaskToFront(task.rootId, 1);
            trySetFocusedRootTask(atm, atmClass, task.rootId);
            SystemClock.sleep(220);
        }
        return "OK:refront_pending:display=1";
    }

    private static String removeWrongDisplay(Object atm, Class<?> atmClass, TaskInfo task) {
        tryRemoveTask(atm, atmClass, task.rootId);
        return "FAIL:wrong_display:d=" + task.displayId;
    }

    private static Object getDisplayInfo(int id) throws ReflectiveOperationException {
        Class<?> displayGlobal = Class.forName("android.hardware.display.DisplayManagerGlobal");
        Object dm = displayGlobal.getMethod("getInstance").invoke(null);
        return displayGlobal.getMethod("getDisplayInfo", int.class).invoke(dm, id);
    }

    private static boolean frontIsOffAndLocked() {
        try {
            Object info = getDisplayInfo(0);
            if (info == null || info.getClass().getField("state").getInt(info) != android.view.Display.STATE_OFF) return false;
            Class<?> serviceManager = Class.forName("android.os.ServiceManager");
            IBinder binder = (IBinder) serviceManager.getMethod("getService", String.class).invoke(null, "window");
            Object wm = Class.forName("android.view.IWindowManager$Stub").getMethod("asInterface", IBinder.class)
                    .invoke(null, binder);
            return Boolean.TRUE.equals(Class.forName("android.view.IWindowManager")
                    .getMethod("isKeyguardLocked").invoke(wm));
        } catch (ReflectiveOperationException | RuntimeException e) {
            System.out.println("LOG:locked_rebuild_check_failed " + e);
            return false;
        }
    }

    private static boolean callIsActive() {
        try {
            IBinder binder = (IBinder) Class.forName("android.os.ServiceManager")
                    .getMethod("getService", String.class).invoke(null, "audio");
            Object audio = Class.forName("android.media.IAudioService$Stub").getMethod("asInterface", IBinder.class)
                    .invoke(null, binder);
            int mode = (Integer) Class.forName("android.media.IAudioService").getMethod("getMode").invoke(audio);
            return mode != android.media.AudioManager.MODE_NORMAL;
        } catch (ReflectiveOperationException | RuntimeException e) {
            System.out.println("LOG:guard_audio_check_failed " + e);
            return true;
        }
    }

    private static String startStrictRear(Object atm, Class<?> atmClass, Method getRoots, String pkg,
                                          String url, boolean refront, boolean rebuild) throws Exception {
        String blocker = findYieldBlocker(atm, getRoots, pkg, 1);
        if (blocker != null) return "OK:yield:" + blocker;
        if (callIsActive()) return "OK:yield:call_active";
        if (!frontIsOffAndLocked()) return "OK:yield:front_not_off_locked";
        TaskInfo task = findTask(atm, getRoots, pkg, "RearPetActivity");
        if (task != null && task.displayId != 1) return removeWrongDisplay(atm, atmClass, task);
        if (refront && task == null) return "OK:no_rear_task";
        if (task != null && task.visible) return "OK:already_on_rear";
        if (rebuild && task != null) {
            tryRemoveTask(atm, atmClass, task.rootId);
            SystemClock.sleep(150);
            if (findTask(atm, getRoots, pkg, "RearPetActivity") != null) return "FAIL:rebuild_remove";
        }
        java.util.List<String> cmd = new java.util.ArrayList<>(java.util.Arrays.asList(
                "am", "start", "--display", "1", "-n", pkg + "/.RearPetActivity",
                "--activity-reorder-to-front", "--activity-single-top",
                "--ez", "strict_rear", "true", "--ei", "target_display", "1"));
        java.util.Collections.addAll(cmd, "--ez", "locked_rebuild", "true");
        if (url != null && !url.isEmpty()) java.util.Collections.addAll(cmd, "--es", "url", url);
        blocker = findYieldBlocker(atm, getRoots, pkg, 1);
        if (blocker != null) return "OK:yield:" + blocker;
        if (getDisplayInfo(1) == null) return "FAIL:rear_display_missing";
        if (callIsActive()) return "OK:yield:call_active";
        if (!frontIsOffAndLocked()) return "OK:yield:front_not_off_locked";
        String out = runCmd(cmd.toArray(new String[0]));
        System.out.println("LOG:strict_rear_start=" + oneLine(out));
        long deadline = SystemClock.elapsedRealtime() + 1400L;
        do {
            task = findTask(atm, getRoots, pkg, "RearPetActivity");
            if (task != null) {
                if (task.displayId != 1) return removeWrongDisplay(atm, atmClass, task);
                if (task.visible) return refront ? "OK:refront_resumed" : "OK:rear_started";
            }
            SystemClock.sleep(100);
        } while (SystemClock.elapsedRealtime() < deadline);
        return refront ? "OK:refront_pending:display=1" : "FAIL:rear_start_not_visible";
    }

    private static void handleWithdraw(Object atm, Class<?> atmClass, Method getRoots, Method moveRoot, String pkg) throws Exception {
        TaskInfo existing = findTask(atm, getRoots, pkg, "RearPetActivity");
        if (existing == null) {
            System.out.println("OK:none");
            System.exit(0);
        }
        System.out.println("LOG:withdraw_target root=" + existing.rootId + " disp=" + existing.displayId + " vis=" + existing.visible);
        // Remove the task directly in place; NEVER bounce an active rear task back to Display 0!
        tryRemoveTask(atm, atmClass, existing.rootId);
        long deadline = SystemClock.uptimeMillis() + 1200L;
        boolean retriedRemove = false;
        while (SystemClock.uptimeMillis() < deadline) {
            try { Thread.sleep(120); } catch (InterruptedException ignored) { break; }
            TaskInfo check = findTask(atm, getRoots, pkg, "RearPetActivity");
            if (check == null) {
                System.out.println("OK:withdrawn:root=" + existing.rootId);
                System.exit(0);
            }
            if (!retriedRemove && SystemClock.uptimeMillis() + 500L >= deadline) {
                retriedRemove = true;
                tryRemoveTask(atm, atmClass, check.rootId);
            }
        }
        TaskInfo stuck = findTask(atm, getRoots, pkg, "RearPetActivity");
        if (stuck == null) {
            System.out.println("OK:withdrawn:root=" + existing.rootId);
            System.exit(0);
        }
        System.out.println("FAIL:withdraw_stuck:root=" + stuck.rootId + ":d=" + stuck.displayId + ":vis=" + stuck.visible);
        System.exit(1);
    }

    private static void handleProject(Object atm, Class<?> atmClass, Method getRoots, Method moveRoot,
                                      String pkg, int displayId, String url) throws Exception {
        String targetActivity = pkg + "/.RearPetActivity";
        dumpRoots("before", atm, getRoots, pkg);
        checkpoint(atm, getRoots, pkg);

        TaskInfo existing = findTask(atm, getRoots, pkg, "RearPetActivity");
        if (existing != null) {
            if (existing.displayId == displayId && existing.visible) {
                ensureRearOn(atm, getRoots, pkg);
                System.out.println("OK:already_on_rear:root=" + existing.rootId + ":display=" + displayId);
                System.exit(0);
            }
            // Any stale task (invisible on rear OR stuck on Display 0) must be cleanly removed
            // before staging a fresh Display-0 -> Display-1 launch so HyperOS never leaks a frozen Surface!
            System.out.println("LOG:cleanup_stale_task root=" + existing.rootId + " d=" + existing.displayId + " vis=" + existing.visible);
            checkpoint(atm, getRoots, pkg);
            tryRemoveTask(atm, atmClass, existing.rootId);
            try { Thread.sleep(360); } catch (InterruptedException ignored) {}
            existing = findTask(atm, getRoots, pkg, "RearPetActivity");
            if (existing != null) {
                System.out.println("FAIL:withdraw_stuck");
                System.exit(1);
            }
        }

        if (existing == null) {
            checkpoint(atm, getRoots, pkg);
            String startOut = runCmd("am", "start", "-W",
                    "--display", "0",
                    "-n", targetActivity,
                    "--es", "url", url,
                    "--ez", "rear_mode", "true",
                    "--ei", "target_display", String.valueOf(displayId));
            System.out.println("LOG:am_start_pet=" + oneLine(startOut, 160));
            existing = waitForTask(atm, getRoots, pkg, "RearPetActivity", 2400);
            if (existing == null) {
                System.out.println("FAIL:task_not_found:" + oneLine(startOut, 160));
                System.exit(1);
            }
            if (existing.displayId != 0) {
                checkpoint(atm, getRoots, pkg);
                moveRoot.invoke(atm, existing.rootId, 0);
                try { Thread.sleep(280); } catch (InterruptedException ignored) {}
            }
            try { Thread.sleep(220); } catch (InterruptedException ignored) {}
        }

        // CRITICAL HYPEROS INVARIANT:
        // NEVER invoke moveRootTaskToDisplay(rootId, 1) while RearPetActivity is still visible=true on Display 0!
        // Otherwise HyperOS SurfaceFlinger skips detaching its Display-0 surface and freezes a 976x596 window
        // on the top-left of the front screen. Actively cover Display 0 AND poll until visible==false!
        checkpoint(atm, getRoots, pkg);
        bringFrontCoverToDisplay0(atm, atmClass, getRoots, pkg, true);
        boolean hiddenOnFront = waitForTaskHiddenOnDisplay0(atm, getRoots, pkg, "RearPetActivity", 2800, true, atmClass);
        if (!hiddenOnFront) {
            dumpRoots("fail_still_vis", atm, getRoots, pkg);
            tryRemoveTask(atm, atmClass, existing.rootId);
            System.out.println("FAIL:still_visible_on_front:root=" + existing.rootId);
            System.exit(1);
        }

        // Wait 820ms AFTER ActivityTaskManager confirms visible==false so HyperOS onStop(d=0) (~600ms) + SurfaceFlinger detach finish
        try { Thread.sleep(820); } catch (InterruptedException ignored) {}

        // Refresh rootId right before move in case task changed
        checkpoint(atm, getRoots, pkg);
        TaskInfo readyToMove = findTask(atm, getRoots, pkg, "RearPetActivity");
        if (readyToMove == null) {
            System.out.println("FAIL:task_vanished_before_move");
            System.exit(1);
        }
        if (readyToMove.displayId == 0 && readyToMove.visible) {
            tryRemoveTask(atm, atmClass, readyToMove.rootId);
            System.out.println("FAIL:task_regained_front_before_move:root=" + readyToMove.rootId);
            System.exit(1);
        }

        TaskInfo afterMove;
        try {
            moveRoot.invoke(atm, readyToMove.rootId, displayId);
            afterMove = confirmVisibleRearTask(atm, atmClass, getRoots, pkg, displayId);
            if (afterMove == null || afterMove.displayId != displayId || !afterMove.visible) {
                // Stay clear of a second move if the task has regained visibility on Display 0.
                if (afterMove != null && afterMove.displayId != displayId && !afterMove.visible) {
                    checkpoint(atm, getRoots, pkg);
                    moveRoot.invoke(atm, afterMove.rootId, displayId);
                    afterMove = confirmVisibleRearTask(atm, atmClass, getRoots, pkg, displayId);
                }
            }
        } catch (Exception e) {
            tryRemoveTask(atm, atmClass, readyToMove.rootId);
            throw e;
        }
        if (afterMove != null && afterMove.displayId == displayId && afterMove.visible) {
            System.out.println("OK:moved:root=" + afterMove.rootId + ":display=" + displayId + ":vis=true");
            System.exit(0);
        }

        tryRemoveTask(atm, atmClass, afterMove != null ? afterMove.rootId : readyToMove.rootId);
        System.out.println("FAIL:move_not_confirmed:root=" + readyToMove.rootId + ":actualDisplay="
                + (afterMove != null ? afterMove.displayId : -1) + ":target=" + displayId);
        System.exit(1);
    }

    private static TaskInfo confirmVisibleRearTask(Object atm, Class<?> atmClass, Method getRoots,
                                                   String pkg, int displayId) throws Exception {
        ensureRearOn(atm, getRoots, pkg);
        long deadline = SystemClock.elapsedRealtime() + 1200L;
        int focusedRoot = -1;
        TaskInfo task;
        do {
            task = findTask(atm, getRoots, pkg, "RearPetActivity");
            if (task != null && task.displayId == displayId) {
                if (task.visible) return task;
                if (task.rootId != focusedRoot) {
                    checkpoint(atm, getRoots, pkg);
                    focusedRoot = task.rootId;
                    trySetFocusedRootTask(atm, atmClass, focusedRoot);
                    tryMoveTaskToFront(focusedRoot);
                }
            }
            SystemClock.sleep(80L);
        } while (SystemClock.elapsedRealtime() < deadline);
        return findTask(atm, getRoots, pkg, "RearPetActivity");
    }

    private static void bringFrontCoverToDisplay0(Object atm, Class<?> atmClass, Method getRoots,
                                                  String pkg, boolean preferMainActivity) {
        if (preferMainActivity) {
            try {
                TaskInfo mainTask = findTask(atm, getRoots, pkg, "MainActivity");
                if (mainTask != null && mainTask.displayId == 0) {
                    trySetFocusedRootTask(atm, atmClass, mainTask.rootId);
                }
            } catch (Throwable ignored) {}
            String out = runCmd("am", "start", "-W",
                    "--display", "0",
                    "-n", pkg + "/.MainActivity",
                    "--activity-single-top");
            System.out.println("LOG:bring_main=" + oneLine(out, 140));
        } else {
            String out = runCmd("am", "start", "-W",
                    "--display", "0",
                    "-a", "android.intent.action.MAIN",
                    "-c", "android.intent.category.HOME");
            System.out.println("LOG:bring_home=" + oneLine(out, 140));
        }
    }

    private static boolean waitForTaskHiddenOnDisplay0(Object atm, Method getRoots, String pkg,
                                                       String activityShort, long timeoutMs,
                                                       boolean triedMainFirst, Class<?> atmClass) throws Exception {
        long start = SystemClock.uptimeMillis();
        long deadline = start + timeoutMs;
        boolean homeFallbackSent = false;
        while (true) {
            TaskInfo t = findTask(atm, getRoots, pkg, activityShort);
            if (t == null) {
                System.out.println("LOG:wait_hidden task_gone elapsed=" + (SystemClock.uptimeMillis() - start) + "ms");
                return false;
            }
            if (t.displayId == 0 && !t.visible) {
                System.out.println("LOG:wait_hidden CONFIRMED root=" + t.rootId + " elapsed=" + (SystemClock.uptimeMillis() - start) + "ms");
                return true;
            }
            long elapsed = SystemClock.uptimeMillis() - start;
            if (triedMainFirst && !homeFallbackSent && elapsed > 1100) {
                // If HyperOS throttled MainActivity re-fronting, cover Display 0 with Home Launcher to force onStop()!
                homeFallbackSent = true;
                System.out.println("LOG:wait_hidden fallback_home after " + elapsed + "ms");
                checkpoint(atm, getRoots, pkg);
                bringFrontCoverToDisplay0(atm, atmClass, getRoots, pkg, false);
            }
            if (SystemClock.uptimeMillis() >= deadline) {
                System.out.println("LOG:wait_hidden TIMEOUT root=" + t.rootId + " d=" + t.displayId + " vis=" + t.visible);
                return false;
            }
            try { Thread.sleep(80); } catch (InterruptedException ignored) { return false; }
        }
    }

    private static void trySetFocusedRootTask(Object atm, Class<?> atmClass, int rootId) {
        try {
            Method setFocused = atmClass.getMethod("setFocusedRootTask", int.class);
            setFocused.invoke(atm, rootId);
        } catch (Throwable ignored) {}
    }

    private static void tryMoveTaskToFront(int taskId) {
        tryMoveTaskToFront(taskId, -1);
    }

    private static void tryMoveTaskToFront(int taskId, int displayId) {
        android.os.Bundle options = null;
        if (displayId > 0) {
            android.app.ActivityOptions launchOptions = android.app.ActivityOptions.makeBasic();
            launchOptions.setLaunchDisplayId(displayId);
            options = launchOptions.toBundle();
        }
        try {
            IBinder amBinder = (IBinder) Class.forName("android.os.ServiceManager")
                    .getMethod("getService", String.class).invoke(null, "activity");
            Object am = Class.forName("android.app.IActivityManager$Stub")
                    .getMethod("asInterface", IBinder.class).invoke(null, amBinder);
            if (am != null) {
                Method m = am.getClass().getMethod("moveTaskToFront",
                        Class.forName("android.app.IApplicationThread"), String.class, int.class, int.class, android.os.Bundle.class);
                m.invoke(am, null, "com.android.shell", taskId, 0, options);
                return;
            }
        } catch (Throwable ignored) {}
        try {
            IBinder atmBinder = (IBinder) Class.forName("android.os.ServiceManager")
                    .getMethod("getService", String.class).invoke(null, "activity_task");
            Object atm = Class.forName("android.app.IActivityTaskManager$Stub")
                    .getMethod("asInterface", IBinder.class).invoke(null, atmBinder);
            if (atm != null) {
                Method m = atm.getClass().getMethod("moveTaskToFront",
                        Class.forName("android.app.IApplicationThread"), String.class, int.class, int.class, android.os.Bundle.class);
                m.invoke(atm, null, "com.android.shell", taskId, 0, options);
            }
        } catch (Throwable ignored) {}
    }

    private static void tryRemoveTask(Object atm, Class<?> atmClass, int taskId) {
        try {
            Method removeTask = atmClass.getMethod("removeTask", int.class);
            Object res = removeTask.invoke(atm, taskId);
            System.out.println("LOG:removeTask(" + taskId + ")=" + res);
        } catch (Throwable t) {
            System.out.println("LOG:removeTask_err=" + oneLine(String.valueOf(t.getMessage()), 100));
        }
    }

    private static TaskInfo waitForTask(Object atm, Method getRoots, String pkg, String activityShort, long timeoutMs) throws Exception {
        long deadline = SystemClock.uptimeMillis() + timeoutMs;
        while (true) {
            TaskInfo found = findTask(atm, getRoots, pkg, activityShort);
            if (found != null) return found;
            if (SystemClock.uptimeMillis() >= deadline) return null;
            try { Thread.sleep(100); } catch (InterruptedException ignored) { return null; }
        }
    }

    /**
     * Returns a non-null blocker reason if Camera or a high-priority system UI currently owns
     * Display 0 or the target rear display, so Guard Mode yields cleanly without conflict.
     */
    private static String findYieldBlocker(Object atm, Method getRoots, String pkg, int targetDisplayId) throws Exception {
        List<?> roots = (List<?>) getRoots.invoke(atm);
        if (roots == null) return "task_state_unavailable";
        for (Object root : roots) {
            Class<?> type = root.getClass();
            int dId = type.getField("displayId").getInt(root);
            boolean vis = type.getField("visible").getBoolean(root);
            if (!vis) continue;
            ComponentName top = (ComponentName) type.getField("topActivity").get(root);
            String topStr = top != null ? top.flattenToShortString() : "";
            String[] names = (String[]) type.getField("childTaskNames").get(root);

            if (dId == 0) {
                if (isCameraComponent(topStr) || isProtectedRearComponent(topStr)) {
                    return "front_protected:" + topStr;
                }
                if (names != null) {
                    for (String n : names) {
                        if (isCameraComponent(n) || isProtectedRearComponent(n)) {
                            return "front_protected:" + n;
                        }
                    }
                }
            } else if (dId == targetDisplayId) {
                if (topStr.startsWith(pkg + "/")) continue;
                if (isCameraComponent(topStr)) {
                    return "rear_camera:" + topStr;
                }
                if (isProtectedRearComponent(topStr)) {
                    return "rear_system:" + topStr;
                }
                if (names != null) {
                    for (String n : names) {
                        if (n == null || n.startsWith(pkg + "/")) continue;
                        if (isCameraComponent(n)) return "rear_camera:" + n;
                        if (isProtectedRearComponent(n)) return "rear_system:" + n;
                    }
                }
            }
        }
        return null;
    }

    private static boolean isCameraComponent(String comp) {
        if (comp == null || comp.isEmpty()) return false;
        String s = comp.toLowerCase(Locale.US);
        return s.contains("com.android.camera")
                || s.contains("com.miui.camera")
                || s.contains("com.xiaomi.camera")
                || s.contains("googlecamera")
                || s.contains("camera")
                || s.contains("camcorder")
                || s.contains("qrcode")
                || s.contains("scanner")
                || s.contains("scanui")
                || s.contains("sightcapture");
    }

    private static boolean isProtectedRearComponent(String comp) {
        if (comp == null || comp.isEmpty()) return false;
        String s = comp.toLowerCase(Locale.US);
        return s.contains("incallui")
                || s.contains("incomingcall")
                || s.contains("in_call")
                || s.contains("telecom")
                || s.contains("dialer")
                || s.contains("voip")
                || s.contains("deskclock")
                || s.contains("alarm")
                || s.contains("selfie")
                || s.contains("subcamera");
    }

    private static TaskInfo findTask(Object atm, Method getRoots, String pkg, String activityShort) throws Exception {
        List<?> roots = (List<?>) getRoots.invoke(atm);
        if (roots == null) return null;
        for (Object root : roots) {
            Class<?> type = root.getClass();
            int rootId = type.getField("taskId").getInt(root);
            int displayId = type.getField("displayId").getInt(root);
            boolean visible = type.getField("visible").getBoolean(root);
            ComponentName top = (ComponentName) type.getField("topActivity").get(root);
            String[] names = (String[]) type.getField("childTaskNames").get(root);
            int nChildren = names != null ? names.length : 0;
            if (top != null && pkg.equals(top.getPackageName()) && top.getClassName().contains(activityShort)) {
                return new TaskInfo(rootId, displayId, visible, top.flattenToShortString(), nChildren);
            }
            if (names != null) {
                for (String n : names) {
                    if (n != null && n.startsWith(pkg + "/") && n.contains(activityShort)) {
                        return new TaskInfo(rootId, displayId, visible, n, nChildren);
                    }
                }
            }
        }
        return null;
    }

    private static void sleepDisplay(int displayId) {
        if (displayId <= 0) return; // Never put main display 0 to sleep!
        injectDisplayKey(displayId, KeyEvent.KEYCODE_SLEEP, "sleepDisplay");
    }

    private static void wakeDisplay(int displayId) {
        injectDisplayKey(displayId, KeyEvent.KEYCODE_WAKEUP, "wakeDisplay");
    }

    private static void injectDisplayKey(int displayId, int keyCode, String label) {
        String[] mgrClasses = new String[]{
                "android.hardware.input.InputManagerGlobal",
                "android.hardware.input.InputManager"
        };
        for (String clsName : mgrClasses) {
            try {
                Class<?> managerClass = Class.forName(clsName);
                Object manager = managerClass.getMethod("getInstance").invoke(null);
                if (manager == null) continue;
                Method inject = managerClass.getMethod("injectInputEvent", InputEvent.class, int.class);
                Method setDisplay = InputEvent.class.getMethod("setDisplayId", int.class);
                long now = SystemClock.uptimeMillis();
                KeyEvent down = new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0);
                KeyEvent up = new KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0);
                setDisplay.invoke(down, displayId);
                setDisplay.invoke(up, displayId);
                boolean r1 = (Boolean) inject.invoke(manager, down, 2);
                boolean r2 = (Boolean) inject.invoke(manager, up, 2);
                System.out.println("LOG:" + label + "(" + displayId + ") via " + clsName + " ok=" + (r1 && r2));
                if (r1 && r2 || keyCode != KeyEvent.KEYCODE_WAKEUP) return;
                break;
            } catch (Throwable ignored) {}
        }
        String keyName = (keyCode == KeyEvent.KEYCODE_SLEEP) ? "KEYCODE_SLEEP" : "KEYCODE_WAKEUP";
        String out = runCmd("input", "-d", String.valueOf(displayId), "keyevent", keyName);
        System.out.println("LOG:" + label + "(" + displayId + ") via input-cmd out=" + oneLine(out, 120));
    }

    private static String runCmd(String... cmd) {
        Process process = null;
        InputStream input = null;
        try {
            long deadline = SystemClock.elapsedRealtime() + 5000L;
            process = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            process.getOutputStream().close();
            input = process.getInputStream();
            InputStream pipe = input;
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            Thread reader = new Thread(() -> {
                try {
                    byte[] buffer = new byte[8192];
                    for (int n; (n = pipe.read(buffer)) != -1;) {
                        output.write(buffer, 0, Math.min(n, 256 * 1024 - output.size()));
                    }
                } catch (Exception ignored) {}
            }, "RearHelperOutput");
            reader.setDaemon(true);
            reader.start();
            long remaining = Math.max(0L, deadline - SystemClock.elapsedRealtime());
            if (!process.waitFor(remaining, TimeUnit.MILLISECONDS)) return "ERR:command timeout";
            remaining = deadline - SystemClock.elapsedRealtime();
            if (remaining > 0L) reader.join(remaining);
            if (reader.isAlive()) return "ERR:command output timeout";
            return new String(output.toByteArray(), StandardCharsets.UTF_8).trim();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "ERR:command interrupted";
        } catch (Throwable t) {
            return "ERR:" + t.getMessage();
        } finally {
            if (process != null && process.isAlive()) process.destroyForcibly();
            if (input != null) {
                try { input.close(); } catch (Exception ignored) {}
            }
        }
    }

    private static String oneLine(String s) {
        return oneLine(s, 240);
    }

    private static String oneLine(String s, int maxLen) {
        if (s == null) return "";
        String cleaned = s.replace('\n', ' ').replace('\r', ' ').replaceAll("\\s+", " ").trim();
        return cleaned.length() > maxLen ? cleaned.substring(0, maxLen) + "..." : cleaned;
    }
}
