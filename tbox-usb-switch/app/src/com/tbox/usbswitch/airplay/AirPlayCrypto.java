package com.tbox.usbswitch.airplay;

import android.util.Base64;

import java.net.InetAddress;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Cryptographic helpers for AirPlay 1 (RAOP):
 * - Standard AirPort Express RSA-2048 private key (PKCS#8 DER)
 * - Apple-Challenge -> Apple-Response signing (RSA/ECB/PKCS1Padding)
 * - SDP rsaaeskey decryption (RSA/ECB/OAEPWithSHA-1AndMGF1Padding)
 * - Per-packet AES-128-CBC audio payload decryption (trailing <16 bytes unencrypted per RAOP spec)
 */
public final class AirPlayCrypto {
    // Publicly documented AirPort Express RSA-2048 private key in PKCS#8 DER format
    // (same key used by shairport / shairport-sync for RAOP interoperability).
    private static final String RAOP_PRIVATE_KEY_PKCS8_B64 =
            "MIIEvwIBADANBgkqhkiG9w0BAQEFAASCBKkwggSlAgEAAoIBAQDn10TyouJ4i2wfVaCOtwVEqPp5" +
            "RaqL5sYs5fUcvdTcaEL+PRCD3S7ewb/UJS3ALm85i98OYUjqhIVeLkQtptYmZPZ0ofMEkpreT2iT" +
            "7y325xGox3oNkcnZgIIuUNEpIq/qQOqfDhTA92k4xfOIL8AyPdn+VRVfUbtZIcIBYp/XM1LV4u+q" +
            "v5ugSNe4E6K2dn9sPM8etM5nPQN7DS6jDF//6wb40Ird5AlXGpxon+8QcohV3Yz7movvXIlD7ztf" +
            "qhXd5pi+3fNZlgPrPm9hNyu2KPZVn1maeL9QBoeqf0l2wFYtQSlW+JieGKY1W9gVl4JeD8h1ND7H" +
            "ghF2Jc2/mER7AgMBAAECggEBAOXwDHL1d9YEuaTOQSKqhLAXQ+yZWs/Mf0qyfAsYf5BmW+NZ3xJZ" +
            "gY3u7XnTse+EXk3d2smhVTc7XicNjhMVABouUn1UzfkACldovJjURGs3u70Asp3YtTBiEzsqbnf0" +
            "7jJQViKQTacg+xwSwDmW2nE6BQYJjtvt7Pk20PqcvVkpq7Dto1eZUC+YlNy4/FaaiS0XeAMkorbD" +
            "Fm40ZwkTS4VAQbhncGtY/vKg25Ird2KLaOaWk8evQ78qc9C3Mjd6C6F7RPBR6b95hJ3LMzJXH9in" +
            "CTPC1gvexHmTSj2spAu28vN8Cp0HEG6tyLNpoD8vQciACY6K3UYkDaxozFNU82ECgYEA9+C/Wh5n" +
            "GDGai2IJwxcURARZ+XOFZhOxeuFQi7PmMW5rf0YtL31kQSuEt2vCPysMNWJFUnmyQ6n3MW+VgAez" +
            "TGH3aOLUTtX/KycoF+wys+STkpIo+ueOd0yg9169adWSAnmPEW42DGQ4sy4b2LncHjIy8NMJGIg8" +
            "xD743aIsNpECgYEA72//+ZTx5WRBqgA1/RmgyNbwI3jHBYDZxIQgeR30B8WR+26/yjIsMIbdkB/S" +
            "+uGuu2St9rt5/4BRvr0M2CCriYdABgGnsv6TkMrMmsq47Sv5HRhtj2lkPX7+D11W33V3otA16lQT" +
            "/JjY8/kI2gWaN52kscw48V1WCoPMMXFTyEsCgYEA0OuvvEAluoGMdXAjNDhOj2lvgE16oOd2TlB7" +
            "t9Pf78fWeMZoLT+tcTRBvurnJKCewJvcO8BwnJEz1Ins4qUa3QUxJ0kPkobRc8ikBU3CCldcfkwM" +
            "mDT0od6HSRej5ADq+IUGLbXLfjQ2iecR91/ng9fhkZL9dpzVQr6kuQEH7NECgYB/QBjcfeopLaUw" +
            "QjhvMQWgd4rcbz3mkNordMUFWYPt9XRmGi/Xt96AU8zA4gjwyKxib1l9PZnSzlGjezmuS36e8sB1" +
            "8L89g8rNMtqWkZLCiZI1glwH0c0yWaGQbNzUmcthPiLJTLHqlxkGYJ3xsPSLBj8XNyA0NpSZtf35" +
            "cO9EDQKBgQCQTukg+UTvWq98lCCgD16bSAgsC4Tg+7XdoqImd9+3uEiNsr7mTJvdPKxm+jIOdvcc" +
            "4q8icru9dsq5TghKDEHZsHcdxjNAwazPWonaAbQ3mG8mnPDCFuFeoUoDjNppKvDrbbAOeIArkyUg" +
            "TS0gAoo/jLE0aOgPZBiOEEa6G+RYpg==";

    private static volatile PrivateKey cachedKey;

    private AirPlayCrypto() {}

    private static PrivateKey getPrivateKey() throws Exception {
        PrivateKey k = cachedKey;
        if (k != null) return k;
        synchronized (AirPlayCrypto.class) {
            if (cachedKey == null) {
                byte[] der = Base64.decode(RAOP_PRIVATE_KEY_PKCS8_B64, Base64.DEFAULT);
                KeyFactory kf = KeyFactory.getInstance("RSA");
                cachedKey = kf.generatePrivate(new PKCS8EncodedKeySpec(der));
            }
            return cachedKey;
        }
    }

    /**
     * Computes Apple-Response header value for an incoming Apple-Challenge header.
     */
    public static String signChallenge(String challengeB64, InetAddress localAddr, byte[] hwAddr) throws Exception {
        byte[] challenge = decodeBase64Flexible(challengeB64);
        byte[] ip = localAddr.getAddress();
        int rawLen = challenge.length + ip.length + hwAddr.length;
        int bufLen = Math.max(32, rawLen);
        byte[] buf = new byte[bufLen];
        int pos = 0;
        System.arraycopy(challenge, 0, buf, pos, challenge.length);
        pos += challenge.length;
        System.arraycopy(ip, 0, buf, pos, ip.length);
        pos += ip.length;
        System.arraycopy(hwAddr, 0, buf, pos, hwAddr.length);

        Cipher cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding");
        cipher.init(Cipher.ENCRYPT_MODE, getPrivateKey());
        byte[] sig = cipher.doFinal(buf);
        String out = Base64.encodeToString(sig, Base64.NO_WRAP);
        while (out.endsWith("=")) {
            out = out.substring(0, out.length() - 1);
        }
        return out;
    }

    /**
     * Decrypts the SDP a=rsaaeskey value into the 16-byte AES-128-CBC audio key.
     */
    public static byte[] decryptRsaAesKey(String rsaAesKeyB64) throws Exception {
        byte[] enc = decodeBase64Flexible(rsaAesKeyB64);
        Cipher cipher = Cipher.getInstance("RSA/ECB/OAEPWithSHA-1AndMGF1Padding");
        cipher.init(Cipher.DECRYPT_MODE, getPrivateKey());
        return cipher.doFinal(enc);
    }

    public static byte[] decodeBase64Flexible(String b64) {
        String s = b64 == null ? "" : b64.trim();
        int mod = s.length() % 4;
        if (mod == 2) s += "==";
        else if (mod == 3) s += "=";
        return Base64.decode(s, Base64.DEFAULT);
    }

    /**
     * Decrypts an AirPlay audio RTP payload in-place using AES-128-CBC.
     * Per RAOP specification, only complete 16-byte blocks are encrypted; trailing 0..15 bytes
     * are transmitted in the clear.
     */
    public static void decryptAudioPacket(byte[] aesKey, byte[] aesIv, byte[] data, int offset, int length) throws Exception {
        if (aesKey == null || aesIv == null) return;
        int blocksLen = length & ~15;
        if (blocksLen <= 0) return;
        Cipher cipher = Cipher.getInstance("AES/CBC/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(aesKey, "AES"), new IvParameterSpec(aesIv));
        byte[] dec = cipher.doFinal(data, offset, blocksLen);
        System.arraycopy(dec, 0, data, offset, blocksLen);
    }

    public static byte[] cloneKeyOrNull(byte[] src) {
        return src == null ? null : Arrays.copyOf(src, src.length);
    }
}
