package com.papermo.nearbyerase.protocol;

import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** Cryptographic primitives used by the pairing and encrypted-frame layers. */
public final class Crypto {
    public static final int SHA512_LENGTH = 64;
    public static final int KEY_LENGTH = 32;
    public static final int NONCE_LENGTH = 12;
    public static final int AUTH_TAG_LENGTH = 16;

    private static final SecureRandom RANDOM = new SecureRandom();

    private Crypto() {
    }

    public static byte[] randomBytes(int count) {
        byte[] out = new byte[count];
        RANDOM.nextBytes(out);
        return out;
    }

    public static byte[] sha512(byte[]... parts) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-512");
            for (byte[] part : parts) {
                if (part != null && part.length > 0) digest.update(part);
            }
            return digest.digest();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-512 unavailable", e);
        }
    }

    public static boolean constantTimeEquals(byte[] a, byte[] b) {
        if (a == null || b == null) return false;
        return MessageDigest.isEqual(a, b);
    }

    /**
     * HKDF-SHA512 (RFC 5869) with an empty salt treated as 64 zero bytes and
     * the info string used verbatim, without a trailing NUL.
     */
    public static byte[] hkdfSha512(byte[] inputKeyMaterial, byte[] salt, byte[] info, int length) {
        if (inputKeyMaterial == null) throw new IllegalArgumentException("IKM is null");
        if (length < 0 || length > 255 * SHA512_LENGTH) throw new IllegalArgumentException("bad HKDF length");
        if (length == 0) return new byte[0];
        byte[] effectiveSalt = (salt == null || salt.length == 0) ? new byte[SHA512_LENGTH] : salt;
        try {
            Mac extract = Mac.getInstance("HmacSHA512");
            extract.init(new SecretKeySpec(effectiveSalt, "HmacSHA512"));
            byte[] prk = extract.doFinal(inputKeyMaterial);

            Mac expand = Mac.getInstance("HmacSHA512");
            expand.init(new SecretKeySpec(prk, "HmacSHA512"));
            byte[] output = new byte[length];
            byte[] previous = new byte[0];
            int written = 0;
            int counter = 1;
            while (written < length) {
                expand.reset();
                if (previous.length > 0) expand.update(previous);
                if (info != null && info.length > 0) expand.update(info);
                expand.update((byte) counter);
                previous = expand.doFinal();
                int chunk = Math.min(previous.length, length - written);
                System.arraycopy(previous, 0, output, written, chunk);
                written += chunk;
                counter++;
            }
            return output;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HKDF-SHA512 unavailable", e);
        }
    }

    public static byte[] hkdfSha512(byte[] inputKeyMaterial, String info, int length) {
        return hkdfSha512(inputKeyMaterial, null, info == null ? null : info.getBytes(java.nio.charset.StandardCharsets.UTF_8), length);
    }

    public static byte[] chacha20Poly1305Encrypt(byte[] key, byte[] nonce, byte[] aad, byte[] plaintext)
            throws GeneralSecurityException {
        Cipher cipher = newChaChaCipher();
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "ChaCha20"), new IvParameterSpec(nonce));
        if (aad != null && aad.length > 0) cipher.updateAAD(aad);
        return cipher.doFinal(plaintext);
    }

    public static byte[] chacha20Poly1305Decrypt(byte[] key, byte[] nonce, byte[] aad, byte[] ciphertext)
            throws GeneralSecurityException {
        Cipher cipher = newChaChaCipher();
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "ChaCha20"), new IvParameterSpec(nonce));
        if (aad != null && aad.length > 0) cipher.updateAAD(aad);
        return cipher.doFinal(ciphertext);
    }

    private static Cipher newChaChaCipher() throws GeneralSecurityException {
        try {
            return Cipher.getInstance("ChaCha20-Poly1305");
        } catch (GeneralSecurityException first) {
            try {
                return Cipher.getInstance("ChaCha20/Poly1305/NoPadding");
            } catch (GeneralSecurityException second) {
                second.addSuppressed(first);
                throw second;
            }
        }
    }

    /** Little-endian 96-bit nonce increment, matching Apple's stream counter. */
    public static void incrementNonce(byte[] nonce) {
        if (nonce == null || nonce.length != NONCE_LENGTH) throw new IllegalArgumentException("nonce must be 12 bytes");
        for (int i = 0; i < nonce.length; i++) {
            int value = (nonce[i] & 0xFF) + 1;
            nonce[i] = (byte) value;
            if ((value & 0xFF) != 0) return;
        }
    }

    public static byte[] copyOf(byte[] data, int length) {
        return Arrays.copyOf(data, length);
    }
}
