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
    private static final String[] MIRRORS = {
            "https://ghfast.top/", "https://gh-proxy.com/", "https://ghproxy.net/",
            "https://mirror.ghproxy.com/", ""
    };
    private static final ExecutorService IO = Executors.newCachedThreadPool();
    private static final ScheduledExecutorService DEADLINES = Executors.newSingleThreadScheduledExecutor();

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
        String host = url.getHost();
        return "github.com".equalsIgnoreCase(host)
                || "objects.githubusercontent.com".equalsIgnoreCase(host)
                || "release-assets.githubusercontent.com".equalsIgnoreCase(host)
                || "raw.githubusercontent.com".equalsIgnoreCase(host);
    }

    static final class Request {
        private final Source source;
        private final long deadline = SystemClock.elapsedRealtime() + DEADLINE_MS;
        private volatile HttpURLConnection connection;
        private volatile boolean cancelled;
        volatile boolean responding;

        Request(Source source) {
            this.source = source;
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

        <T> T fetch(boolean metadata, String version, Reader<T> reader) throws Exception {
            URL url = new URL(source.url);
            boolean requireHttps = "https".equals(url.getProtocol());
            for (int redirects = 0; redirects <= 5; redirects++) {
                if (!"https".equals(url.getProtocol())
                        && (requireHttps || !"http".equals(url.getProtocol()))) {
                    throw new IOException("下载地址协议无效");
                }
                HttpURLConnection conn = (HttpURLConnection) url.openConnection();
                connection = conn;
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
                    try (InputStream in = conn.getInputStream()) {
                        return reader.read(this, in, conn.getContentLengthLong());
                    }
                } finally {
                    connection = null;
                    conn.disconnect();
                }
            }
            throw new IOException("重定向次数过多，请重试");
        }
    }

    private static final class Attempt<T> {
        final Request request;
        private final Consumer<T> discard;
        private T result;
        private boolean closed;
        private boolean completed;
        volatile Exception error;

        Attempt(Source source, Consumer<T> discard) {
            request = new Request(source);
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
            return value;
        }

        synchronized void close() {
            if (closed) return;
            closed = true;
            request.cancel();
            if (result != null) discard.accept(result);
            result = null;
        }

        ScheduledFuture<?> deadline;
    }

    static <T> T fetch(String url, boolean metadata, String version, Reader<T> reader, Consumer<T> discard) throws Exception {
        BlockingQueue<Attempt<T>> finished = new LinkedBlockingQueue<>();
        Attempt<T> attempt = start(new Source(url, "", ""), metadata, version, reader, discard, finished);
        try {
            if (finished.poll(DEADLINE_MS, TimeUnit.MILLISECONDS) == null) throw new SocketTimeoutException();
            T result = attempt.take();
            if (result != null) return result;
            throw attempt.error;
        } finally {
            attempt.deadline.cancel(false);
            attempt.close();
        }
    }

    static <T> T race(SharedPreferences prefs, String url, String cdn, boolean metadata,
                      String version, Reader<T> reader, Consumer<T> discard) throws Exception {
        String key = metadata ? "metadata_source" : "apk_source";
        List<Source> sources = new ArrayList<>();
        if (cdn != null) sources.add(new Source(cdn, "", "jsdelivr"));
        for (String prefix : MIRRORS) sources.add(new Source(prefix + url, prefix, prefix));
        String remembered = prefs.getString(key, metadata ? "jsdelivr" : MIRRORS[0]);
        for (int i = 0; i < sources.size(); i++) {
            if (sources.get(i).id.equals(remembered)) {
                sources.add(0, sources.remove(i));
                break;
            }
        }
        // Include direct in the first wave even when the remembered source is a mirror.
        for (int i = 1; i < sources.size(); i++) {
            if (sources.get(i).id.isEmpty()) {
                sources.add(1, sources.remove(i));
                break;
            }
        }
        BlockingQueue<Attempt<T>> finished = new LinkedBlockingQueue<>();
        List<Attempt<T>> attempts = new ArrayList<>();
        Exception last = new SocketTimeoutException();
        Exception invalid = null;
        int completed = 0;
        try {
            Attempt<T> first = start(sources.get(0), metadata, version, reader, discard, finished);
            attempts.add(first);
            Attempt<T> done = finished.poll(HEDGE_MS, TimeUnit.MILLISECONDS);
            if (done == null && first.request.responding) {
                done = finished.poll(DEADLINE_MS - HEDGE_MS, TimeUnit.MILLISECONDS);
            }
            while (true) {
                if (done != null) {
                    completed++;
                    T result = done.take();
                    if (result != null) {
                        prefs.edit().putString(key, done.request.source.id).apply();
                        return result;
                    }
                    if (done.error != null) {
                        last = done.error;
                        if (done.error instanceof AppUpdater.ValidationException) invalid = done.error;
                    }
                }
                int limit = attempts.size() == 1 ? Math.min(5, sources.size())
                        : completed >= attempts.size() ? sources.size() : attempts.size();
                while (attempts.size() < limit) {
                    attempts.add(start(sources.get(attempts.size()), metadata, version, reader, discard, finished));
                }
                if (completed >= sources.size()) throw invalid != null ? invalid : last;
                done = finished.poll(DEADLINE_MS + 100L, TimeUnit.MILLISECONDS);
                if (done == null) throw invalid != null ? invalid : last;
            }
        } finally {
            for (Attempt<T> attempt : attempts) {
                attempt.deadline.cancel(false);
                attempt.close();
            }
        }
    }

    private static <T> Attempt<T> start(Source source, boolean metadata, String version,
                                        Reader<T> reader, Consumer<T> discard,
                                        BlockingQueue<Attempt<T>> finished) {
        Attempt<T> attempt = new Attempt<>(source, discard);
        attempt.deadline = DEADLINES.schedule(() -> {
            if (attempt.complete(null, new SocketTimeoutException())) {
                attempt.request.cancel();
                finished.offer(attempt);
            }
        }, DEADLINE_MS, TimeUnit.MILLISECONDS);
        IO.execute(() -> {
            T value = null;
            Exception failure = null;
            try {
                value = attempt.request.fetch(metadata, version, reader);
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
