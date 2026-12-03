package dev.wander.android.opentagviewer.source.nativefindmy;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import dev.wander.android.opentagviewer.data.model.BeaconLocationReport;
import dev.wander.android.opentagviewer.python.AccessoryRequest;
import dev.wander.android.opentagviewer.python.FetchResult;
import dev.wander.android.opentagviewer.source.ExternalAccessory;

public class NativeFindMyFetcherTest {

    @Before
    public void resetSession() {
        NativeFindMyFetcher.invalidateSessionCache();
    }

    @Test
    public void queriesInThreeKeyBatchesWithRetriesFallbackAndCustomWindow() throws Exception {
        final List<String> privHex = new ArrayList<>();
        final List<byte[]> privBytes = new ArrayList<>();
        final List<String> hashedKeys = new ArrayList<>();
        for (int i = 1; i <= 30; i++) {
            final byte[] priv = new byte[28];
            Arrays.fill(priv, (byte) i);
            privBytes.add(priv);
            privHex.add(bytesToHex(priv));
            hashedKeys.add(NativeFindMyCrypto.deriveHashedAdvKeyB64(priv));
        }
        final String accJson = ExternalAccessory.newOpenHaystack("openhaystack-test", "TestTag", privHex);
        final AccessoryRequest req = new AccessoryRequest("openhaystack-test", accJson);

        final AtomicInteger maxBatchSizeSeen = new AtomicInteger();
        final AtomicInteger singleKeyFallbackCalls = new AtomicInteger();
        final AtomicInteger acsnFallbackCalls = new AtomicInteger();
        final AtomicInteger firstBatchFailuresRemaining = new AtomicInteger(6);

        final long now = (System.currentTimeMillis() / 1000L) * 1000L;
        final long startMs = now - 3 * 3600_000L;
        final long endMs = now;

        final NativeFindMyFetcher.Transport fakeTransport = (url, auth, headers, jsonBody) -> {
            try {
                final JSONObject reqJson = new JSONObject(jsonBody);
                final boolean isAcsn = url.contains("acsnservice");
                final JSONObject fetchItem = isAcsn
                        ? reqJson.getJSONArray("search").getJSONObject(0)
                        : reqJson.getJSONArray("fetch").getJSONObject(0);
                assertEquals(startMs, fetchItem.getLong("startDate"));
                assertEquals(endMs, fetchItem.getLong("endDate"));

                final JSONArray primaryIds = fetchItem.getJSONArray(isAcsn ? "ids" : "primaryIds");
                maxBatchSizeSeen.updateAndGet(prev -> Math.max(prev, primaryIds.length()));

                // Force the 3-key batch containing key 0 through v2/fetch retries + acsn fallback into 1-key mode.
                if (primaryIds.length() > 1
                        && hashedKeys.get(0).equals(primaryIds.getString(0))
                        && firstBatchFailuresRemaining.getAndDecrement() > 0) {
                    if (isAcsn) {
                        acsnFallbackCalls.incrementAndGet();
                    }
                    return new NativeFindMyFetcher.HttpReply(503, "");
                }

                // Force batch containing key 3 to use acsnservice/fetch fallback on first acsn call.
                if (primaryIds.length() > 1
                        && hashedKeys.get(3).equals(primaryIds.getString(0))
                        && !isAcsn) {
                    return new NativeFindMyFetcher.HttpReply(500, "");
                }

                if (primaryIds.length() == 1) {
                    singleKeyFallbackCalls.incrementAndGet();
                }

                final JSONArray payloadArray = new JSONArray();
                for (int i = 0; i < primaryIds.length(); i++) {
                    final String id = primaryIds.getString(i);
                    final int keyIdx = hashedKeys.indexOf(id);
                    if ((keyIdx >= 0 && keyIdx < 12) || keyIdx == 25) {
                        if (isAcsn) {
                            payloadArray.put(new JSONObject()
                                    .put("id", id)
                                    .put("payload", encryptDummyPayload(privBytes.get(keyIdx), 750000000 + keyIdx * 60)));
                        } else {
                            payloadArray.put(makePayloadEntry(
                                    id, privBytes.get(keyIdx), 750000000 + keyIdx * 60));
                        }
                    }
                }

                if (isAcsn) {
                    acsnFallbackCalls.incrementAndGet();
                    return new NativeFindMyFetcher.HttpReply(200, new JSONObject().put("results", payloadArray).toString());
                }
                final JSONObject acsn = new JSONObject()
                        .put("statusCode", "200")
                        .put("locationPayload", payloadArray);
                return new NativeFindMyFetcher.HttpReply(200, new JSONObject().put("acsnLocations", acsn).toString());
            } catch (final Exception e) {
                throw new IOException(e);
            }
        };

        final NativeFindMyFetcher.SessionSnapshot snap = new NativeFindMyFetcher.SessionSnapshot(
                "12345", "tok-abc", Collections.singletonMap("X-Apple-I-MD", "hdr"));

        final FetchResult result = NativeFindMyFetcher.fetchOpenHaystackRequests(
                Collections.singletonList(req),
                () -> snap,
                startMs,
                endMs,
                fakeTransport);

        final List<BeaconLocationReport> reports = result.getReports().get("openhaystack-test");
        assertEquals(13, reports.size());
        assertEquals(3, maxBatchSizeSeen.get());
        assertTrue("acsnservice/fetch fallback must be exercised", acsnFallbackCalls.get() >= 2);
        assertTrue("Failed 3-key batch must fall back to 1-key queries", singleKeyFallbackCalls.get() >= 3);
        assertTrue(!NativeFindMyFetcher.wasLastFetchIncomplete("openhaystack-test"));
        assertEquals(22.52, reports.get(0).getLatitude(), 1e-6);
    }

    @Test(expected = NativeFindMyFetcher.AuthExpiredException.class)
    public void invalidatesCacheAndThrowsOn401() {
        final byte[] priv = new byte[28];
        Arrays.fill(priv, (byte) 0x05);
        final String accJson = ExternalAccessory.newOpenHaystack(
                "openhaystack-401", "Tag", Collections.singletonList(bytesToHex(priv)));
        final AccessoryRequest req = new AccessoryRequest("openhaystack-401", accJson);

        final NativeFindMyFetcher.SessionSnapshot snap = new NativeFindMyFetcher.SessionSnapshot(
                "12345", "expired", Collections.singletonMap("X-Apple-I-MD", "hdr"));

        NativeFindMyFetcher.fetchOpenHaystackRequests(
                Collections.singletonList(req),
                () -> snap,
                (url, auth, headers, body) -> new NativeFindMyFetcher.HttpReply(401, ""));
    }

    private static JSONObject makePayloadEntry(
            final String hashedAdvB64,
            final byte[] priv,
            final int cocoaSec) throws Exception {
        final String payloadB64 = encryptDummyPayload(priv, cocoaSec);
        return new JSONObject()
                .put("id", hashedAdvB64)
                .put("locationInfo", new JSONArray().put(payloadB64));
    }

    private static String encryptDummyPayload(final byte[] priv, final int cocoaSec) throws Exception {
        final BigInteger p = new BigInteger(
                "FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFF000000000000000000000001", 16);
        final BigInteger a = p.subtract(BigInteger.valueOf(3));
        final BigInteger gx = new BigInteger(
                "B70E0CBD6BB4BF7F321390B94A03C1D356C21122343280D6115C1D21", 16);
        final BigInteger gy = new BigInteger(
                "BD376388B5F723FB4C22DFE6CD4375A05A07476444D5819985007E34", 16);

        final BigInteger kEph = BigInteger.valueOf(17);
        final BigInteger[] accPub = mul(new BigInteger(1, priv), gx, gy, p, a);
        final BigInteger[] ephPub = mul(kEph, gx, gy, p, a);
        final BigInteger[] shared = mul(kEph, accPub[0], accPub[1], p, a);

        final byte[] ephKey = new byte[57];
        ephKey[0] = 0x04;
        System.arraycopy(to28(ephPub[0]), 0, ephKey, 1, 28);
        System.arraycopy(to28(ephPub[1]), 0, ephKey, 29, 28);

        final byte[] sharedX = to28(shared[0]);
        final byte[] kdf = new byte[sharedX.length + 4 + ephKey.length];
        System.arraycopy(sharedX, 0, kdf, 0, sharedX.length);
        kdf[sharedX.length + 3] = 0x01;
        System.arraycopy(ephKey, 0, kdf, sharedX.length + 4, ephKey.length);
        final byte[] sym = MessageDigest.getInstance("SHA-256").digest(kdf);

        final byte[] plain = ByteBuffer.allocate(10).order(ByteOrder.BIG_ENDIAN)
                .putInt(225200000)
                .putInt(1133800000)
                .put((byte) 15)
                .put((byte) 0x10)
                .array();
        final Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE,
                new SecretKeySpec(Arrays.copyOfRange(sym, 0, 16), "AES"),
                new GCMParameterSpec(128, Arrays.copyOfRange(sym, 16, 32)));
        final byte[] ct = cipher.doFinal(plain);

        final byte[] payload = new byte[88];
        ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN).putInt(cocoaSec);
        payload[4] = 1;
        System.arraycopy(ephKey, 0, payload, 5, 57);
        System.arraycopy(ct, 0, payload, 62, 26);
        return NativeFindMyCrypto.encodeBase64(payload);
    }

    private static byte[] to28(final BigInteger v) {
        final byte[] raw = v.toByteArray();
        final byte[] out = new byte[28];
        if (raw.length >= 28) {
            System.arraycopy(raw, raw.length - 28, out, 0, 28);
        } else {
            System.arraycopy(raw, 0, out, 28 - raw.length, raw.length);
        }
        return out;
    }

    private static BigInteger[] mul(
            final BigInteger k,
            final BigInteger gx,
            final BigInteger gy,
            final BigInteger p,
            final BigInteger a) {
        BigInteger[] res = null;
        BigInteger[] q = new BigInteger[]{gx, gy};
        for (int i = 0; i < k.bitLength(); i++) {
            if (k.testBit(i)) {
                res = add(res, q, p, a);
            }
            q = dbl(q, p, a);
        }
        return res;
    }

    private static BigInteger[] add(
            final BigInteger[] p1,
            final BigInteger[] p2,
            final BigInteger p,
            final BigInteger a) {
        if (p1 == null) return p2;
        if (p2 == null) return p1;
        if (p1[0].equals(p2[0])) {
            return p1[1].add(p2[1]).mod(p).signum() == 0 ? null : dbl(p1, p, a);
        }
        final BigInteger m = p2[1].subtract(p1[1]).mod(p)
                .multiply(p2[0].subtract(p1[0]).mod(p).modInverse(p)).mod(p);
        final BigInteger x3 = m.multiply(m).subtract(p1[0]).subtract(p2[0]).mod(p);
        final BigInteger y3 = m.multiply(p1[0].subtract(x3)).subtract(p1[1]).mod(p);
        return new BigInteger[]{x3, y3};
    }

    private static BigInteger[] dbl(final BigInteger[] pt, final BigInteger p, final BigInteger a) {
        if (pt == null || pt[1].signum() == 0) return null;
        final BigInteger two = BigInteger.valueOf(2);
        final BigInteger three = BigInteger.valueOf(3);
        final BigInteger m = three.multiply(pt[0]).multiply(pt[0]).add(a).mod(p)
                .multiply(two.multiply(pt[1]).mod(p).modInverse(p)).mod(p);
        final BigInteger x3 = m.multiply(m).subtract(two.multiply(pt[0])).mod(p);
        final BigInteger y3 = m.multiply(pt[0].subtract(x3)).subtract(pt[1]).mod(p);
        return new BigInteger[]{x3, y3};
    }

    private static String bytesToHex(final byte[] bytes) {
        final StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (final byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }
}
