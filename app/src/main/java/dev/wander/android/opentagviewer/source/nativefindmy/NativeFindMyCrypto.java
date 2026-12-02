package dev.wander.android.opentagviewer.source.nativefindmy;

import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.MessageDigest;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Pure-Java SECP224R1 + ECIES + AES-128-GCM implementation for Apple Find My reports.
 *
 * <p>Uses {@link BigInteger} curve arithmetic so it runs identically on Android API 24+ and
 * JVM unit tests with zero JNI/Python overhead and no provider-dependent secp224r1 quirks.
 */
public final class NativeFindMyCrypto {
    // SECP224R1 / NIST P-224 domain parameters
    private static final BigInteger P = new BigInteger(
            "FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFF000000000000000000000001", 16);
    private static final BigInteger A = P.subtract(BigInteger.valueOf(3));
    private static final BigInteger GX = new BigInteger(
            "B70E0CBD6BB4BF7F321390B94A03C1D356C21122343280D6115C1D21", 16);
    private static final BigInteger GY = new BigInteger(
            "BD376388B5F723FB4C22DFE6CD4375A05A07476444D5819985007E34", 16);
    private static final BigInteger THREE = BigInteger.valueOf(3);
    private static final BigInteger TWO = BigInteger.valueOf(2);

    private static final long APPLE_COCOA_EPOCH_OFFSET_SEC = 978307200L;
    private static final int KEY_BYTES = 28;

    private NativeFindMyCrypto() {
    }

    public static final class DecryptedReport {
        public final long timestampMs;
        public final int confidence;
        public final double latitude;
        public final double longitude;
        public final int horizontalAccuracy;
        public final int status;

        public DecryptedReport(
                final long timestampMs,
                final int confidence,
                final double latitude,
                final double longitude,
                final int horizontalAccuracy,
                final int status) {
            this.timestampMs = timestampMs;
            this.confidence = confidence;
            this.latitude = latitude;
            this.longitude = longitude;
            this.horizontalAccuracy = horizontalAccuracy;
            this.status = status;
        }
    }

    /** Derives the Base64(SHA-256(advKey28)) advertisement lookup ID from a 28-byte private key. */
    public static String deriveHashedAdvKeyB64(final byte[] privateKey28) {
        if (privateKey28 == null || privateKey28.length != KEY_BYTES) {
            throw new IllegalArgumentException("Expected 28-byte SECP224R1 private key");
        }
        final BigInteger d = new BigInteger(1, privateKey28);
        final BigInteger[] pub = scalarMultiply(d, GX, GY);
        if (pub == null) {
            throw new IllegalStateException("Invalid private key derived point at infinity");
        }
        final byte[] advKey = toFixed28(pub[0]);
        final byte[] digest = sha256(advKey);
        return encodeBase64(digest);
    }

    /** Decrypts an encrypted Find My LocationReport binary payload using its 28-byte private key. */
    public static DecryptedReport decryptReportPayload(
            final byte[] privateKey28,
            final byte[] payload) {
        if (privateKey28 == null || privateKey28.length != KEY_BYTES) {
            throw new IllegalArgumentException("Expected 28-byte private key");
        }
        if (payload == null || (payload.length != 88 && payload.length != 89)) {
            throw new IllegalArgumentException(
                    "Unexpected Find My payload length: " + (payload == null ? -1 : payload.length));
        }

        final long cocoaSeconds = ((payload[0] & 0xFFL) << 24)
                | ((payload[1] & 0xFFL) << 16)
                | ((payload[2] & 0xFFL) << 8)
                | (payload[3] & 0xFFL);
        final long timestampMs = (cocoaSeconds + APPLE_COCOA_EPOCH_OFFSET_SEC) * 1000L;

        // MacOS 14+ prepends 1 extra byte before the encrypted block (payload len 89 vs 88).
        final int encStart = payload.length == 89 ? 5 : 4;
        final int confidence = payload[encStart] & 0xFF;

        final byte[] ephKey = Arrays.copyOfRange(payload, encStart + 1, encStart + 58);
        if (ephKey.length != 57 || ephKey[0] != 0x04) {
            throw new IllegalArgumentException("Invalid ephemeral SECP224R1 public point");
        }
        final BigInteger ephX = new BigInteger(1, Arrays.copyOfRange(ephKey, 1, 29));
        final BigInteger ephY = new BigInteger(1, Arrays.copyOfRange(ephKey, 29, 57));

        final BigInteger d = new BigInteger(1, privateKey28);
        final BigInteger[] sharedPoint = scalarMultiply(d, ephX, ephY);
        if (sharedPoint == null) {
            throw new IllegalStateException("ECDH resulted in point at infinity");
        }
        final byte[] sharedX = toFixed28(sharedPoint[0]);

        final byte[] kdfInput = new byte[sharedX.length + 4 + ephKey.length];
        System.arraycopy(sharedX, 0, kdfInput, 0, sharedX.length);
        kdfInput[sharedX.length + 3] = 0x01;
        System.arraycopy(ephKey, 0, kdfInput, sharedX.length + 4, ephKey.length);

        final byte[] symKey = sha256(kdfInput);
        final byte[] aesKey = Arrays.copyOfRange(symKey, 0, 16);
        final byte[] iv = Arrays.copyOfRange(symKey, 16, 32);

        // Java AES/GCM expects ciphertext + 16-byte auth tag concatenated.
        final byte[] cipherAndTag = Arrays.copyOfRange(payload, encStart + 58, payload.length);
        final byte[] decrypted;
        try {
            final Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(aesKey, "AES"), new GCMParameterSpec(128, iv));
            decrypted = cipher.doFinal(cipherAndTag);
        } catch (final Exception e) {
            throw new IllegalStateException("Failed to decrypt Find My report payload", e);
        }

        if (decrypted.length < 10) {
            throw new IllegalStateException("Decrypted payload too short: " + decrypted.length);
        }

        final ByteBuffer bb = ByteBuffer.wrap(decrypted).order(ByteOrder.BIG_ENDIAN);
        final double latitude = bb.getInt(0) / 10_000_000.0;
        final double longitude = bb.getInt(4) / 10_000_000.0;
        final int accuracy = decrypted[8] & 0xFF;
        final int status = decrypted[9] & 0xFF;

        return new DecryptedReport(timestampMs, confidence, latitude, longitude, accuracy, status);
    }

    public static byte[] hexToBytes(final String hex) {
        final int len = hex.length();
        final byte[] out = new byte[len / 2];
        for (int i = 0; i < len; i += 2) {
            out[i / 2] = (byte) ((Character.digit(hex.charAt(i), 16) << 4)
                    + Character.digit(hex.charAt(i + 1), 16));
        }
        return out;
    }

    private static final char[] B64_ALPHA =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray();
    private static final int[] B64_INV = new int[256];

    static {
        Arrays.fill(B64_INV, -1);
        for (int i = 0; i < B64_ALPHA.length; i++) {
            B64_INV[B64_ALPHA[i]] = i;
        }
    }

    public static String encodeBase64(final byte[] data) {
        final StringBuilder sb = new StringBuilder(((data.length + 2) / 3) * 4);
        int i = 0;
        while (i < data.length) {
            final int b0 = data[i++] & 0xFF;
            final int hasB1 = i < data.length ? 1 : 0;
            final int b1 = hasB1 != 0 ? (data[i++] & 0xFF) : 0;
            final int hasB2 = i < data.length ? 1 : 0;
            final int b2 = hasB2 != 0 ? (data[i++] & 0xFF) : 0;
            final int triple = (b0 << 16) | (b1 << 8) | b2;
            sb.append(B64_ALPHA[(triple >> 18) & 0x3F]);
            sb.append(B64_ALPHA[(triple >> 12) & 0x3F]);
            sb.append(hasB1 != 0 ? B64_ALPHA[(triple >> 6) & 0x3F] : '=');
            sb.append(hasB2 != 0 ? B64_ALPHA[triple & 0x3F] : '=');
        }
        return sb.toString();
    }

    public static byte[] decodeBase64(final String text) {
        if (text == null) {
            return new byte[0];
        }
        final int[] vals = new int[text.length()];
        int vLen = 0;
        int pad = 0;
        for (int i = 0; i < text.length(); i++) {
            final char c = text.charAt(i);
            if (c == '=') {
                pad++;
            } else if (c < 256 && B64_INV[c] >= 0) {
                vals[vLen++] = B64_INV[c];
            }
        }
        final int totalQuad = vLen + pad;
        final int outLen = (totalQuad / 4) * 3 - pad;
        final byte[] out = new byte[Math.max(0, outLen)];
        int oi = 0;
        int vi = 0;
        while (vi + 1 < vLen && oi < out.length) {
            final int a = vals[vi++];
            final int b = vals[vi++];
            final int c = vi < vLen ? vals[vi++] : 0;
            final int d = vi < vLen ? vals[vi++] : 0;
            final int triple = (a << 18) | (b << 12) | (c << 6) | d;
            out[oi++] = (byte) ((triple >> 16) & 0xFF);
            if (oi < out.length) {
                out[oi++] = (byte) ((triple >> 8) & 0xFF);
            }
            if (oi < out.length) {
                out[oi++] = (byte) (triple & 0xFF);
            }
        }
        return out;
    }

    private static byte[] sha256(final byte[] input) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(input);
        } catch (final Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] toFixed28(final BigInteger value) {
        final byte[] raw = value.toByteArray();
        if (raw.length == KEY_BYTES) {
            return raw;
        }
        final byte[] out = new byte[KEY_BYTES];
        if (raw.length > KEY_BYTES) {
            System.arraycopy(raw, raw.length - KEY_BYTES, out, 0, KEY_BYTES);
        } else {
            System.arraycopy(raw, 0, out, KEY_BYTES - raw.length, raw.length);
        }
        return out;
    }

    private static BigInteger[] scalarMultiply(
            final BigInteger k,
            final BigInteger gx,
            final BigInteger gy) {
        BigInteger[] res = null;
        BigInteger[] q = new BigInteger[]{gx.mod(P), gy.mod(P)};
        final int bits = k.bitLength();
        for (int i = 0; i < bits; i++) {
            if (k.testBit(i)) {
                res = pointAdd(res, q);
            }
            q = pointDouble(q);
        }
        return res;
    }

    private static BigInteger[] pointAdd(final BigInteger[] p1, final BigInteger[] p2) {
        if (p1 == null) {
            return p2;
        }
        if (p2 == null) {
            return p1;
        }
        final BigInteger x1 = p1[0];
        final BigInteger y1 = p1[1];
        final BigInteger x2 = p2[0];
        final BigInteger y2 = p2[1];
        if (x1.equals(x2)) {
            if (y1.add(y2).mod(P).signum() == 0) {
                return null;
            }
            return pointDouble(p1);
        }
        final BigInteger dy = y2.subtract(y1).mod(P);
        final BigInteger dx = x2.subtract(x1).mod(P);
        final BigInteger lambda = dy.multiply(dx.modInverse(P)).mod(P);
        final BigInteger x3 = lambda.multiply(lambda).subtract(x1).subtract(x2).mod(P);
        final BigInteger y3 = lambda.multiply(x1.subtract(x3)).subtract(y1).mod(P);
        return new BigInteger[]{x3, y3};
    }

    private static BigInteger[] pointDouble(final BigInteger[] p) {
        if (p == null) {
            return null;
        }
        final BigInteger x = p[0];
        final BigInteger y = p[1];
        if (y.signum() == 0) {
            return null;
        }
        final BigInteger num = THREE.multiply(x).multiply(x).add(A).mod(P);
        final BigInteger den = TWO.multiply(y).mod(P);
        final BigInteger lambda = num.multiply(den.modInverse(P)).mod(P);
        final BigInteger x3 = lambda.multiply(lambda).subtract(TWO.multiply(x)).mod(P);
        final BigInteger y3 = lambda.multiply(x.subtract(x3)).subtract(y).mod(P);
        return new BigInteger[]{x3, y3};
    }
}
