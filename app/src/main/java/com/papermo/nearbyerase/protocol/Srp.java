package com.papermo.nearbyerase.protocol;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * SRP-6a client for Apple's pairing setup (RFC 5054 3072-bit group, g = 5,
 * SHA-512, username {@code Pair-Setup}).
 *
 * <p>This matches the observed Apple implementation: the client's private
 * exponent is 32 random bytes interpreted as an unsigned integer plus 3072.
 * Only the client half is implemented here; the offline test server computes
 * the matching server half independently.
 */
public final class Srp {
    private static final String PRIME_HEX =
            "ffffffffffffffffc90fdaa22168c234c4c6628b80dc1cd129024e088a67cc74"
                    + "020bbea63b139b22514a08798e3404ddef9519b3cd3a431b302b0a6df25f1437"
                    + "4fe1356d6d51c245e485b576625e7ec6f44c42e9a637ed6b0bff5cb6f406b7ed"
                    + "ee386bfb5a899fa5ae9f24117c4b1fe649286651ece45b3dc2007cb8a163bf05"
                    + "98da48361c55d39a69163fa8fd24cf5f83655d23dca3ad961c62f356208552bb"
                    + "9ed529077096966d670c354e4abc9804f1746c08ca18217c32905e462e36ce3b"
                    + "e39e772c180e86039b2783a2ec07a28fb5c55df06f4c52c9de2bcbf6955817183"
                    + "995497cea956ae515d2261898fa051015728e5a8aaac42dad33170d04507a33a"
                    + "85521abdf1cba64ecfb850458dbef0a8aea71575d060c7db3970f85a6e1e4c7a"
                    + "bf5ae8cdb0933d71e8c94e04a25619dcee3d2261ad2ee6bf12ffa06d98a0864d"
                    + "87602733ec86a64521f2b18177b200cbbe117577a615d6c770988c0bad946e20"
                    + "8e24fa074e5ab3143db5bfce0fd108e4b82d120a93ad2caffffffffffffffff";

    public static final BigInteger N;
    public static final BigInteger G = BigInteger.valueOf(5);
    public static final byte[] N_BYTES = new byte[384];
    public static final byte[] G_BYTES = {5};
    public static final byte[] USERNAME = "Pair-Setup".getBytes(StandardCharsets.UTF_8);

    static {
        byte[] raw = Hex.decode(PRIME_HEX);
        if (raw.length != N_BYTES.length) throw new IllegalStateException("bad SRP prime length");
        System.arraycopy(raw, 0, N_BYTES, 0, raw.length);
        N = new BigInteger(1, N_BYTES);
        if (N.bitLength() != 3072) throw new IllegalStateException("bad SRP prime size");
    }

    private Srp() {
    }

    public static final class ClientKeys {
        public final byte[] clientPublicA;
        public final byte[] clientProof;
        public final byte[] expectedServerProof;
        public final byte[] sharedSecret;

        ClientKeys(byte[] clientPublicA, byte[] clientProof, byte[] expectedServerProof, byte[] sharedSecret) {
            this.clientPublicA = clientPublicA;
            this.clientProof = clientProof;
            this.expectedServerProof = expectedServerProof;
            this.sharedSecret = sharedSecret;
        }

        /** Overwrites the shared secret when the caller is done with it. */
        public void wipe() {
            Arrays.fill(sharedSecret, (byte) 0);
        }
    }

    public static ClientKeys compute(byte[] salt, byte[] serverPublicB, String code) {
        return compute(salt, serverPublicB, code, Crypto.randomBytes(32));
    }

    /**
     * Testable form with an explicit 32-byte private seed. The same seed and
     * server challenge always produce the same A, proofs and shared secret.
     */
    public static ClientKeys compute(byte[] salt, byte[] serverPublicB, String code, byte[] seed) {
        if (salt == null || salt.length == 0) throw new IllegalArgumentException("SRP salt is empty");
        if (salt.length > 64) throw new IllegalArgumentException("SRP salt is too long");
        if (serverPublicB == null || serverPublicB.length == 0 || serverPublicB.length > 384) {
            throw new IllegalArgumentException("invalid SRP server public key B length");
        }
        if (code == null) throw new IllegalArgumentException("SRP code is null");
        if (seed == null || seed.length == 0) throw new IllegalArgumentException("SRP seed is empty");

        BigInteger serverB = new BigInteger(1, serverPublicB);
        if (serverB.signum() <= 0 || serverB.compareTo(N) >= 0) {
            throw new IllegalArgumentException("SRP server public key B out of range");
        }

        BigInteger a = new BigInteger(1, seed).add(BigInteger.valueOf(3072L));
        BigInteger publicA = G.modPow(a, N);
        if (publicA.signum() == 0) throw new IllegalStateException("degenerate SRP public key A");
        byte[] aBytes = minimalUnsigned(publicA);

        BigInteger k = new BigInteger(1, Crypto.sha512(N_BYTES, padTo384(G_BYTES)));
        if (k.signum() == 0) throw new IllegalStateException("SRP multiplier k == 0");
        BigInteger u = new BigInteger(1, Crypto.sha512(padTo384(aBytes), padTo384(serverPublicB)));
        if (u.signum() == 0) throw new IllegalStateException("SRP scrambling parameter u == 0");

        byte[] inner = Crypto.sha512(USERNAME, new byte[]{':'}, code.getBytes(StandardCharsets.UTF_8));
        BigInteger x = new BigInteger(1, Crypto.sha512(salt, inner));

        BigInteger base = serverB.subtract(k.multiply(G.modPow(x, N))).mod(N);
        BigInteger exponent = a.add(u.multiply(x));
        BigInteger s = base.modPow(exponent, N);
        if (s.signum() == 0) throw new IllegalStateException("degenerate SRP shared secret");
        byte[] sharedSecret = Crypto.sha512(minimalUnsigned(s));

        byte[] hn = Crypto.sha512(N_BYTES);
        byte[] hg = Crypto.sha512(G_BYTES);
        byte[] mixed = new byte[64];
        for (int i = 0; i < mixed.length; i++) mixed[i] = (byte) (hn[i] ^ hg[i]);

        byte[] m1 = Crypto.sha512(mixed, Crypto.sha512(USERNAME), salt, aBytes, serverPublicB, sharedSecret);
        byte[] m2 = Crypto.sha512(aBytes, m1, sharedSecret);
        return new ClientKeys(aBytes, m1, m2, sharedSecret);
    }

    public static byte[] minimalUnsigned(BigInteger value) {
        byte[] bytes = value.toByteArray();
        int start = 0;
        while (start < bytes.length - 1 && bytes[start] == 0) start++;
        return start == 0 ? bytes : Arrays.copyOfRange(bytes, start, bytes.length);
    }

    public static byte[] padTo384(byte[] data) {
        if (data.length == 384) return data;
        if (data.length > 384) throw new IllegalArgumentException("integer exceeds 384 bytes");
        byte[] padded = new byte[384];
        System.arraycopy(data, 0, padded, 384 - data.length, data.length);
        return padded;
    }
}
