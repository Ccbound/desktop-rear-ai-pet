package com.mirearpet;

import android.os.Handler;
import android.os.Build;
import android.content.Context;
import org.json.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import android.os.Looper;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Pure local in-app ring-buffer diagnostic logger.
 * Deliberately performs ZERO automatic background HTTP uploads so Wi-Fi radio is never woken up by logging.
 */
public final class DiagLog {
    public interface Listener {
        void onLogUpdated();
    }

    private static final int MAX_LINES = 200;
    private static final List<Event> LINES = new ArrayList<>(MAX_LINES + 1);

    private static final class Event {
        final String time, elapsed, tag, message;

        Event(String time, String elapsed, String tag, String message) {
            this.time = time;
            this.elapsed = elapsed;
            this.tag = tag;
            this.message = message;
        }

        JSONObject json() throws JSONException {
            return new JSONObject().put("time", time).put("elapsed", elapsed)
                    .put("tag", tag).put("message", message);
        }

        @Override public String toString() {
            return "[" + time + "] [" + elapsed + "] [" + tag + "] " + message;
        }
    }

    private static final List<Listener> LISTENERS = new CopyOnWriteArrayList<>();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile String serverBaseUrl = "";

    private DiagLog() {}

    public static void setServerUrl(String url) {
        if (url == null) {
            serverBaseUrl = "";
            return;
        }
        String u = url.trim();
        while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
        if (u.startsWith("http://") || u.startsWith("https://")) {
            serverBaseUrl = u;
        } else {
            serverBaseUrl = "";
        }
    }

    public static String getServerUrl() {
        return serverBaseUrl;
    }

    public static void addListener(Listener l) {
        if (l != null && !LISTENERS.contains(l)) LISTENERS.add(l);
    }

    public static void removeListener(Listener l) {
        LISTENERS.remove(l);
    }

    private static final ConcurrentHashMap<String, AtomicInteger> counts = new ConcurrentHashMap<>();
    private static volatile String wake = "尚未获取", snapshot = "尚未采集";
    static {
        for (String key : ("screen_off screen_on guard_check refront_try refront_ok refront_fail "
                + "recreate_try recreate_ok skip_eco skip_camera skip_call skip_yield skip_shz "
                + "skip_front_aod skip_front_unlocked skip_already_vis skip_no_task wakelock_ok wakelock_fail").split(" "))
            counts.put(key, new AtomicInteger());
    }

    static void count(String key) { counts.get(key).incrementAndGet(); }

    static void result(boolean repin, boolean ok, String detail) {
        if (detail.contains("OK:yield:") || detail.contains("OK:defer")) count("skip_yield");
        else if (detail.contains("OK:no_rear_task")) count("skip_no_task");
        else if (repin) count(ok && !detail.contains("pending") ? "refront_ok" : "refront_fail");
        else if (ok && !detail.contains("pending")) count("recreate_ok");
    }

    static void wakeResult(String line) {
        if (!line.startsWith("WAKELOCK:")) return;
        wake = redact(line);
        count(line.startsWith("WAKELOCK:ACQUIRED") ? "wakelock_ok" : "wakelock_fail");
    }

    static void snapshot(String value) { snapshot = redact(value); }

    private static final java.util.regex.Pattern IPV6 = ipv6Pattern();

    private static java.util.regex.Pattern ipv6Pattern() {
        String h = "[a-f0-9]{1,4}";
        StringBuilder forms = new StringBuilder("(?i)(?<![\\w:])(?:(?:" + h + ":){7}" + h);
        // A single :: replaces at least one group. Keep a bare :: as a log separator.
        forms.append("|::").append(h).append("(?::").append(h).append("){0,6}");
        for (int left = 1; left <= 7; left++) {
            forms.append("|(?:").append(h).append(":){").append(left).append("}:");
            if (left < 7) forms.append("(?:").append(h).append("(?::").append(h)
                    .append("){0,").append(6 - left).append("})?");
        }
        return java.util.regex.Pattern.compile(forms.append(")(?![\\w:])").toString());
    }

    static String redact(String value) {
        if (value == null) return "";
        String safe = value.replaceAll("(?i)\\b[a-z][a-z0-9+.-]*://[^\\s]+", "[URL]")
                .replaceAll("(?i)((?:token|key|auth|secret)[\"']?\\s*[:=]\\s*)[^&\\n,;]+", "$1***")
                .replaceAll("(?<!\\d)(?:\\d{1,3}\\.){3}\\d{1,3}(?!\\d)", "[IP]");
        return IPV6.matcher(safe).replaceAll("[IP]");
    }

    private static boolean locked(Context ctx) {
        android.app.KeyguardManager km = ctx.getSystemService(android.app.KeyguardManager.class);
        return km != null && km.isKeyguardLocked();
    }

    static void frontSkip(Context ctx) {
        int state = ShizukuBridge.getDisplayState(ctx, 0);
        if (!locked(ctx)) count("skip_front_unlocked");
        else if (state == android.view.Display.STATE_DOZE || state == android.view.Display.STATE_DOZE_SUSPEND)
            count("skip_front_aod");
    }

    static String screens(Context ctx) {
        return "d0=" + ShizukuBridge.getDisplayState(ctx, 0) + " d1=" + ShizukuBridge.getDisplayState(ctx, 1)
                + " keyguardLocked=" + locked(ctx);
    }

    public static void log(String tag, String msg) {
        String category = tag.matches("Screen|Display|Guard|KeepAlive|Pet|Diag|Shell") ? tag
                : tag.startsWith("Pet") || tag.equals("Web") ? "Pet"
                : tag.equals("Bridge") || tag.equals("Helper") ? "Shell" : "Diag";
        String safe = redact(msg);
        synchronized (LINES) {
            String ts = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(new Date());
            double seconds = (android.os.SystemClock.elapsedRealtime() - android.os.Process.getStartElapsedRealtime()) / 1000.0;
            String elapsed = String.format(Locale.US, "+%.3fs", seconds);
            for (String part : safe.split("\\r?\\n")) {
                if (part.trim().isEmpty()) continue;
                LINES.add(new Event(ts, elapsed, category, part));
                if (LINES.size() > MAX_LINES) LINES.remove(0);
            }
        }
        notifyListeners();
    }

    public static String getAllText() { return getTailText(MAX_LINES); }

    static JSONObject buildStructuredJson(Context ctx, String note) throws JSONException {
        JSONObject app = new JSONObject().put("package", ctx.getPackageName())
                .put("version", AppUpdater.getLocalVersionName(ctx));
        JSONObject device = new JSONObject().put("model", Build.MODEL).put("android", Build.VERSION.RELEASE)
                .put("api", Build.VERSION.SDK_INT);
        int d0 = ShizukuBridge.getDisplayState(ctx, 0);
        boolean locked = locked(ctx);
        JSONObject status = new JSONObject().put("shizuku", ShizukuBridge.isPermissionGranted() ? "OK"
                : ShizukuBridge.isBinderAlive() ? "NO_PERM" : "OFF").put("guard", RearGuardService.isRunning)
                .put("rotation", ShizukuBridge.getDisplayRotation(ctx, 1))
                .put("d0", d0).put("d1", ShizukuBridge.getDisplayState(ctx, 1)).put("keyguardLocked", locked)
                .put("lockedDim", locked && (d0 == 1 || d0 == 3 || d0 == 4)).put("lockedOff", locked && d0 == 1);
        JSONObject counters = new JSONObject();
        for (String name : new java.util.TreeSet<>(counts.keySet())) counters.put(name, counts.get(name).get());
        JSONArray events = new JSONArray();
        synchronized (LINES) {
            for (Event event : LINES) events.put(event.json());
        }
        return new JSONObject().put("schema_version", 1).put("app", app).put("device", device)
                .put("status", status).put("counters", counters).put("wakelock", wake)
                .put("events", events).put("diag_snapshot", snapshot).put("user_note", redact(note));
    }

    static String buildLocalReport(JSONObject data) {
        StringBuilder text = new StringBuilder("背屏诊断 v").append(data.optJSONObject("app").optString("version"))
                .append(" / ").append(Build.MODEL).append(" / Android ").append(Build.VERSION.RELEASE)
                .append(" API ").append(Build.VERSION.SDK_INT);
        for (String group : new String[]{"status", "counters"}) {
            JSONObject obj = data.optJSONObject(group);
            text.append("\n");
            java.util.Iterator<String> keys = obj.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                text.append(key).append("=").append(obj.opt(key)).append(" ");
            }
        }
        text.append("\nWakeLock ").append(data.optString("wakelock")).append("\n").append(data.optString("user_note"));
        JSONArray events = data.optJSONArray("events");
        for (int i = 0; i < events.length(); i++) {
            JSONObject e = events.optJSONObject(i);
            text.append("\n").append(e.optString("time")).append(" ").append(e.optString("elapsed"))
                    .append(" [").append(e.optString("tag")).append("] ").append(e.optString("message"));
        }
        return text.append("\n系统快照\n").append(data.optString("diag_snapshot")).toString();
    }

    public static String getTailText(int maxLines) {
        synchronized (LINES) {
            if (LINES.isEmpty()) return "（暂无日志，点上方按钮操作后会自动记录详细轨迹）";
            int start = Math.max(0, LINES.size() - maxLines);
            StringBuilder sb = new StringBuilder();
            for (int i = start; i < LINES.size(); i++) {
                sb.append(LINES.get(i)).append('\n');
            }
            return sb.toString().trim();
        }
    }

    public static void clear() {
        synchronized (LINES) {
            LINES.clear();
            snapshot = "尚未采集";
        }
        notifyListeners();
    }

    private static void notifyListeners() {
        MAIN.post(() -> {
            for (Listener l : LISTENERS) {
                try {
                    l.onLogUpdated();
                } catch (Throwable ignored) {}
            }
        });
    }
}
