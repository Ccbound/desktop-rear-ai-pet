package com.mirearpet;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.content.SharedPreferences;
import android.provider.Settings;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class AppUpdater {
    private static final String REPO = "nzz0991999-ai/xiaomi-rear-ai-pet";
    private static final String VERSION_URL = "https://raw.githubusercontent.com/" + REPO + "/main/version.json";
    private static final String VERSION_CDN = "https://cdn.jsdelivr.net/gh/" + REPO + "@main/version.json";
    private static final String RELEASE_URL = "https://github.com/" + REPO + "/releases/download/";
    private static final int MIN_DOWNLOAD_BYTES = 16 * 1024;
    private static final int MAX_METADATA_BYTES = 64 * 1024;
    private static final long INSTALL_TIMEOUT_MS = 60000L;
    private static final long INSTALL_LIMIT_MS = 300000L;
    private static final String SHIZUKU_PACKAGE = "moe.shizuku.privileged.api";
    private static final String SHIZUKU_CERT_SHA256 =
            "268b5590e868fb08bae7e0ac413564cd1ff88f5ccff74af9dbd0dc918e30db30";
    private static final int MAX_DOWNLOAD_BYTES = 32 * 1024 * 1024; // 32 MiB cap prevents OOM on bad responses

    public static final class UpdateInfo {
        public final boolean hasUpdate;
        public final long localVersionCode;
        public final String localVersionName;
        public final long remoteVersionCode;
        public final String remoteVersionName;
        public final String remoteSha256;
        public final String apkUrl;
        public final String source; // "lan" or "github"
        public final String error;

        public UpdateInfo(boolean hasUpdate, long localVersionCode, String localVersionName,
                          long remoteVersionCode, String remoteVersionName, String remoteSha256, String apkUrl,
                          String source, String error) {
            this.hasUpdate = hasUpdate;
            this.localVersionCode = localVersionCode;
            this.localVersionName = localVersionName;
            this.remoteVersionCode = remoteVersionCode;
            this.remoteVersionName = remoteVersionName;
            this.remoteSha256 = remoteSha256 != null ? remoteSha256 : "";
            this.apkUrl = apkUrl;
            this.source = source;
            this.error = error;
        }
    }

    public interface CheckCallback {
        void onResult(UpdateInfo info);
    }

    public interface InstallCallback {
        void onProgress(String statusText);
        void onDone(boolean ok, String detail);
    }


    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService AUTO = Executors.newSingleThreadExecutor();
    private static final ExecutorService MANUAL = Executors.newSingleThreadExecutor();
    private static final ExecutorService INSTALL = Executors.newSingleThreadExecutor();
    private static final ConcurrentHashMap<String, Installation> INSTALLING_PACKAGES = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Integer, Installation> INSTALL_SESSIONS = new ConcurrentHashMap<>();

    static final class ValidationException extends IOException {
        ValidationException(String message) { super(message); }
    }

    private static final class Installation {
        final String target;
        final InstallCallback callback;
        volatile long committedAt;
        long archiveVersion;
        UpdateInfo verifiedUpdate;
        volatile int sessionId = -1;
        volatile boolean waitingPermission;
        volatile boolean permissionPaused;
        volatile boolean confirmed;
        long progressAt;
        long reportedBytes;
        Runnable timeout;
        volatile Runnable resume;

        Installation(String target, InstallCallback callback) {
            this.target = target;
            this.callback = callback;
        }

        boolean current() { return INSTALLING_PACKAGES.get(target) == this; }

        synchronized void finish(boolean ok, String detail) {
            if (!INSTALLING_PACKAGES.remove(target, this)) return;
            if (sessionId >= 0) INSTALL_SESSIONS.remove(sessionId, this);
            if (timeout != null) MAIN.removeCallbacks(timeout);
            callback.onDone(ok, detail);
        }

        void progress(String detail) {
            MAIN.post(() -> {
                if (current() && !confirmed) callback.onProgress(detail);
            });
        }

        synchronized void bytes(long received, long length) {
            long now = SystemClock.elapsedRealtime();
            if (received <= reportedBytes || (progressAt != 0 && now - progressAt < 180 && received != length)) return;
            reportedBytes = received;
            progressAt = now;
            String size = Math.max(1, received / 1024) + " KB";
            progress(length > 0 ? "正在下载 " + Math.min(100, received * 100 / length) + "% (" + size + ")"
                    : "正在下载 " + size);
        }
    }

    static boolean reportInstallProgress(int sessionId, String detail) {
        Installation installation = INSTALL_SESSIONS.get(sessionId);
        if (installation == null) return false;
        installation.callback.onProgress(detail);
        return true;
    }

    static boolean finishInstall(int sessionId, boolean ok, String detail) {
        Installation installation = INSTALL_SESSIONS.get(sessionId);
        if (installation == null) return false;
        installation.finish(ok, detail);
        return true;
    }

    static boolean mayConfirmInstall(Context context, int sessionId) {
        Installation installation = INSTALL_SESSIONS.get(sessionId);
        PackageInstaller.SessionInfo session = context.getPackageManager().getPackageInstaller().getSessionInfo(sessionId);
        if (session == null) return false;
        if (installation == null) return true;
        synchronized (installation) {
            if (!installation.current() || installation.confirmed || installation.committedAt == 0) return false;
            installation.confirmed = true;
            return true;
        }
    }

    static String installStatusMessage(int status) {
        switch (status) {
            case PackageInstaller.STATUS_SUCCESS:
                return "安装成功";
            case PackageInstaller.STATUS_FAILURE_CONFLICT:
                return "安装包与手机上的应用签名不一致或发生冲突，请从原有渠道获取同签名版本。";
            case PackageInstaller.STATUS_FAILURE_ABORTED:
                return "系统安装已取消，想继续时请再点一次安装。";
            case PackageInstaller.STATUS_FAILURE_BLOCKED:
                return "系统安全设置阻止了安装，请按手机提示检查纯净模式和本应用的安装权限，再重试。";
            case PackageInstaller.STATUS_FAILURE_STORAGE:
                return "手机存储空间不足，请释放空间后重试。";
            case PackageInstaller.STATUS_FAILURE_INCOMPATIBLE:
                return "安装包与当前手机系统不兼容，请检查系统版本。";
            case PackageInstaller.STATUS_FAILURE_INVALID:
                return "系统无法验证安装包，请重新检查更新并获取官方安装包。";
            default:
                return "系统未完成安装，请回到应用重试，并留意系统的提示。";
        }
    }

    private static String requestError(Exception error) {
        String message = error.getMessage();
        if (error instanceof ValidationException) return message;
        if (error instanceof SocketTimeoutException) return "连接或下载超时，请切换网络后重试。";
        if (error instanceof UnknownHostException) return "无法找到下载服务器，请检查网络连接和 DNS 设置。";
        if (error instanceof javax.net.ssl.SSLException) return "安全连接失败，请检查手机日期和时间，或切换网络重试。";
        if (message != null && message.contains("HTTP 404")) return "找不到下载文件（HTTP 404），请等发布完成后重试。";
        if (message != null && (message.contains("ENOSPC") || message.contains("No space left"))) {
            return installStatusMessage(PackageInstaller.STATUS_FAILURE_STORAGE);
        }
        return "连接或读取文件失败，请检查 Wi-Fi 或移动网络后重试。";
    }

    private AppUpdater() {}

    public static long getLocalVersionCode(Context ctx) {
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                return pi.getLongVersionCode();
            }
            //noinspection deprecation
            return pi.versionCode;
        } catch (Throwable t) {
            return 0;
        }
    }

    public static String getLocalVersionName(Context ctx) {
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            return pi.versionName != null ? pi.versionName : "0.0.0";
        } catch (Throwable t) {
            return "0.0.0";
        }
    }

    private static String normalizeBase(String baseUrl) {
        if (baseUrl == null) return "";
        String u = baseUrl.trim();
        while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
        return u;
    }

    private static int compareSemver(String a, String b) {
        if (a == null) a = "0";
        if (b == null) b = "0";
        String ca = a.trim().replaceFirst("^[vV]", "");
        String cb = b.trim().replaceFirst("^[vV]", "");
        String[] pa = ca.split("\\.");
        String[] pb = cb.split("\\.");
        int n = Math.max(pa.length, pb.length);
        for (int i = 0; i < n; i++) {
            int va = i < pa.length ? parseIntSafe(pa[i]) : 0;
            int vb = i < pb.length ? parseIntSafe(pb[i]) : 0;
            if (va != vb) return Integer.compare(va, vb);
        }
        return 0;
    }

    private static int parseIntSafe(String s) {
        try {
            String digits = s.replaceAll("[^0-9].*$", "");
            return digits.isEmpty() ? 0 : Integer.parseInt(digits);
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static Signature[] extractSignatures(PackageInfo pi) {
        if (pi == null) return null;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && pi.signingInfo != null) {
            SigningInfo si = pi.signingInfo;
            Signature[] sigs = si.hasMultipleSigners() ? si.getApkContentsSigners() : si.getSigningCertificateHistory();
            if (sigs != null && sigs.length > 0) return sigs;
        }
        //noinspection deprecation
        return pi.signatures;
    }

    private static boolean signaturesOverlap(Signature[] a, Signature[] b) {
        if (a == null || b == null || a.length == 0 || b.length == 0) return false;
        for (Signature sa : a) {
            if (sa == null) continue;
            byte[] ba = sa.toByteArray();
            for (Signature sb : b) {
                if (sb != null && Arrays.equals(ba, sb.toByteArray())) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String hex(byte[] hash) {
        StringBuilder output = new StringBuilder(hash.length * 2);
        for (byte b : hash) {
            output.append(Character.forDigit((b & 0xff) >>> 4, 16));
            output.append(Character.forDigit(b & 0xf, 16));
        }
        return output.toString();
    }

    private static SharedPreferences state(Context app) {
        return app.getSharedPreferences("ota_update", Context.MODE_PRIVATE);
    }

    private static JSONObject readMetadata(UpdateTransport.Request req, InputStream in, long length) throws Exception {
        if (length > MAX_METADATA_BYTES) throw new ValidationException("版本信息太大，请稍后重试。");
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int count;
        while ((count = req.read(in, buffer)) != -1) {
            if (output.size() + count > MAX_METADATA_BYTES) throw new ValidationException("版本信息太大，请稍后重试。");
            output.write(buffer, 0, count);
        }
        try {
            return new JSONObject(output.toString(StandardCharsets.UTF_8.name()));
        } catch (org.json.JSONException e) {
            throw new ValidationException("更新服务器返回的版本信息无效，请稍后重试。");
        }
    }

    private static String validatedSha(String sha) throws ValidationException {
        if (!sha.isEmpty() && !sha.matches("[0-9a-fA-F]{64}")) {
            throw new ValidationException("更新服务器返回的 SHA-256 无效，请稍后重试。");
        }
        return sha;
    }

    public static void checkUpdateAsync(Context ctx, String baseUrl, boolean manual, CheckCallback cb) {
        Context app = ctx.getApplicationContext();
        String base = normalizeBase(baseUrl);
        long localVc = getLocalVersionCode(app);
        String localVn = getLocalVersionName(app);
        (manual ? MANUAL : AUTO).execute(() -> {
            UpdateInfo info = checkUpdate(app, base, localVc, localVn);
            MAIN.post(() -> cb.onResult(info));
        });
    }

    private static UpdateInfo checkUpdate(Context app, String base, long localVc, String localVn) {
        if (base.startsWith("http://") || base.startsWith("https://")) {
            try {
                JSONObject json = UpdateTransport.fetch(base + "/api/info", true, localVn, AppUpdater::readMetadata, ignored -> {});
                long remoteVc = json.optLong("apk_version_code", 0);
                String remoteVn = json.optString("apk_version_name", "");
                if (json.optBoolean("apk_available") && (remoteVc > 0 ? remoteVc > localVc
                        : compareSemver(remoteVn, localVn) > 0)) {
                    return new UpdateInfo(true, localVc, localVn, remoteVc, remoteVn,
                            validatedSha(json.isNull("apk_sha256") ? "" : json.optString("apk_sha256", "")),
                            base + "/download/MiRearPet.apk", "lan", "");
                }
            } catch (Exception e) {
                DiagLog.log("Update", "局域网检查失败 " + e.getMessage());
            }
        }

        try {
            return UpdateTransport.race(state(app), VERSION_URL, VERSION_CDN, true, localVn, (req, in, length) -> {
                JSONObject json = readMetadata(req, in, length);
                long remoteVc = json.optLong("version_code");
                String remoteVn = json.optString("version_name");
                String apkUrl = json.optString("apk_url");
                if (remoteVc <= 0 || !remoteVn.matches("[0-9]+(?:\\.[0-9]+){1,3}")
                        || !apkUrl.equals(RELEASE_URL + "v" + remoteVn + "/MiRearPet.apk")) {
                    throw new ValidationException("更新服务器返回的版本或下载地址无效，请稍后重试。");
                }
                return new UpdateInfo(remoteVc > localVc, localVc, localVn, remoteVc, remoteVn,
                        validatedSha(json.isNull("apk_sha256") ? "" : json.optString("apk_sha256", "")), apkUrl, "github", "");
            }, ignored -> {});
        } catch (Exception e) {
            return new UpdateInfo(false, localVc, localVn, 0, "", "", "", "", requestError(e));
        }
    }

    public static boolean isInstalling(String target) {
        return INSTALLING_PACKAGES.containsKey(target);
    }

    public static void onActivityPaused() {
        for (Installation install : INSTALLING_PACKAGES.values()) {
            if (install.waitingPermission) install.permissionPaused = true;
        }
    }

    public static void onActivityResumed(Activity activity) {
        for (Installation install : INSTALLING_PACKAGES.values()) {
            if (install.waitingPermission && install.permissionPaused) {
                install.waitingPermission = false;
                if (activity.getPackageManager().canRequestPackageInstalls()) {
                    INSTALL.execute(install.resume);
                } else {
                    install.finish(false, "请开启「允许来自此来源的应用」，然后再点一次安装。");
                }
            } else if (install.committedAt != 0) {
                reconcileSession(activity.getApplicationContext(), install, false);
            }
        }
    }

    public static void downloadAndInstallAsync(Activity activity, UpdateInfo info, InstallCallback cb) {
        installApkFromUrlAsync(activity, info.apkUrl, activity.getPackageName(), info, null, cb);
    }

    public static void installExternalApkAsync(Activity activity, String apkUrl, String targetPackage, String mirror, InstallCallback cb) {
        installApkFromUrlAsync(activity, apkUrl, targetPackage, null, mirror, cb);
    }

    private static void installApkFromUrlAsync(Activity activity, String url, String target, UpdateInfo expected,
                                               String mirror, InstallCallback cb) {
        Installation install = new Installation(target, cb);
        if (INSTALLING_PACKAGES.putIfAbsent(target, install) != null) {
            cb.onDone(false, "已有安装请求，请先处理系统安装提示。");
            return;
        }
        Context app = activity.getApplicationContext();
        install.progress("正在准备安装包…");
        INSTALL.execute(() -> {
            try {
                if (!install.current()) return;
                File apk = acquireApk(app, url, expected, mirror, install);
                install.resume = () -> {
                    if (!install.current()) return;
                    try {
                        // Settings may have been open for minutes; check the cache and permission again.
                        if (!app.getPackageManager().canRequestPackageInstalls()) {
                            MAIN.post(() -> install.finish(false, "请允许安装未知来源应用后重试。"));
                            return;
                        }
                        install.archiveVersion = verifyApk(app, apk, target, install.verifiedUpdate);
                        commitInstall(app, apk, install);
                    } catch (Exception e) {
                        MAIN.post(() -> install.finish(false, requestError(e)));
                    }
                };
                MAIN.post(() -> {
                    if (!install.current()) return;
                    if (activity.isDestroyed() || activity.isFinishing()) {
                        install.finish(false, "安装包已下载，请回到应用再点一次安装。");
                    } else if (!activity.getPackageManager().canRequestPackageInstalls()) {
                        install.waitingPermission = true;
                        install.callback.onProgress("请在系统设置中允许安装，返回后继续…");
                        try {
                            activity.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                    Uri.parse("package:" + activity.getPackageName())));
                        } catch (Exception e) {
                            install.finish(false, "请在系统设置中允许本应用安装未知来源应用，返回后重试。");
                        }
                    } else {
                        INSTALL.execute(install.resume);
                    }
                });
            } catch (Exception e) {
                DiagLog.log("Install", "获取安装包失败 " + e.getMessage());
                MAIN.post(() -> install.finish(false, requestError(e)));
            }
        });
    }

    // Only committed sessions have a deadline. A closed writer can leave an inactive confirmation UI.
    private static void scheduleSessionCheck(Context app, Installation install, long delay) {
        if (install.timeout != null) MAIN.removeCallbacks(install.timeout);
        install.timeout = () -> reconcileSession(app, install, true);
        MAIN.postDelayed(install.timeout, delay);
    }

    private static void reconcileSession(Context app, Installation install, boolean timeout) {
        if (!install.current() || install.committedAt == 0) return;
        PackageManager pm = app.getPackageManager();
        PackageInstaller installer = pm.getPackageInstaller();
        boolean present = false;
        boolean known = false;
        try {
            for (PackageInstaller.SessionInfo session : installer.getMySessions()) {
                if (session.getSessionId() == install.sessionId) {
                    present = true;
                    break;
                }
            }
            known = true;
        } catch (RuntimeException e) {
            DiagLog.log("Install", "无法读取系统安装会话 " + e);
        }
        try {
            if (pm.getPackageInfo(install.target, 0).getLongVersionCode() >= install.archiveVersion) {
                install.finish(true, installStatusMessage(PackageInstaller.STATUS_SUCCESS));
                return;
            }
        } catch (PackageManager.NameNotFoundException ignored) {
        } catch (RuntimeException e) {
            DiagLog.log("Install", "无法确认安装版本 " + e);
        }
        long remaining = INSTALL_LIMIT_MS - (SystemClock.elapsedRealtime() - install.committedAt);
        if (remaining <= 0) {
            if (present) abandon(installer, install.sessionId);
            install.finish(false, "安装等待超时，请回到应用重新点击安装。");
        } else if (timeout && known && !present) {
            install.finish(false, "系统安装已结束或未完成，可以重新点击安装。");
        } else if (timeout) {
            scheduleSessionCheck(app, install, Math.min(INSTALL_TIMEOUT_MS, remaining));
        } else if (known && !present) {
            // Allow the final broadcast to win the race with Activity.onResume().
            scheduleSessionCheck(app, install, Math.min(1500L, remaining));
        }
    }

    private static final class TransferFailure extends Exception {
        TransferFailure(Exception cause) { super(cause); }
    }

    private static File acquireApk(Context app, String url, UpdateInfo expected, String mirror,
                                   Installation install) throws Exception {
        install.verifiedUpdate = expected;
        try {
            return getCachedOrDownload(app, url, expected, install);
        } catch (TransferFailure failure) {
            if (!install.current()) throw failure;
            if (expected != null && "lan".equals(expected.source)) {
                install.progress("局域网下载中断，正在核对在线版本…");
                UpdateInfo online = checkUpdate(app, "", expected.localVersionCode, expected.localVersionName);
                if (!online.hasUpdate || online.remoteSha256.isEmpty()
                        || online.remoteVersionCode < expected.remoteVersionCode
                        || compareSemver(online.remoteVersionName, expected.remoteVersionName) < 0) {
                    throw new ValidationException("局域网下载失败，在线镜像暂未提供可用版本。");
                }
                install.verifiedUpdate = online;
                mirror = online.apkUrl;
            }
            if (mirror == null) throw (Exception) failure.getCause();
            install.progress("正在从在线镜像重新下载…");
            synchronized (install) { install.reportedBytes = 0; install.progressAt = 0; }
            return getCachedOrDownload(app, mirror, install.verifiedUpdate, install);
        }
    }

    private static File getCachedOrDownload(Context app, String url, UpdateInfo expected, Installation install) throws Exception {
        String metadata = url + "\n" + (expected == null ? "Shizuku"
                : expected.remoteVersionCode + "\n" + expected.remoteVersionName + "\n" + expected.remoteSha256);
        SharedPreferences state = state(app);
        String key = "cached_apk_" + install.target;
        File cached = new File(app.getCacheDir(), key + ".apk");
        if (cached.isFile() && metadata.equals(state.getString(key, ""))) {
            try {
                verifyApk(app, cached, install.target, expected);
                return cached;
            } catch (Exception e) {
                DiagLog.log("Install", "已缓存安装包失效 " + e.getMessage());
            }
        }
        UpdateTransport.Reader<File> reader = (req, in, length) -> downloadApk(app, req, in, length, install, expected);
        String version = getLocalVersionName(app);
        File temp;
        if (UpdateTransport.isGitHubUrl(new URL(url))) {
            temp = UpdateTransport.race(state, url, null, false, version, reader, File::delete);
        } else {
            try {
                temp = UpdateTransport.fetch(url, false, version, reader, File::delete);
            } catch (IOException e) {
                throw new TransferFailure(e);
            }
        }
        try {
            if (!temp.renameTo(cached)) throw new ValidationException("无法保存安装包，请释放手机存储空间后重试。");
            state.edit().putString(key, metadata).apply();
            return cached;
        } finally {
            temp.delete();
        }
    }

    private static File downloadApk(Context app, UpdateTransport.Request req, InputStream in, long length,
                                    Installation install, UpdateInfo expected) throws Exception {
        if (length >= 0 && !isAllowedApkSize(length)) {
            throw new ValidationException("服务器返回的安装包大小异常，请重新检查更新。");
        }
        synchronized (install) {
            if (install.reportedBytes != 0) install.progress("正在切换下载线路…");
            install.reportedBytes = 0;
            install.progressAt = 0;
        }
        File temp;
        try {
            temp = File.createTempFile("ota_download_", ".apk", app.getCacheDir());
        } catch (IOException e) {
            throw new IllegalStateException("无法创建安装缓存，请检查存储空间", e);
        }
        boolean valid = false;
        try {
            int total = 0;
            try (FileOutputStream out = new FileOutputStream(temp)) {
                byte[] buffer = new byte[16384];
                int count;
                while ((count = req.read(in, buffer)) != -1) {
                    if (!install.current()) throw new IOException("安装请求已结束");
                    if (count == 0) continue;
                    boolean invalidHeader = (total == 0 && (buffer[0] != 'P' || (count >= 2 && buffer[1] != 'K')))
                            || (total == 1 && buffer[0] != 'K');
                    if (invalidHeader) {
                        throw new ValidationException("下载线路返回的文件不是 APK，请稍后重试。");
                    }
                    total += count;
                    if (total > MAX_DOWNLOAD_BYTES) throw new ValidationException("下载的安装包超过 32 MB，请重新检查更新。");
                    try { out.write(buffer, 0, count); }
                    catch (IOException e) { throw new IllegalStateException("安装缓存写入失败", e); }
                    install.bytes(total, length);
                }
            }
            if (length >= 0 && total != length) throw new IOException("安装包下载不完整");
            verifyApk(app, temp, install.target, expected);
            req.timeout(1);
            valid = true;
            return temp;
        } finally {
            if (!valid) temp.delete();
        }
    }

    private static long verifyApk(Context app, File apk, String target, UpdateInfo expected) throws Exception {
        if (!isAllowedApkSize(apk.length())) {
            throw new ValidationException("安装包大小异常，请重新下载。");
        }
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (FileInputStream in = new FileInputStream(apk)) {
            int first = in.read();
            int second = in.read();
            if (first != 'P' || second != 'K') throw new ValidationException("安装包格式不正确，请重新下载。");
            if (expected != null && !expected.remoteSha256.isEmpty()) {
                digest.update((byte) first);
                digest.update((byte) second);
                byte[] buffer = new byte[16384];
                int n;
                while ((n = in.read(buffer)) != -1) digest.update(buffer, 0, n);
                if (!expected.remoteSha256.equalsIgnoreCase(hex(digest.digest()))) {
                    throw new ValidationException("安装包 SHA-256 校验失败，请重新检查更新。");
                }
            }
        }
        PackageManager pm = app.getPackageManager();
        int flags = PackageManager.GET_SIGNING_CERTIFICATES;
        PackageInfo archive = pm.getPackageArchiveInfo(apk.getAbsolutePath(), flags);
        if (archive == null || !target.equals(archive.packageName)) {
            throw new ValidationException("安装包无法解析或应用名称不匹配，请重新获取官方安装包。");
        }
        Signature[] archiveSignatures = extractSignatures(archive);
        if (SHIZUKU_PACKAGE.equals(target)) {
            if (archiveSignatures != null) {
                for (Signature certificate : archiveSignatures) {
                    if (certificate != null && SHIZUKU_CERT_SHA256.equals(hex(digest.digest(certificate.toByteArray())))) return archive.getLongVersionCode();
                }
            }
            throw new ValidationException("Shizuku 签名校验失败，请从 Shizuku 官方发布页下载。");
        }

        PackageInfo installed = pm.getPackageInfo(target, flags);
        if (!signaturesOverlap(extractSignatures(installed), archiveSignatures)) {
            throw new ValidationException(installStatusMessage(PackageInstaller.STATUS_FAILURE_CONFLICT));
        }
        long version = archive.getLongVersionCode();
        if (expected == null || version <= installed.getLongVersionCode()
                || (expected.remoteVersionCode > 0 && version != expected.remoteVersionCode)
                || (!expected.remoteVersionName.isEmpty() && !expected.remoteVersionName.equals(archive.versionName))) {
            throw new ValidationException("安装包版本与更新信息不符，请重新检查更新。");
        }
        return version;
    }

    static boolean isAllowedApkSize(long bytes) {
        return bytes >= MIN_DOWNLOAD_BYTES && bytes <= MAX_DOWNLOAD_BYTES;
    }

    private static void commitInstall(Context app, File apk, Installation install) {
        if (!install.current()) return;
        install.progress("下载完成，正在准备系统安装…");
        PackageInstaller installer = app.getPackageManager().getPackageInstaller();
        int sessionId = -1;
        boolean committed = false;
        try {
            PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            params.setAppPackageName(install.target);
            params.setSize(apk.length());
            sessionId = installer.createSession(params);
            try (PackageInstaller.Session session = installer.openSession(sessionId);
                 FileInputStream in = new FileInputStream(apk)) {
                try (OutputStream out = session.openWrite("package.apk", 0, apk.length())) {
                    byte[] buffer = new byte[16384];
                    int n;
                    while ((n = in.read(buffer)) != -1) out.write(buffer, 0, n);
                    session.fsync(out);
                }
                if (!install.current()) return;
                Intent result = new Intent(app, UpdateInstallReceiver.class).setAction(UpdateInstallReceiver.ACTION_INSTALL_RESULT);
                int flags = PendingIntent.FLAG_UPDATE_CURRENT;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) flags |= PendingIntent.FLAG_MUTABLE;
                PendingIntent pi = PendingIntent.getBroadcast(app, sessionId, result, flags);
                synchronized (install) {
                    if (!install.current()) return;
                    install.sessionId = sessionId;
                    INSTALL_SESSIONS.put(sessionId, install);
                    install.committedAt = SystemClock.elapsedRealtime();
                    MAIN.post(() -> {
                        if (install.current()) scheduleSessionCheck(app, install, INSTALL_TIMEOUT_MS);
                    });
                }
                session.commit(pi.getIntentSender());
                committed = true;
                install.progress("已提交安装请求，等待系统确认…");
            }
        } catch (Exception e) {
            DiagLog.log("Install", "提交安装失败 " + e.getMessage());
            String error = e instanceof SecurityException
                    ? installStatusMessage(PackageInstaller.STATUS_FAILURE_BLOCKED) : requestError(e);
            MAIN.post(() -> install.finish(false, error));
        } finally {
            if (!committed && sessionId >= 0) {
                INSTALL_SESSIONS.remove(sessionId, install);
                abandon(installer, sessionId);
            }
        }
    }

    private static void abandon(PackageInstaller installer, int sessionId) {
        try { installer.abandonSession(sessionId); }
        catch (RuntimeException ignored) {}
    }
}
