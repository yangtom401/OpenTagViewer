package dev.wander.android.opentagviewer.source.nativefindmy;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Base64;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

public class NativeFindMyCryptoTest {

    @Test
    public void derivesExactHashedAdvKeyForMyAirTagVector() {
        final byte[] priv1 = Base64.getDecoder().decode("tKl3uxroBaKB6cypriTAhgDpSw/F3+kwZtjyAA==");
        assertEquals("6VhS7DGs2AzByTpL/Yn6LOmuFyNHmmUrPxNRf5KWGhg=",
                NativeFindMyCrypto.deriveHashedAdvKeyB64(priv1));

        final byte[] priv2 = Base64.getDecoder().decode("JKsPuEttYvzpWtUXlxIAfo7DJGSojLJqRkyNFQ==");
        assertEquals("JeybGRAgazYZL4x/kDbsOzifYTvVXGiEXym3p/yj6kI=",
                NativeFindMyCrypto.deriveHashedAdvKeyB64(priv2));
    }

    @Test
    public void decryptsEncryptedFindMyPayloadEndToEnd() throws Exception {
        final byte[] priv = new byte[28];
        Arrays.fill(priv, (byte) 0x2A);

        // Compute accessory public point Q = d * G via same curve math? Use ephemeral d_e = 7 * G
        final BigInteger p = new BigInteger(
                "FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFF000000000000000000000001", 16);
        final BigInteger a = p.subtract(BigInteger.valueOf(3));
        final BigInteger gx = new BigInteger(
                "B70E0CBD6BB4BF7F321390B94A03C1D356C21122343280D6115C1D21", 16);
        final BigInteger gy = new BigInteger(
                "BD376388B5F723FB4C22DFE6CD4375A05A07476444D5819985007E34", 16);

        // Replicate sender ECIES encryption using ephemeral scalar k_e = 13
        final BigInteger kEph = BigInteger.valueOf(13);
        final BigInteger[] accPub = scalarMul(new BigInteger(1, priv), gx, gy, p, a);
        final BigInteger[] ephPub = scalarMul(kEph, gx, gy, p, a);
        final BigInteger[] shared = scalarMul(kEph, accPub[0], accPub[1], p, a);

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
        final byte[] aesKey = Arrays.copyOfRange(sym, 0, 16);
        final byte[] iv = Arrays.copyOfRange(sym, 16, 32);

        final int latInt = 225200000;   // 22.52 N
        final int lonInt = 1133800000;  // 113.38 E
        final byte[] plain = ByteBuffer.allocate(10).order(ByteOrder.BIG_ENDIAN)
                .putInt(latInt)
                .putInt(lonInt)
                .put((byte) 18)
                .put((byte) 0x50) // bits 6-7 = 01 -> MEDIUM
                .array();

        final Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(aesKey, "AES"), new GCMParameterSpec(128, iv));
        final byte[] cipherAndTag = cipher.doFinal(plain);

        // Construct 88-byte payload: 4B timestamp + 1B confidence + 57B eph + 26B (10B enc + 16B tag)
        final byte[] payload88 = new byte[88];
        ByteBuffer.wrap(payload88).order(ByteOrder.BIG_ENDIAN).putInt(750000000);
        payload88[4] = 2; // confidence
        System.arraycopy(ephKey, 0, payload88, 5, 57);
        System.arraycopy(cipherAndTag, 0, payload88, 62, 26);

        final NativeFindMyCrypto.DecryptedReport dec =
                NativeFindMyCrypto.decryptReportPayload(priv, payload88);

        assertEquals((750000000L + 978307200L) * 1000L, dec.timestampMs);
        assertEquals(2, dec.confidence);
        assertEquals(22.52, dec.latitude, 1e-6);
        assertEquals(113.38, dec.longitude, 1e-6);
        assertEquals(18, dec.horizontalAccuracy);
        assertEquals(0x50, dec.status);

        // Also verify 89-byte MacOS 14+ payload layout
        final byte[] payload89 = new byte[89];
        System.arraycopy(payload88, 0, payload89, 0, 4);
        payload89[4] = 0x00;
        System.arraycopy(payload88, 4, payload89, 5, 84);
        final NativeFindMyCrypto.DecryptedReport dec89 =
                NativeFindMyCrypto.decryptReportPayload(priv, payload89);
        assertEquals(22.52, dec89.latitude, 1e-6);
        assertEquals(113.38, dec89.longitude, 1e-6);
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

    private static BigInteger[] scalarMul(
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
}
