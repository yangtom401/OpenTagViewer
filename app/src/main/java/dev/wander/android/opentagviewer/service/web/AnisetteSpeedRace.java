package dev.wander.android.opentagviewer.service.web;

import android.util.Log;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import io.reactivex.rxjava3.core.Single;
import io.reactivex.rxjava3.schedulers.Schedulers;

/**
 * Concurrently probes candidate remote Anisette servers and ranks healthy ones
 * (HTTP 200 with valid {@code X-Apple-I-MD} and {@code X-Apple-I-MD-M} headers) by latency.
 */
public final class AnisetteSpeedRace {
    private static final String TAG = AnisetteSpeedRace.class.getSimpleName();
    private static final int PROBE_THREADS = 10;
    private static final int TIMEOUT_MS = 3500;

    private AnisetteSpeedRace() {
    }

    public static final class ServerResult {
        public final String url;
        public final long latencyMs;

        public ServerResult(final String url, final long latencyMs) {
            this.url = url;
            this.latencyMs = latencyMs;
        }
    }

    public static Single<List<ServerResult>> race(final Collection<String> urls) {
        final List<String> candidates = new ArrayList<>(urls);
        return Single.fromCallable(() -> {
            if (candidates.isEmpty()) {
                return new ArrayList<ServerResult>();
            }
            final ExecutorService pool = Executors.newFixedThreadPool(
                    Math.min(PROBE_THREADS, candidates.size()));
            try {
                final List<Callable<ServerResult>> tasks = new ArrayList<>(candidates.size());
                for (final String url : candidates) {
                    tasks.add(() -> probeSingle(url));
                }
                final List<Future<ServerResult>> futures = pool.invokeAll(tasks);
                final List<ServerResult> healthy = new ArrayList<>();
                for (final Future<ServerResult> fut : futures) {
                    try {
                        final ServerResult r = fut.get();
                        if (r != null) {
                            healthy.add(r);
                        }
                    } catch (final Exception ignored) {
                        // Individual probe failed.
                    }
                }
                healthy.sort(Comparator.comparingLong(r -> r.latencyMs));
                return healthy;
            } finally {
                pool.shutdownNow();
            }
        }).subscribeOn(Schedulers.io());
    }

    private static ServerResult probeSingle(final String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return null;
        }
        final String target = rawUrl.endsWith("/") ? rawUrl : (rawUrl + "/");
        final long start = System.currentTimeMillis();
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(target).openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(TIMEOUT_MS);
            conn.setReadTimeout(TIMEOUT_MS);
            conn.setRequestProperty("Accept", "application/json");
            if (conn.getResponseCode() != 200) {
                return null;
            }
            try (InputStream in = conn.getInputStream();
                 ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                final byte[] buf = new byte[2048];
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                }
                final JSONObject json = new JSONObject(new String(out.toByteArray(), StandardCharsets.UTF_8));
                final String md = json.optString("X-Apple-I-MD", "");
                final String mdm = json.optString("X-Apple-I-MD-M", "");
                if (md.isEmpty() || mdm.isEmpty()) {
                    return null;
                }
                final long elapsed = Math.max(1L, System.currentTimeMillis() - start);
                Log.d(TAG, "Anisette race OK: " + rawUrl + " (" + elapsed + " ms)");
                return new ServerResult(rawUrl, elapsed);
            }
        } catch (final Exception e) {
            Log.d(TAG, "Anisette race FAIL: " + rawUrl + " (" + e.getMessage() + ")");
            return null;
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }
}
