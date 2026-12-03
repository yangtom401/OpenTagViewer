package dev.wander.android.opentagviewer.source.nativefindmy;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.zip.GZIPInputStream;

import dev.wander.android.opentagviewer.data.model.BeaconLocationReport;
import dev.wander.android.opentagviewer.python.AccessoryRequest;
import dev.wander.android.opentagviewer.python.FetchResult;
import dev.wander.android.opentagviewer.source.ExternalAccessory;
import dev.wander.android.opentagviewer.util.BeaconLocationReportHasher;

/**
 * Pure-Java 8-way concurrent fetcher and decryptor for OpenHaystack / Macless Haystack
 * ({@code custom_rolling_key_accessory}) beacons.
 *
 * <p>Avoids Chaquopy JNI/GIL serialization on every 250-key refresh by caching derived
 * SECP224R1 lookup keys and 45-second Anisette session snapshots in Java and fanning out
 * HTTPS POST requests in parallel directly to Apple's {@code findmyservice/v2/fetch}.
 */
public final class NativeFindMyFetcher {
    private static final String TAG = NativeFindMyFetcher.class.getSimpleName();
    private static final String FETCH_ENDPOINT = "https://gateway.icloud.com/findmyservice/v2/fetch";
    private static final String ACSN_ENDPOINT = "https://gateway.icloud.com/acsnservice/fetch";
    private static final long SESSION_TTL_MS = TimeUnit.SECONDS.toMillis(45);
    private static final long SEVEN_DAYS_MS = TimeUnit.DAYS.toMillis(7);
    private static final int BATCH_KEYS = 3;
    private static final int CONCURRENCY = 4;
    private static final int CONNECT_TIMEOUT_MS = 10000;
    private static final int READ_TIMEOUT_MS = 15000;
    private static final int MAX_TRANSIENT_RETRIES = 4;

    private static final ExecutorService WORKER_POOL = Executors.newFixedThreadPool(CONCURRENCY);
    private static final ConcurrentHashMap<String, List<KeyEntry>> KEY_INDEX_CACHE =
            new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Boolean> LAST_FETCH_INCOMPLETE =
            new ConcurrentHashMap<>();

    private static volatile SessionSnapshot cachedSession = null;
    private static volatile long cachedSessionAtMs = 0L;

    public interface Transport {
        HttpReply post(String url, String authHeader, Map<String, String> headers, String jsonBody)
                throws IOException;
    }

    public static final class HttpReply {
        public final int statusCode;
        public final String body;

        public HttpReply(final int statusCode, final String body) {
            this.statusCode = statusCode;
            this.body = body;
        }
    }

    public static final class SessionSnapshot {
        public final String dsid;
        public final String token;
        public final Map<String, String> anisetteHeaders;

        public SessionSnapshot(
                final String dsid,
                final String token,
                final Map<String, String> anisetteHeaders) {
            this.dsid = dsid;
            this.token = token;
            this.anisetteHeaders = anisetteHeaders;
        }
    }

    public static final class AuthExpiredException extends RuntimeException {
        public AuthExpiredException(final String message) {
            super(message);
        }
    }

    static final class KeyEntry {
        final String hashedAdvKeyB64;
        final byte[] privateKey28;

        KeyEntry(final String hashedAdvKeyB64, final byte[] privateKey28) {
            this.hashedAdvKeyB64 = hashedAdvKeyB64;
            this.privateKey28 = privateKey28;
        }
    }

    private NativeFindMyFetcher() {
    }

    public static void invalidateSessionCache() {
        cachedSession = null;
        cachedSessionAtMs = 0L;
    }

    public static boolean wasLastFetchIncomplete(final String beaconId) {
        return beaconId != null && Boolean.TRUE.equals(LAST_FETCH_INCOMPLETE.get(beaconId));
    }

    public static SessionSnapshot parseSessionJson(final String jsonStr) {
        if (jsonStr == null || jsonStr.isBlank()) {
            return null;
        }
        try {
            final JSONObject obj = new JSONObject(jsonStr);
            final String dsid = obj.optString("dsid", "");
            final String token = obj.optString("token", "");
            final JSONObject hObj = obj.optJSONObject("headers");
            if (dsid.isEmpty() || token.isEmpty() || hObj == null) {
                return null;
            }
            final Map<String, String> headers = new LinkedHashMap<>();
            final JSONArray names = hObj.names();
            if (names != null) {
                for (int i = 0; i < names.length(); i++) {
                    final String k = names.optString(i, "");
                    if (!k.isEmpty()) {
                        headers.put(k, hObj.optString(k, ""));
                    }
                }
            }
            return new SessionSnapshot(dsid, token, headers);
        } catch (final Exception e) {
            Log.w(TAG, "Failed to parse native session snapshot", e);
            return null;
        }
    }

    public static SessionSnapshot getOrRefreshSession(final Supplier<SessionSnapshot> supplier) {
        final long now = System.currentTimeMillis();
        final SessionSnapshot snap = cachedSession;
        if (snap != null && (now - cachedSessionAtMs) < SESSION_TTL_MS) {
            return snap;
        }
        synchronized (NativeFindMyFetcher.class) {
            final long nowLocked = System.currentTimeMillis();
            if (cachedSession != null && (nowLocked - cachedSessionAtMs) < SESSION_TTL_MS) {
                return cachedSession;
            }
            final SessionSnapshot fresh = supplier.get();
            if (fresh != null) {
                cachedSession = fresh;
                cachedSessionAtMs = nowLocked;
            }
            return fresh;
        }
    }

    public static FetchResult fetchOpenHaystackRequests(
            final List<AccessoryRequest> requests,
            final Supplier<SessionSnapshot> sessionSupplier) {
        final long endTs = (System.currentTimeMillis() / 1000L) * 1000L;
        return fetchOpenHaystackRequests(
                requests, sessionSupplier, endTs - SEVEN_DAYS_MS, endTs, defaultTransport());
    }

    public static FetchResult fetchOpenHaystackRequests(
            final List<AccessoryRequest> requests,
            final Supplier<SessionSnapshot> sessionSupplier,
            final long startTimeUnixMS,
            final long endTimeUnixMS) {
        return fetchOpenHaystackRequests(
                requests, sessionSupplier, startTimeUnixMS, endTimeUnixMS, defaultTransport());
    }

    static FetchResult fetchOpenHaystackRequests(
            final List<AccessoryRequest> requests,
            final Supplier<SessionSnapshot> sessionSupplier,
            final Transport transport) {
        final long endTs = (System.currentTimeMillis() / 1000L) * 1000L;
        return fetchOpenHaystackRequests(
                requests, sessionSupplier, endTs - SEVEN_DAYS_MS, endTs, transport);
    }

    static FetchResult fetchOpenHaystackRequests(
            final List<AccessoryRequest> requests,
            final Supplier<SessionSnapshot> sessionSupplier,
            final long startTimeUnixMS,
            final long endTimeUnixMS,
            final Transport transport) {
        final SessionSnapshot session = getOrRefreshSession(sessionSupplier);
        if (session == null) {
            throw new AuthExpiredException("No native FindMy session snapshot available");
        }

        final String basicAuth = "Basic " + NativeFindMyCrypto.encodeBase64(
                (session.dsid + ":" + session.token).getBytes(StandardCharsets.UTF_8));

        final long nowSecMs = (System.currentTimeMillis() / 1000L) * 1000L;
        final long rawEndTs = endTimeUnixMS > 0L ? Math.min(endTimeUnixMS, nowSecMs) : nowSecMs;
        final long endTs = (rawEndTs / 1000L) * 1000L;
        final long minStartTs = Math.max(0L, endTs - SEVEN_DAYS_MS);
        final long startTs = startTimeUnixMS > 0L
                ? Math.max(minStartTs, (startTimeUnixMS / 1000L) * 1000L)
                : minStartTs;

        final Map<String, List<BeaconLocationReport>> results = new HashMap<>();
        final Map<String, String> updatedAccessoryJson = new HashMap<>();
        final Set<String> emptySet = Collections.emptySet();

        if (startTs >= endTs) {
            for (final AccessoryRequest req : requests) {
                results.put(req.getBeaconId(), Collections.emptyList());
                updatedAccessoryJson.put(req.getBeaconId(), req.getAccessoryJson());
            }
            return new FetchResult(results, updatedAccessoryJson, emptySet, emptySet);
        }

        for (final AccessoryRequest req : requests) {
            final String beaconId = req.getBeaconId();
            final String json = req.getAccessoryJson();
            final List<KeyEntry> keys = keysForAccessory(json);
            if (keys.isEmpty()) {
                results.put(beaconId, Collections.emptyList());
                updatedAccessoryJson.put(beaconId, json);
                continue;
            }

            final Map<String, byte[]> hashToPriv = new HashMap<>(keys.size() * 2);
            final List<String> hashedIds = new ArrayList<>(keys.size());
            for (final KeyEntry entry : keys) {
                hashToPriv.put(entry.hashedAdvKeyB64, entry.privateKey28);
                hashedIds.add(entry.hashedAdvKeyB64);
            }

            try {
                final List<BeaconLocationReport> reports = fetchAllBatchesConcurrent(
                        beaconId, hashedIds, hashToPriv, startTs, endTs, basicAuth, session.anisetteHeaders, transport);
                results.put(beaconId, reports);
                updatedAccessoryJson.put(beaconId, json);
            } catch (final AuthExpiredException authErr) {
                invalidateSessionCache();
                throw authErr;
            }
        }

        return new FetchResult(results, updatedAccessoryJson, emptySet, emptySet);
    }

    private static List<BeaconLocationReport> fetchAllBatchesConcurrent(
            final String beaconId,
            final List<String> hashedIds,
            final Map<String, byte[]> hashToPriv,
            final long startTs,
            final long endTs,
            final String basicAuth,
            final Map<String, String> headers,
            final Transport transport) {
        final List<List<String>> batches = chunk(hashedIds, BATCH_KEYS);
        final List<BatchOutcome> pass = executeBatchesParallel(
                batches, hashToPriv, startTs, endTs, basicAuth, headers, transport);

        final List<BeaconLocationReport> collected = new ArrayList<>();
        final List<List<String>> fallbackSingleBatches = new ArrayList<>();
        int permanentBatchFailures = 0;

        for (int i = 0; i < pass.size(); i++) {
            final BatchOutcome outcome = pass.get(i);
            if (!outcome.failed) {
                collected.addAll(outcome.reports);
            } else if (batches.get(i).size() > 1) {
                for (final String singleId : batches.get(i)) {
                    fallbackSingleBatches.add(Collections.singletonList(singleId));
                }
            } else {
                permanentBatchFailures++;
            }
        }

        if (!fallbackSingleBatches.isEmpty()) {
            final List<BatchOutcome> retriedSingles = executeBatchesParallel(
                    fallbackSingleBatches, hashToPriv, startTs, endTs, basicAuth, headers, transport);
            for (final BatchOutcome out : retriedSingles) {
                if (out.failed) {
                    permanentBatchFailures++;
                } else {
                    collected.addAll(out.reports);
                }
            }
        }

        final Map<String, BeaconLocationReport> deduped = new LinkedHashMap<>();
        for (final BeaconLocationReport r : collected) {
            final String hash = BeaconLocationReportHasher.getSha256HashFor(beaconId, r);
            final BeaconLocationReport existing = deduped.get(hash);
            if (existing == null || r.getHorizontalAccuracy() < existing.getHorizontalAccuracy()) {
                deduped.put(hash, r);
            }
        }

        final List<BeaconLocationReport> sorted = new ArrayList<>(deduped.values());
        sorted.sort(Comparator.comparingLong(BeaconLocationReport::getTimestamp));
        LAST_FETCH_INCOMPLETE.put(beaconId, permanentBatchFailures > 0);
        Log.i(TAG, String.format(
                Locale.US,
                "Native fetcher retrieved %d deduplicated reports across %d keys (%d batches, %d single-key retries, %d failures)",
                sorted.size(),
                hashedIds.size(),
                batches.size(),
                fallbackSingleBatches.size(),
                permanentBatchFailures));
        return sorted;
    }

    private static List<BatchOutcome> executeBatchesParallel(
            final List<List<String>> batches,
            final Map<String, byte[]> hashToPriv,
            final long startTs,
            final long endTs,
            final String basicAuth,
            final Map<String, String> headers,
            final Transport transport) {
        if (batches.size() == 1) {
            try {
                return Collections.singletonList(
                        fetchSingleBatchWithRetry(batches.get(0), hashToPriv, startTs, endTs, basicAuth, headers, transport));
            } catch (final AuthExpiredException e) {
                throw e;
            } catch (final Exception e) {
                throw new RuntimeException("Native batch fetch failed", e);
            }
        }

        final List<Callable<BatchOutcome>> tasks = new ArrayList<>(batches.size());
        for (final List<String> batch : batches) {
            tasks.add(() -> fetchSingleBatchWithRetry(batch, hashToPriv, startTs, endTs, basicAuth, headers, transport));
        }

        final List<BatchOutcome> out = new ArrayList<>(batches.size());
        int failures = 0;
        Exception lastErr = null;
        try {
            final List<Future<BatchOutcome>> futures = WORKER_POOL.invokeAll(tasks);
            for (final Future<BatchOutcome> fut : futures) {
                try {
                    out.add(fut.get());
                } catch (final Exception ex) {
                    final Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
                    if (cause instanceof AuthExpiredException) {
                        throw (AuthExpiredException) cause;
                    }
                    failures++;
                    lastErr = cause instanceof Exception ? (Exception) cause : new RuntimeException(cause);
                    Log.w(TAG, "Batch permanently failed after retries: " + lastErr.getMessage());
                    out.add(BatchOutcome.failedOutcome());
                }
            }
        } catch (final InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted while fetching reports", ie);
        }

        if (failures == batches.size() && lastErr != null) {
            throw new RuntimeException("All native report batches failed", lastErr);
        }
        return out;
    }

    private static BatchOutcome fetchSingleBatchWithRetry(
            final List<String> primaryIds,
            final Map<String, byte[]> hashToPriv,
            final long startTs,
            final long endTs,
            final String basicAuth,
            final Map<String, String> headers,
            final Transport transport) throws Exception {
        final String reqBody = buildRequestBody(primaryIds, startTs, endTs);

        Exception lastErr = null;
        for (int attempt = 0; attempt <= MAX_TRANSIENT_RETRIES; attempt++) {
            if (attempt > 0) {
                Thread.sleep(Math.min(2500L, 450L * attempt));
            }
            try {
                final HttpReply reply = transport.post(FETCH_ENDPOINT, basicAuth, headers, reqBody);
                if (reply.statusCode == 401) {
                    throw new AuthExpiredException("Apple returned HTTP 401 on native fetch");
                }
                if (reply.statusCode == 200) {
                    if (reply.body == null || reply.body.trim().isEmpty()) {
                        lastErr = new IOException("Empty HTTP 200 body from Apple");
                        continue;
                    }
                    return parseBatchReply(reply.body, hashToPriv);
                }
                if (reply.statusCode == 429 || reply.statusCode >= 500) {
                    lastErr = new IOException("Transient Apple HTTP " + reply.statusCode);
                    continue;
                }
                lastErr = new IOException("Apple returned HTTP " + reply.statusCode);
                break;
            } catch (final AuthExpiredException authErr) {
                throw authErr;
            } catch (final InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw ie;
            } catch (final Exception ex) {
                lastErr = ex;
            }
        }

        // Cross-endpoint fallback: query legacy acsnservice/fetch (3-key search) if v2/fetch struggled.
        try {
            final String acsnBody = buildAcsnRequestBody(primaryIds, startTs, endTs);
            final HttpReply acsnReply = transport.post(ACSN_ENDPOINT, basicAuth, headers, acsnBody);
            if (acsnReply.statusCode == 401) {
                throw new AuthExpiredException("Apple returned HTTP 401 on acsnservice fetch");
            }
            if (acsnReply.statusCode == 200 && acsnReply.body != null && !acsnReply.body.trim().isEmpty()) {
                return parseAcsnBatchReply(acsnReply.body, hashToPriv);
            }
        } catch (final AuthExpiredException authErr) {
            throw authErr;
        } catch (final Exception acsnErr) {
            if (lastErr == null) {
                lastErr = acsnErr;
            }
        }

        throw lastErr != null ? lastErr : new IOException("Native batch fetch exhausted retries");
    }

    private static BatchOutcome parseAcsnBatchReply(
            final String body,
            final Map<String, byte[]> hashToPriv) throws Exception {
        final JSONObject resp = new JSONObject(body);
        final JSONArray results = resp.optJSONArray("results");
        if (results == null || results.length() == 0) {
            return new BatchOutcome(Collections.emptyList(), false);
        }
        final List<BeaconLocationReport> reports = new ArrayList<>();
        for (int i = 0; i < results.length(); i++) {
            final JSONObject item = results.optJSONObject(i);
            if (item == null) {
                continue;
            }
            final String id = item.optString("id", "");
            final byte[] priv = hashToPriv.get(id);
            final String payloadB64 = item.optString("payload", "");
            if (priv == null || payloadB64.isEmpty()) {
                continue;
            }
            try {
                final byte[] rawPayload = NativeFindMyCrypto.decodeBase64(payloadB64);
                final NativeFindMyCrypto.DecryptedReport dec =
                        NativeFindMyCrypto.decryptReportPayload(priv, rawPayload);
                reports.add(BeaconLocationReport.builder()
                        .publishedAt(dec.timestampMs)
                        .description("")
                        .timestamp(dec.timestampMs)
                        .confidence(dec.confidence)
                        .latitude(dec.latitude)
                        .longitude(dec.longitude)
                        .horizontalAccuracy(dec.horizontalAccuracy)
                        .status(dec.status)
                        .build());
            } catch (final Exception decryptErr) {
                Log.w(TAG, "Skipping malformed acsn report entry: " + decryptErr.getMessage());
            }
        }
        return new BatchOutcome(reports, false);
    }

    private static String buildAcsnRequestBody(
            final List<String> primaryIds,
            final long startTs,
            final long endTs) throws Exception {
        final JSONObject item = new JSONObject();
        item.put("startDate", startTs);
        item.put("endDate", endTs);
        item.put("ids", new JSONArray(primaryIds));
        final JSONArray search = new JSONArray();
        search.put(item);
        return new JSONObject().put("search", search).toString();
    }

    private static BatchOutcome parseBatchReply(
            final String body,
            final Map<String, byte[]> hashToPriv) throws Exception {
        final JSONObject resp = new JSONObject(body);
        final JSONObject acsn = resp.optJSONObject("acsnLocations");
        if (acsn == null || !"200".equals(acsn.optString("statusCode"))) {
            final String code = acsn != null ? acsn.optString("statusCode") : resp.optString("statusCode");
            throw new IOException("Unexpected Apple acsnLocations statusCode: " + code);
        }

        final JSONArray payloads = acsn.optJSONArray("locationPayload");
        if (payloads == null || payloads.length() == 0) {
            return new BatchOutcome(Collections.emptyList(), false);
        }

        final List<BeaconLocationReport> reports = new ArrayList<>();
        for (int i = 0; i < payloads.length(); i++) {
            final JSONObject keyObj = payloads.optJSONObject(i);
            if (keyObj == null) {
                continue;
            }
            final String id = keyObj.optString("id", "");
            final byte[] priv = hashToPriv.get(id);
            if (priv == null) {
                continue;
            }
            final JSONArray locInfos = keyObj.optJSONArray("locationInfo");
            if (locInfos == null) {
                continue;
            }
            for (int j = 0; j < locInfos.length(); j++) {
                final String payloadB64 = locInfos.optString(j, "");
                if (payloadB64.isEmpty()) {
                    continue;
                }
                try {
                    final byte[] rawPayload = NativeFindMyCrypto.decodeBase64(payloadB64);
                    final NativeFindMyCrypto.DecryptedReport dec =
                            NativeFindMyCrypto.decryptReportPayload(priv, rawPayload);
                    reports.add(BeaconLocationReport.builder()
                            .publishedAt(dec.timestampMs)
                            .description("")
                            .timestamp(dec.timestampMs)
                            .confidence(dec.confidence)
                            .latitude(dec.latitude)
                            .longitude(dec.longitude)
                            .horizontalAccuracy(dec.horizontalAccuracy)
                            .status(dec.status)
                            .build());
                } catch (final Exception decryptErr) {
                    Log.w(TAG, "Skipping malformed/undecryptable report entry: " + decryptErr.getMessage());
                }
            }
        }
        return new BatchOutcome(reports, false);
    }

    private static String buildRequestBody(
            final List<String> primaryIds,
            final long startTs,
            final long endTs) throws Exception {
        final JSONObject clientCtx = new JSONObject();
        clientCtx.put("clientBundleIdentifier", "com.apple.icloud.searchpartyuseragent");
        clientCtx.put("policy", "foregroundClient");

        final JSONObject fetchItem = new JSONObject();
        fetchItem.put("ownedDeviceIds", new JSONArray());
        fetchItem.put("keyType", 1);
        fetchItem.put("startDate", startTs);
        fetchItem.put("startDateSecondary", startTs);
        fetchItem.put("endDate", endTs);
        fetchItem.put("primaryIds", new JSONArray(primaryIds));
        fetchItem.put("secondaryIds", new JSONArray());

        final JSONArray fetchArr = new JSONArray();
        fetchArr.put(fetchItem);

        final JSONObject root = new JSONObject();
        root.put("clientContext", clientCtx);
        root.put("fetch", fetchArr);
        return root.toString();
    }

    static List<KeyEntry> keysForAccessory(final String accessoryJson) {
        if (!ExternalAccessory.isOpenHaystack(accessoryJson)) {
            return Collections.emptyList();
        }
        final String cacheKey = sha256Hex(accessoryJson);
        final List<KeyEntry> cached = KEY_INDEX_CACHE.get(cacheKey);
        if (cached != null) {
            return cached;
        }
        try {
            final JSONObject obj = new JSONObject(accessoryJson);
            final JSONArray arr = obj.optJSONArray("private_keys");
            if (arr == null || arr.length() == 0) {
                return Collections.emptyList();
            }
            final List<KeyEntry> list = new ArrayList<>(arr.length());
            final Set<String> seenHashes = new HashSet<>(arr.length() * 2);
            for (int i = 0; i < arr.length(); i++) {
                final String hex = arr.optString(i, "").trim();
                if (hex.length() != 56) {
                    continue;
                }
                final byte[] priv = NativeFindMyCrypto.hexToBytes(hex);
                final String hashedAdv = NativeFindMyCrypto.deriveHashedAdvKeyB64(priv);
                if (seenHashes.add(hashedAdv)) {
                    list.add(new KeyEntry(hashedAdv, priv));
                }
            }
            if (KEY_INDEX_CACHE.size() > 64) {
                KEY_INDEX_CACHE.clear();
            }
            KEY_INDEX_CACHE.put(cacheKey, list);
            return list;
        } catch (final Exception e) {
            Log.w(TAG, "Failed to build key index for accessory", e);
            return Collections.emptyList();
        }
    }

    private static List<List<String>> chunk(final List<String> items, final int size) {
        final List<List<String>> out = new ArrayList<>((items.size() + size - 1) / size);
        for (int i = 0; i < items.size(); i += size) {
            out.add(items.subList(i, Math.min(items.size(), i + size)));
        }
        return out;
    }

    private static String sha256Hex(final String text) {
        try {
            final byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8));
            final StringBuilder sb = new StringBuilder(digest.length * 2);
            for (final byte b : digest) {
                sb.append(String.format(Locale.US, "%02x", b));
            }
            return sb.toString();
        } catch (final Exception e) {
            return String.valueOf(text.hashCode());
        }
    }

    private static Transport defaultTransport() {
        return (urlStr, authHeader, headers, jsonBody) -> {
            final HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
            try {
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
                conn.setReadTimeout(READ_TIMEOUT_MS);
                conn.setRequestProperty("Authorization", authHeader);
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                conn.setRequestProperty("Accept", "application/json");
                conn.setRequestProperty("Accept-Encoding", "gzip");
                conn.setRequestProperty("Connection", "keep-alive");
                if (headers != null) {
                    for (final Map.Entry<String, String> entry : headers.entrySet()) {
                        conn.setRequestProperty(entry.getKey(), entry.getValue());
                    }
                }
                final byte[] payload = jsonBody.getBytes(StandardCharsets.UTF_8);
                conn.setFixedLengthStreamingMode(payload.length);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(payload);
                }
                final int code = conn.getResponseCode();
                final InputStream rawIn = code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream();
                if (rawIn == null) {
                    return new HttpReply(code, "");
                }
                final String encoding = conn.getContentEncoding();
                final InputStream in = "gzip".equalsIgnoreCase(encoding)
                        ? new GZIPInputStream(rawIn)
                        : rawIn;
                try (InputStream stream = in;
                     ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                    final byte[] buf = new byte[8192];
                    int n;
                    while ((n = stream.read(buf)) != -1) {
                        out.write(buf, 0, n);
                    }
                    return new HttpReply(code, new String(out.toByteArray(), StandardCharsets.UTF_8));
                }
            } catch (final IOException ioe) {
                conn.disconnect();
                throw ioe;
            }
        };
    }

    private static final class BatchOutcome {
        final List<BeaconLocationReport> reports;
        final boolean failed;

        BatchOutcome(final List<BeaconLocationReport> reports, final boolean failed) {
            this.reports = reports;
            this.failed = failed;
        }

        static BatchOutcome failedOutcome() {
            return new BatchOutcome(Collections.emptyList(), true);
        }
    }
}
