package com.mirearpet;

import android.content.SharedPreferences;
import android.os.SystemClock;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

final class UpdateTransport {
    private static final int CONNECT_MS = 2500;
    private static final int READ_MS = 6000;
    private static final int DEADLINE_MS = 12000;
    private static final int HEDGE_MS = 1200;
    private static final int DOWNLOAD_MS = 60000;
    private static final int CDN_FALLBACK_MS = 2500;
    private static final String[] MIRRORS = {
            "https://ghfast.top/", "https://gh-proxy.com/", "https://ghproxy.net/",
            "https://mirror.ghproxy.com/", ""
    };
    private static final ExecutorService IO = Executors.newCachedThreadPool(r -> daemon(r, "UpdateHttp"));
    private static final ScheduledExecutorService DEADLINES = Executors.newSingleThreadScheduledExecutor(r -> daemon(r, "UpdateDeadline"));

    private static Thread daemon(Runnable task, String name) {
        Thread thread = new Thread(task, name);
        thread.setDaemon(true);
        return thread;
    }

    interface Reader<T> {
        T read(Request request, InputStream in, long length) throws Exception;
    }

    private static final class Source {
        final String url;
        final String prefix;
        final String id;

        Source(String url, String prefix, String id) {
            this.url = url;
            this.prefix = prefix;
            this.id = id;
        }
    }

    static boolean isGitHubUrl(URL url) {
        if (!"https".equals(url.getProtocol())) return false;
        String host = url.getHost().toLowerCase(java.util.Locale.ROOT);
        return host.equals("github.com") || host.endsWith(".githubusercontent.com");
    }

    static final class Request {
        private final Source source;
        private volatile long deadline;
        private volatile HttpURLConnection connection;
        private volatile boolean cancelled;

        Request(Source source, long deadline) {
            this.source = source;
            this.deadline = deadline;
        }

        int timeout(int limit) throws IOException {
            if (cancelled) throw new IOException("请求已结束");
            long left = deadline - SystemClock.elapsedRealtime();
            if (left <= 0) throw new SocketTimeoutException();
            return (int) Math.min(limit, left);
        }

        int read(InputStream in, byte[] buffer) throws IOException {
            connection.setReadTimeout(timeout(READ_MS));
            int count = in.read(buffer);
            timeout(READ_MS);
            return count;
        }

        void cancel() {
            cancelled = true;
            HttpURLConnection current = connection;
            if (current != null) IO.execute(current::disconnect);
        }

        Request open(boolean metadata, String version) throws Exception {
            URL url = new URL(source.url);
            boolean requireHttps = "https".equals(url.getProtocol());
            for (int redirects = 0; redirects <= 5; redirects++) {
                if (!"https".equals(url.getProtocol())
                        && (requireHttps || !"http".equals(url.getProtocol()))) {
                    throw new IOException("下载地址协议无效");
                }
                HttpURLConnection conn = (HttpURLConnection) url.openConnection();
                connection = conn;
                boolean connected = false;
                try {
                    conn.setInstanceFollowRedirects(false);
                    conn.setConnectTimeout(timeout(CONNECT_MS));
                    conn.setReadTimeout(timeout(READ_MS));
                    conn.setRequestProperty("Accept", metadata ? "application/json, */*" : "*/*");
                    conn.setRequestProperty("Accept-Encoding", "identity");
                    conn.setRequestProperty("User-Agent", "MiRearPet/" + version);
                    int status = conn.getResponseCode();
                    timeout(READ_MS);
                    if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                        String location = conn.getHeaderField("Location");
                        if (location == null || location.isEmpty()) throw new IOException("重定向地址为空");
                        url = new URL(url, location);
                        if (!source.prefix.isEmpty() && isGitHubUrl(url)
                                && !url.toString().startsWith(source.prefix)) {
                            url = new URL(source.prefix + url);
                        }
                        continue;
                    }
                    if (status != 200) throw new IOException("HTTP " + status);
                    if (!metadata) {
                        String type = conn.getContentType();
                        if (type != null) {
                            String mime = type.split(";", 2)[0].trim().toLowerCase(java.util.Locale.ROOT);
                            if (mime.startsWith("text/") || mime.equals("application/json") || mime.endsWith("+json")) {
                                throw new AppUpdater.ValidationException("下载线路返回的文件不是 APK，请稍后重试。");
                            }
                        }
                        long length = conn.getContentLengthLong();
                        if (length >= 0 && !AppUpdater.isAllowedApkSize(length)) {
                            throw new AppUpdater.ValidationException("服务器返回的安装包大小异常，请重新检查更新。");
                        }
                    }
                    connected = true;
                    return this;
                } finally {
                    if (!connected) {
                        connection = null;
                        conn.disconnect();
                    }
                }
            }
            throw new IOException("重定向次数过多，请重试");
        }

        <T> T consume(Reader<T> reader) throws Exception {
            HttpURLConnection conn = connection;
            conn.setReadTimeout(timeout(READ_MS));
            try (InputStream in = conn.getInputStream()) {
                return reader.read(this, in, conn.getContentLengthLong());
            }
        }
    }

    private static final class Attempt<T> {
        final Request request;
        private final Consumer<T> discard;
        private T result;
        private boolean closed;
        private boolean completed;
        private boolean transferred;
        volatile Exception error;

        Attempt(Source source, long deadline, Consumer<T> discard) {
            request = new Request(source, deadline);
            this.discard = discard;
        }

        synchronized boolean complete(T value, Exception failure) {
            if (completed || closed) {
                if (value != null) discard.accept(value);
                return false;
            }
            completed = true;
            result = value;
            error = failure;
            return true;
        }

        synchronized T take() {
            T value = result;
            result = null;
            transferred = value == request;
            return value;
        }

        synchronized void close() {
            if (closed) return;
            closed = true;
            if (!transferred) request.cancel();
            if (result != null) discard.accept(result);
            result = null;
        }

        ScheduledFuture<?> deadline;
    }

    static <T> T fetch(String url, boolean metadata, String version, Reader<T> reader, Consumer<T> discard) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + DEADLINE_MS;
        Source source = new Source(url, "", "");
        if (!metadata) {
            Request request = raceSources(java.util.Collections.singletonList(source), null, false, version,
                    Request::open, Request::cancel, deadline);
            return download(request, reader, discard);
        }
        return raceSources(java.util.Collections.singletonList(source), null, true, version,
                (request, json, v) -> request.open(json, v).consume(reader), discard, deadline);
    }

    static <T> T race(SharedPreferences prefs, String url, String cdn, boolean metadata,
                      String version, Reader<T> reader, Consumer<T> discard) throws Exception {
        long raceDeadline = SystemClock.elapsedRealtime() + DEADLINE_MS;
        String key = metadata ? "metadata_source" : "apk_source";
        List<Source> sources = new ArrayList<>();
        for (String prefix : MIRRORS) sources.add(new Source(prefix + url, prefix, prefix));
        String remembered = prefs.getString(key, metadata ? "" : MIRRORS[0]);
        for (int i = 0; i < sources.size(); i++) {
            if (sources.get(i).id.equals(remembered)) {
                sources.add(0, sources.remove(i));
                break;
            }
        }
        if (!metadata) {
            Exception failure = null;
            while (!sources.isEmpty()) {
                Request winner;
                try {
                    winner = raceSources(sources, null, false, version, Request::open, Request::cancel, raceDeadline);
                } catch (Exception e) {
                    if (e instanceof InterruptedException || failure == null || e instanceof AppUpdater.ValidationException) throw e;
                    throw failure;
                }
                try {
                    T result = download(winner, reader, discard);
                    prefs.edit().putString(key, winner.source.id).apply();
                    return result;
                } catch (InterruptedException e) {
                    throw e;
                } catch (Exception e) {
                    failure = e;
                    sources.remove(winner.source);
                    if (winner.source.id.equals(prefs.getString(key, null))) prefs.edit().remove(key).apply();
                    DiagLog.log("Update", "APK 来源 " + winner.source.id + " 下载或校验失败 " + e.getMessage());
                    raceDeadline = SystemClock.elapsedRealtime() + DEADLINE_MS;
                }
            }
            throw failure;
        }
        Source fallback = cdn == null ? null : new Source(cdn, "", "jsdelivr");
        return raceSources(sources, fallback, true, version, (request, json, v) -> {
            T result = request.open(json, v).consume(reader);
            request.timeout(1);
            return result;
        }, discard, raceDeadline, id -> prefs.edit().putString(key, id).apply());
    }

    private interface Operation<T> {
        T execute(Request request, boolean metadata, String version) throws Exception;
    }

    private static <T> T raceSources(List<Source> sources, Source fallback, boolean metadata, String version,
                                     Operation<T> operation, Consumer<T> discard, long deadline) throws Exception {
        return raceSources(sources, fallback, metadata, version, operation, discard, deadline, ignored -> {});
    }

    private static <T> T raceSources(List<Source> sources, Source fallback, boolean metadata, String version,
                                     Operation<T> operation, Consumer<T> discard, long deadline,
                                     Consumer<String> remember) throws Exception {
        BlockingQueue<Attempt<T>> finished = new LinkedBlockingQueue<>();
        List<Attempt<T>> attempts = new ArrayList<>();
        Exception failure = new SocketTimeoutException();
        int remainingSources = sources.size();
        long primaryDeadline = fallback == null ? deadline : deadline - CDN_FALLBACK_MS;
        try {
            attempts.add(start(sources.get(0), primaryDeadline, metadata, version, operation, discard, finished));
            Attempt<T> ready = poll(finished, Math.min(primaryDeadline, SystemClock.elapsedRealtime() + HEDGE_MS));
            if (ready != null) {
                T value = ready.take();
                if (value != null) {
                    remember.accept(ready.request.source.id);
                    return value;
                }
                failure = ready.error;
                remainingSources--;
            }
            for (int i = 1; i < sources.size(); i++) {
                attempts.add(start(sources.get(i), primaryDeadline, metadata, version, operation, discard, finished));
            }
            while (remainingSources-- > 0) {
                ready = poll(finished, primaryDeadline);
                if (ready == null) break;
                T value = ready.take();
                if (value != null) {
                    remember.accept(ready.request.source.id);
                    return value;
                }
                if (!(failure instanceof AppUpdater.ValidationException)) failure = ready.error;
            }
        } finally {
            closeAttempts(attempts);
        }
        if (fallback == null || SystemClock.elapsedRealtime() >= deadline) throw failure;
        Attempt<T> attempt = start(fallback, deadline, metadata, version, operation, discard, finished);
        try {
            while (true) {
                Attempt<T> ready = poll(finished, deadline);
                if (ready == null) throw failure;
                if (ready != attempt) continue;
                T value = ready.take();
                if (value != null) return value;
                throw ready.error;
            }
        } finally {
            attempt.deadline.cancel(false);
            attempt.close();
        }
    }

    private static <T> Attempt<T> poll(BlockingQueue<Attempt<T>> finished, long deadline) throws InterruptedException {
        long left = deadline - SystemClock.elapsedRealtime();
        return left <= 0 ? finished.poll() : finished.poll(left, TimeUnit.MILLISECONDS);
    }

    private static <T> void closeAttempts(List<Attempt<T>> attempts) {
        for (Attempt<T> attempt : attempts) {
            attempt.deadline.cancel(false);
            attempt.close();
        }
    }

    private static <T> T download(Request winner, Reader<T> reader, Consumer<T> discard) throws Exception {
        winner.deadline = SystemClock.elapsedRealtime() + DOWNLOAD_MS;
        ScheduledFuture<?> stop = DEADLINES.schedule(winner::cancel, DOWNLOAD_MS, TimeUnit.MILLISECONDS);
        T result = null;
        try {
            result = winner.consume(reader);
            winner.timeout(1);
            return result;
        } catch (Exception e) {
            if (result != null) discard.accept(result);
            throw e;
        } finally {
            stop.cancel(false);
            winner.cancel();
        }
    }

    private static <T> Attempt<T> start(Source source, long deadline, boolean metadata, String version,
                                        Operation<T> operation, Consumer<T> discard,
                                        BlockingQueue<Attempt<T>> finished) {
        Attempt<T> attempt = new Attempt<>(source, deadline, discard);
        attempt.deadline = DEADLINES.schedule(() -> {
            if (attempt.complete(null, new SocketTimeoutException())) {
                attempt.request.cancel();
                finished.offer(attempt);
            }
        }, Math.max(0, deadline - SystemClock.elapsedRealtime()), TimeUnit.MILLISECONDS);
        IO.execute(() -> {
            T value = null;
            Exception failure = new IOException("请求未完成");
            try {
                value = operation.execute(attempt.request, metadata, version);
            } catch (Exception e) {
                failure = e;
                DiagLog.log("Update", "来源 " + source.id + " 请求失败 " + e.getMessage());
            } finally {
                if (attempt.complete(value, failure)) {
                    attempt.deadline.cancel(false);
                    finished.offer(attempt);
                }
            }
        });
        return attempt;
    }
}
