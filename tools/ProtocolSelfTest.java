import com.papermo.nearbyerase.protocol.BasicConfig;
import com.papermo.nearbyerase.protocol.Crypto;
import com.papermo.nearbyerase.protocol.FrameCodec;
import com.papermo.nearbyerase.protocol.Hex;
import com.papermo.nearbyerase.protocol.NearbySession;
import com.papermo.nearbyerase.protocol.Opack;
import com.papermo.nearbyerase.protocol.ProtocolException;
import com.papermo.nearbyerase.protocol.Srp;
import com.papermo.nearbyerase.protocol.Tlv8;
import com.papermo.nearbyerase.state.AttemptRecord;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Offline protocol tests. No Bluetooth, no USB, no device.
 *
 * <p>The test peer implements the device side of Pair-Setup (SRP server),
 * BasicConfig and the EACS state event over an in-process byte pipe. It checks
 * the exact requests the client sends, including that EACS is sent once and
 * only after a matching BasicConfig profile. The crypto and SRP vectors are
 * also cross-checked against an independent Python calculation; see
 * docs/PROTOCOL.md for the evidence classification.
 *
 * <p>Run with (UTF-8 is required on locales whose default charset is not UTF-8):
 * {@code javac -encoding UTF-8 -d out app/src/main/java/com/papermo/nearbyerase/protocol/*.java app/src/main/java/com/papermo/nearbyerase/state/*.java tools/ProtocolSelfTest.java}
 * {@code java -Dfile.encoding=UTF-8 -cp out ProtocolSelfTest}
 */
public final class ProtocolSelfTest {
    private static int passed;
    private static int failed;

    private static void check(boolean condition, String what) {
        if (condition) {
            passed++;
            System.out.println("  ok   " + what);
        } else {
            failed++;
            System.out.println("  FAIL " + what);
        }
    }

    private static void checkEquals(String expected, String actual, String what) {
        check(expected.equals(actual), what + (expected.equals(actual) ? "" : "\n       expected " + expected + "\n       actual   " + actual));
    }

    public static void main(String[] args) throws Exception {
        testTlv();
        testOpack();
        testSrpAndCrypto();
        testBasicConfigGate();
        testAuditEdgeCases();
        testAttemptRecord();
        testFraming();
        testSessionSuccess();
        testSessionSkipsControlNoiseInEncryptedPhase();
        testSessionConfigMismatch();
        testSessionWrongPin();
        testSessionBadServerProof();
        testSessionEacsFailure();
        testSessionUnknownState();
        testSessionNoReport();
        testSessionEacsErrorResponse();
        testSessionConfigError();
        System.out.println();
        System.out.println(passed + " passed, " + failed + " failed");
        if (failed != 0) System.exit(1);
    }

    // ------------------------------------------------------------------ unit tests

    private static void testTlv() throws Exception {
        System.out.println("TLV8");
        LinkedHashMap<Integer, byte[]> items = new LinkedHashMap<>();
        byte[] big = new byte[600];
        for (int i = 0; i < big.length; i++) big[i] = (byte) i;
        items.put(2, big);
        items.put(6, new byte[]{1});
        items.put(7, new byte[]{2});
        byte[] encoded = Tlv8.encode(items);
        Map<Integer, byte[]> parsed = Tlv8.parse(encoded);
        check(Arrays.equals(parsed.get(2), big), "600-byte value is split and rejoined");
        check(parsed.get(6)[0] == 1 && parsed.get(7)[0] == 2, "small values preserved");
        check(Tlv8.encode(Tlv8.items(6, 3, 4, 9)).length == 6, "empty/short item encoding");

        boolean rejected = false;
        try {
            Tlv8.parse(new byte[]{6, 5, 1, 2});
        } catch (ProtocolException expected) {
            rejected = true;
        }
        check(rejected, "truncated TLV is rejected");
    }

    private static void testOpack() throws Exception {
        System.out.println("OPACK");
        LinkedHashMap<Object, Object> m = new LinkedHashMap<>();
        m.put(1L, 2L);
        m.put(2L, 1000L);
        m.put(3L, -1000L);
        m.put("s", "hello");
        m.put("d", new byte[]{1, 2, 3});
        m.put("b", Boolean.TRUE);
        m.put("n", null);
        byte[] encoded = Opack.encode(m);
        Object decoded = Opack.decode(encoded);
        check(decoded instanceof Map, "roundtrip returns a map");
        Map<?, ?> out = (Map<?, ?>) decoded;
        check(((Number) out.get(2L)).longValue() == 1000L, "positive extended integer");
        check(((Number) out.get(3L)).longValue() == -1000L, "negative extended integer");
        check("hello".equals(out.get("s")), "string");
        check(Arrays.equals((byte[]) out.get("d"), new byte[]{1, 2, 3}), "data");
        check(Boolean.TRUE.equals(out.get("b")), "bool");
        check(out.containsKey("n") && out.get("n") == null, "null");

        // UID references: {"a":"hello"} followed by references to both strings.
        byte[] uidMessage = Hex.decode("e2 41 61 45 68 65 6c 6c 6f a0 a1");
        Object uidDecoded = Opack.decode(uidMessage);
        check(uidDecoded instanceof Map, "UID reference message decodes");
        check("hello".equals(((Map<?, ?>) uidDecoded).get("a")), "UID references resolve to cached strings");

        boolean badRef = false;
        try {
            Opack.decode(Hex.decode("e1 a0 04"));
        } catch (ProtocolException expected) {
            badRef = true;
        }
        check(badRef, "out-of-range UID reference rejected");

        boolean trailing = false;
        try {
            Opack.decode(Hex.decode("04 04"));
        } catch (ProtocolException expected) {
            trailing = true;
        }
        check(trailing, "trailing bytes rejected");

        // OPACK reference encoding for the empty/short forms used by the protocol.
        checkEquals("e1416104", Hex.encode(Opack.encode(mapOf("a", null))), "small dictionary encoding");
        checkEquals("08", Hex.encode(Opack.encode(0L)), "inline zero");
        checkEquals("2f", Hex.encode(Opack.encode(39L)), "inline 39");
        checkEquals("3080", Hex.encode(Opack.encode(-128L)), "one-byte signed -128");
    }

    private static Map<Object, Object> mapOf(Object k, Object v) {
        LinkedHashMap<Object, Object> m = new LinkedHashMap<>();
        m.put(k, v);
        return m;
    }

    private static void testSrpAndCrypto() throws Exception {
        System.out.println("SRP / HKDF / AEAD");
        byte[] seed = new byte[32];
        for (int i = 0; i < seed.length; i++) seed[i] = (byte) i;
        byte[] salt = new byte[16];
        for (int i = 0; i < salt.length; i++) salt[i] = (byte) i;
        byte[] serverB = Hex.decode(
                "b890e12c3e9942a36f6d2c0f73d0d9a50e516b0e47f1957dd850cc0ab02e25d5"
                        + "dd825c425ed591035564679078e7a4f41cbfe57e022c0d72c2e9ddd95aa2756e"
                        + "4c531aefa8def4b658db2f73c59a10ba1f2b277ed3b520b646835b7080317a02"
                        + "586106d9a6db68bb3c81f278dd491edff70d18cef78ddd834902a1eb408a1f2a"
                        + "083270b2989c78b41109dba7c375ba231876641ce71aa1235a6abf7d38bb2916"
                        + "594cc1c970129d0e04b97e0d26f674570feab7c0838993f77b91e5aa22c7f661"
                        + "0a8b0caf31827ea87dee5205fb05707388177bba2427e3c096d018d9e6912458"
                        + "f8d6f21ca052c71ee8d625041a8f8c9348cf97e65263c9020ea3fde8c7825ba3"
                        + "1c9c9a3b724e3d04f90e6e3396a9974195c0daf316f397eb1f75977e71548371"
                        + "234135c87672a1da5b8c63ea56a8c11980f2e66b073ff143a20e7713a24cbd20"
                        + "5a9780c707c21367532fb7a1f88f69f7b0f8bccf3a00d7cc5df57d645e4889d9"
                        + "38dcc56ce1e9fa9142324bcb457c434c0c2f1420bfbac93e624193449c949d43");
        Srp.ClientKeys keys = Srp.compute(salt, serverB, "123456", seed);
        checkEquals("9ce8c329204c629f0a68f3a96151794e5580966d0e9090f4b1dc8469f6accdf4"
                        + "5b8d10aa35a357278decfdb3f48454254fb3068b432e39f32ece2eda610d9a99"
                        + "9024e41656098cd233135369981ab52ee72e4b43fce842a0aa1da449905b28d5"
                        + "6c0da0a926d35ba1f38fd3c6228b27237fce32d72a6705c6806f793cc731f425"
                        + "26305c02875ab7266d527621457f0f98c9e55c773fada14ad0c47c3ff65aeb8a"
                        + "f5be587a74b4828b0db17770e848c407d60a9eae06913e1b39da193ce70f9b84"
                        + "245029556a6df2880aca20578c6773e025c2b6c03b8672065138906abfe314bc"
                        + "9901e71f3a4ccb45e76b12a87251613cd26225cdd9bc9afde26c4fc8fb838278"
                        + "f9fefba4cd7b6ffbfc1e540236ec14ff8af8d6a9746e80fa768893cb4dca6ef4"
                        + "36265f428602f42e36a053ef6205264b2f61eb7b86e73efe4a98d2da03e3ca9d"
                        + "d62d2ac965be5f627a75acc7a6ef602df22a3244e5b649499687f9ed277407d6"
                        + "a11f5e0be048ad5e7ff702f95b13dd535887414b7459a15c707b0ea158ad219b",
                Hex.encode(keys.clientPublicA), "SRP A matches independent Python oracle");
        checkEquals("c35be6202bb6a8f81c23bf5c73eb99c19c9e2814e0a2ae99c7a322ae4df67f717a4132a0fea4fff331ec74284ea2bf3dfd78101ef02d1c2c062c631f6667ed06",
                Hex.encode(keys.clientProof), "SRP client proof matches oracle");
        checkEquals("3ce625a30ed44995f0c1af02292ff6c567fc40adda267704c4772bec483befe186b44231d4ec0bd14c1cea739c86cd2676e86087ce48d63215776be650afe2b7",
                Hex.encode(keys.expectedServerProof), "SRP server proof matches oracle");
        checkEquals("332ecb41a68f285fe753e9e747b8f120e754131e8cc411118c502d3c11a7880cbee87fe2b246c03a97ce5edabacc9db5e4575064c64810de3ed524197970cfbf",
                Hex.encode(keys.sharedSecret), "SRP shared secret matches oracle");

        byte[] ikm = new byte[64];
        for (int i = 0; i < ikm.length; i++) ikm[i] = (byte) (i * 3);
        byte[] hkdf = Crypto.hkdfSha512(ikm, null, "ClientEncrypt-main".getBytes(StandardCharsets.UTF_8), 32);
        checkEquals("2f27ff4f3f83ebf10534f207c32a8b07c62a68c935983ef5f2fc6330d12a3182",
                Hex.encode(hkdf), "HKDF-SHA512 matches independent Python calculation");
        check(Arrays.equals(hkdf, Crypto.hkdfSha512(ikm, null, "ClientEncrypt-main".getBytes(StandardCharsets.UTF_8), 32)),
                "HKDF is deterministic");

        byte[] key = new byte[32];
        for (int i = 0; i < key.length; i++) key[i] = (byte) i;
        byte[] nonce = new byte[12];
        for (int i = 0; i < nonce.length; i++) nonce[i] = (byte) (i * 7);
        byte[] aad = Hex.decode("05000013");
        byte[] plaintext = "hello nearby recovery".getBytes(StandardCharsets.UTF_8);
        byte[] ciphertext = Crypto.chacha20Poly1305Encrypt(key, nonce, aad, plaintext);
        check(ciphertext.length == plaintext.length + 16, "AEAD appends a 16-byte tag");
        check(Arrays.equals(plaintext, Crypto.chacha20Poly1305Decrypt(key, nonce, aad, ciphertext)), "AEAD roundtrip");
        byte[] tampered = ciphertext.clone();
        tampered[0] ^= 1;
        boolean rejected = false;
        try {
            Crypto.chacha20Poly1305Decrypt(key, nonce, aad, tampered);
        } catch (Exception expected) {
            rejected = true;
        }
        check(rejected, "AEAD rejects tampered ciphertext");
        boolean wrongAad = false;
        try {
            Crypto.chacha20Poly1305Decrypt(key, nonce, Hex.decode("05000014"), ciphertext);
        } catch (Exception expected) {
            wrongAad = true;
        }
        check(wrongAad, "AEAD authenticates the frame header as AAD");

        byte[] rfcKey = Hex.decode("808182838485868788898a8b8c8d8e8f909192939495969798999a9b9c9d9e9f");
        byte[] rfcNonce = Hex.decode("070000004041424344454647");
        byte[] rfcAad = Hex.decode("50515253c0c1c2c3c4c5c6c7");
        byte[] rfcPlaintext = "Ladies and Gentlemen of the class of '99: If I could offer you only one tip for the future, sunscreen would be it.".getBytes(StandardCharsets.UTF_8);
        byte[] rfcCiphertext = Crypto.chacha20Poly1305Encrypt(rfcKey, rfcNonce, rfcAad, rfcPlaintext);
        checkEquals("d31a8d34648e60db7b86afbc53ef7ec2a4aded51296e08fea9e2b5a736ee62d63dbea45e8ca9671282fafb69da92728b1a71de0a9e060b2905d6a5b67ecd3b3692ddbd7f2d778b8c9803aee328091b58fab324e4fad675945585808b4831d7bc3ff4def08e4b7a9de576d26586cec64b6116"
                + "1ae10b594f09e26a7e902ecbd0600691",
                Hex.encode(rfcCiphertext), "AEAD matches RFC 8439 §2.8.2 known-answer vector");
        check(Crypto.randomBytes(32).length == 32, "randomBytes returns the requested length");

        byte[] counter = new byte[12];
        Crypto.incrementNonce(counter);
        check(counter[0] == 1 && counter[1] == 0, "nonce increments little-endian");
        byte[] max = new byte[12];
        Arrays.fill(max, (byte) 0xFF);
        Crypto.incrementNonce(max);
        check(Arrays.equals(max, new byte[12]), "nonce wraps at 96 bits");
    }

    private static void testBasicConfigGate() {
        System.out.println("BasicConfig gate");
        LinkedHashMap<String, Object> good = new LinkedHashMap<>();
        good.put("NeRDIntent", "NeRDIntentRecoveryMenu");
        good.put("NeRDVersionKey", 2L);
        good.put("NeRDSupportsMessaging", Boolean.TRUE);
        good.put("NeRDSupportsOOBMessaging", Boolean.TRUE);
        good.put("NeRDSupportsEACS", Boolean.FALSE);
        good.put("NeRDSupportsErase", Boolean.TRUE);
        good.put("NeRDEraseEnabled", Boolean.FALSE);
        check(BasicConfig.isAudited(good), "reviewed profile passes");
        check(BasicConfig.format(good).contains("NeRDSupportsErase = true"), "extra flags are shown, not dropped");

        LinkedHashMap<String, Object> bad = new LinkedHashMap<>(good);
        bad.put("NeRDSupportsEACS", Boolean.TRUE);
        check(!BasicConfig.isAudited(bad), "EACS=true is rejected");
        check(BasicConfig.auditReasons(bad).size() == 1, "mismatch reason reported");

        LinkedHashMap<String, Object> wrongVersion = new LinkedHashMap<>(good);
        wrongVersion.put("NeRDVersionKey", 3L);
        check(!BasicConfig.isAudited(wrongVersion), "version 3 is rejected");

        LinkedHashMap<String, Object> wrongIntent = new LinkedHashMap<>(good);
        wrongIntent.put("NeRDIntent", "NeRDIntentRecovery");
        check(!BasicConfig.isAudited(wrongIntent), "non-menu intent is rejected");

        LinkedHashMap<String, Object> missing = new LinkedHashMap<>(good);
        missing.remove("NeRDSupportsOOBMessaging");
        check(!BasicConfig.isAudited(missing), "missing OOB flag is rejected");
        check(BasicConfig.auditReasons(null).size() == 1, "null config rejected");
    }

    /**
     * Assertions for the four F-8 fixes that the reviewer had only probed with
     * a throwaway script: duplicate OPACK key keeps the first value, SRP salt
     * is bounded to 64 bytes, NeRDVersionKey must be the integer 2.
     * (Skipping PS_CONFIG(8) in the encrypted phase is covered by
     * {@link #testSessionSkipsControlNoiseInEncryptedPhase()}.)
     */
    private static void testAuditEdgeCases() throws Exception {
        System.out.println("Review fixes: protocol edges (F-8)");

        Object duplicate = Opack.decode(Hex.decode("e2 41 61 09 41 61 0a"));
        check(duplicate instanceof Map, "duplicate-key OPACK dictionary decodes");
        check(Long.valueOf(1L).equals(((Map<?, ?>) duplicate).get("a")),
                "duplicate OPACK key keeps the first value");

        boolean saltRejected = false;
        try {
            Srp.compute(new byte[65], new byte[]{1}, "123456", new byte[]{1});
        } catch (IllegalArgumentException expected) {
            saltRejected = expected.getMessage() != null && expected.getMessage().contains("salt");
        }
        check(saltRejected, "SRP salt longer than 64 bytes is rejected");

        LinkedHashMap<String, Object> good = new LinkedHashMap<>();
        good.put("NeRDIntent", "NeRDIntentRecoveryMenu");
        good.put("NeRDVersionKey", 2);
        good.put("NeRDSupportsMessaging", Boolean.TRUE);
        good.put("NeRDSupportsOOBMessaging", Boolean.TRUE);
        good.put("NeRDSupportsEACS", Boolean.FALSE);
        check(BasicConfig.isAudited(good), "Integer NeRDVersionKey=2 is accepted");
        LinkedHashMap<String, Object> floatVersion = new LinkedHashMap<>(good);
        floatVersion.put("NeRDVersionKey", 2.0d);
        check(!BasicConfig.isAudited(floatVersion), "floating-point NeRDVersionKey=2.0 is rejected");
        LinkedHashMap<String, Object> stringVersion = new LinkedHashMap<>(good);
        stringVersion.put("NeRDVersionKey", "2");
        check(!BasicConfig.isAudited(stringVersion), "string NeRDVersionKey=\"2\" is rejected");
    }

    /** F-1/F-6 persisted attempt summary: roundtrip, blocking policy and sanitising. */
    private static void testAttemptRecord() {
        System.out.println("Attempt record (F-1 / F-6)");
        long t0 = 1_797_000_000_000L;

        AttemptRecord started = AttemptRecord.start("AA:BB:CC:DD:EE:FF", t0);
        check(AttemptRecord.PHASE_IN_PROGRESS.equals(started.phase), "start() begins IN_PROGRESS");
        check(started.isBlocking(), "IN_PROGRESS blocks new scans after restart");
        check(!started.isFinished(), "IN_PROGRESS is not finished");

        AttemptRecord success = started.finish(AttemptRecord.PHASE_SUCCESS, "设备回报\nNeRDStateEACSSuccess", t0 + 5000);
        check(success.startedAt == t0 && success.finishedAt == t0 + 5000, "timestamps preserved");
        check(AttemptRecord.PHASE_SUCCESS.equals(success.phase), "finish() sets the terminal phase");
        check(success.isBlocking() && success.isFinished(), "SUCCESS blocks and is finished");
        check(!success.detail.contains("\n"), "detail is stored on one line");

        AttemptRecord decoded = AttemptRecord.decode(success.encode());
        check(decoded != null, "record decodes after encode");
        check(decoded != null && decoded.startedAt == success.startedAt && decoded.finishedAt == success.finishedAt
                        && decoded.address.equals(success.address) && decoded.phase.equals(success.phase)
                        && decoded.detail.equals(success.detail),
                "encode/decode roundtrip is lossless");

        AttemptRecord unknown = started.finish(AttemptRecord.PHASE_UNKNOWN, "断线", t0 + 1000);
        AttemptRecord failure = started.finish(AttemptRecord.PHASE_FAILURE, "EACSFailed", t0 + 1000);
        AttemptRecord notSent = started.finish(AttemptRecord.PHASE_NOT_SENT, "配置复核失败", t0 + 1000);
        check(unknown.isBlocking(), "UNKNOWN blocks new scans");
        check(failure.isBlocking(), "FAILURE blocks new scans");
        check(!notSent.isBlocking(), "NOT_SENT does not block (nothing was written)");
        check(!unknown.guidance().isEmpty() && !notSent.guidance().isEmpty(), "every phase has guidance text");

        check(AttemptRecord.decode(null) == null, "null record decodes to null");
        check(AttemptRecord.decode("garbage") == null, "garbage record decodes to null");
        check(AttemptRecord.decode(success.encode().replace("\nSUCCESS", "\nBOGUS")) == null,
                "unknown phase decodes to null");
        check(AttemptRecord.decode(success.encode().replace("\n" + (t0 + 5000) + "\n", "\nabc\n")) == null,
                "non-numeric timestamps decode to null");
        check(AttemptRecord.UNKNOWN_ADDRESS.equals(AttemptRecord.start("  ", t0).address),
                "blank address becomes placeholder");

        String longDetail = new String(new char[400]).replace('\0', 'x');
        AttemptRecord truncated = started.finish(AttemptRecord.PHASE_UNKNOWN, longDetail, t0 + 1);
        check(truncated.detail.length() <= AttemptRecord.MAX_DETAIL_LENGTH, "detail is length-bounded");
        check(truncated.detail.endsWith("…"), "truncated detail ends with an ellipsis");

        boolean rejectedInProgressFinish = false;
        try {
            started.finish(AttemptRecord.PHASE_IN_PROGRESS, "", t0 + 1);
        } catch (IllegalArgumentException expected) {
            rejectedInProgressFinish = true;
        }
        check(rejectedInProgressFinish, "finish(IN_PROGRESS) is rejected");

        java.util.TimeZone utc = java.util.TimeZone.getTimeZone("UTC");
        String summary = success.summaryLine(utc);
        check(summary.startsWith(AttemptRecord.formatTime(t0, utc)), "summary starts with formatted time");
        check(summary.contains("AA:BB:CC:DD:EE:FF") && summary.contains("设备回报成功"),
                "summary contains address and phase label");
    }

    private static void testFraming() throws Exception {
        System.out.println("Framing");
        checkEquals("03000013", Hex.encode(FrameCodec.buildHeader(3, 19)), "header encoding");
        boolean tooBig = false;
        try {
            FrameCodec.buildHeader(5, 0x1000000);
        } catch (IllegalArgumentException expected) {
            tooBig = true;
        }
        check(tooBig, "24-bit length overflow rejected");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        FrameCodec.writeFrame(out, FrameCodec.FRAME_PS_NEXT, new byte[]{1, 2, 3});
        FrameCodec.Frame frame = FrameCodec.readFrame(new java.io.ByteArrayInputStream(out.toByteArray()));
        check(frame.type == FrameCodec.FRAME_PS_NEXT, "frame type preserved");
        check(Arrays.equals(frame.payload, new byte[]{1, 2, 3}), "frame payload preserved");
    }

    // ------------------------------------------------------------------ session tests

    private static void testSessionSuccess() throws Exception {
        System.out.println("Session: success");
        Scenario scenario = new Scenario();
        scenario.eacsAction = EacsAction.SUCCESS;
        MockPeer peer = new MockPeer(scenario);
        RecordingListener listener = new RecordingListener("123456");
        NearbySession session = new NearbySession(peer.clientIn, peer.clientOut, listener);
        peer.start();
        NearbySession.ConfigResult config = session.pairAndReadConfig();
        check(config.audited, "pair + BasicConfig passes audit");
        check(peer.configCount == 1, "one BasicConfig request during pair");
        check(listener.configs.size() == 1, "listener received config");
        NearbySession.EraseResult result = session.eraseOnce();
        check(result.outcome == NearbySession.EraseOutcome.REPORTED_SUCCESS, "reported success propagated");
        check("NeRDStateEACSSuccess".equals(result.state), "state string preserved");
        check(peer.eacsCount == 1, "exactly one EACS sent");
        check(peer.configCount == 2, "BasicConfig re-read immediately before EACS");
        NearbySession.EraseResult second = session.eraseOnce();
        check(second.outcome == NearbySession.EraseOutcome.NOT_SENT, "second eraseOnce is refused");
        check(peer.eacsCount == 1, "second eraseOnce does not reach the peer");
        check(peer.protocolError == null, "peer saw no protocol error: " + peer.protocolError);
        peer.close();
        check(peer.joinAndCheck(), "peer thread exited cleanly");
    }

    /**
     * F-8 #1: the encrypted phase must skip NOOP(1) and PS_CONFIG(8) frames
     * without touching the AEAD nonce. The peer emits both kinds before the
     * BasicConfig response and before the EACS state event.
     */
    private static void testSessionSkipsControlNoiseInEncryptedPhase() throws Exception {
        System.out.println("Session: NOOP + PS_CONFIG noise in encrypted phase");
        Scenario scenario = new Scenario();
        scenario.noiseInEncryptedPhase = true;
        MockPeer peer = new MockPeer(scenario);
        RecordingListener listener = new RecordingListener("123456");
        NearbySession session = new NearbySession(peer.clientIn, peer.clientOut, listener);
        peer.start();
        NearbySession.ConfigResult config = session.pairAndReadConfig();
        check(config.audited, "BasicConfig still audited after skipping NOOP/PS_CONFIG frames");
        NearbySession.EraseResult result = session.eraseOnce();
        check(result.outcome == NearbySession.EraseOutcome.REPORTED_SUCCESS,
                "EACS success parsed after skipping NOOP/PS_CONFIG frames");
        check(peer.eacsCount == 1, "exactly one EACS sent");
        check(peer.configCount == 2, "BasicConfig re-read immediately before EACS");
        check(peer.protocolError == null, "peer saw no protocol error: " + peer.protocolError);
        peer.close();
        check(peer.joinAndCheck(), "peer thread exited cleanly");
    }

    private static void testSessionConfigMismatch() throws Exception {
        System.out.println("Session: config mismatch");
        Scenario scenario = new Scenario();
        scenario.mismatchConfig = true;
        MockPeer peer = new MockPeer(scenario);
        RecordingListener listener = new RecordingListener("123456");
        NearbySession session = new NearbySession(peer.clientIn, peer.clientOut, listener);
        peer.start();
        NearbySession.ConfigResult config = session.pairAndReadConfig();
        check(!config.audited, "mismatched profile fails audit");
        check(!config.auditReasons.isEmpty(), "audit reason available");
        NearbySession.EraseResult result = session.eraseOnce();
        check(result.outcome == NearbySession.EraseOutcome.NOT_SENT, "EACS is not sent on mismatch");
        check(peer.eacsCount == 0, "peer received no EACS");
        peer.close();
        check(peer.joinAndCheck(), "peer thread exited cleanly");
    }

    private static void testSessionWrongPin() throws Exception {
        System.out.println("Session: wrong PIN");
        Scenario scenario = new Scenario();
        scenario.wrongPin = true;
        MockPeer peer = new MockPeer(scenario);
        RecordingListener listener = new RecordingListener("000000");
        NearbySession session = new NearbySession(peer.clientIn, peer.clientOut, listener);
        peer.start();
        boolean threw = false;
        try {
            session.pairAndReadConfig();
        } catch (ProtocolException expected) {
            threw = true;
            check(expected.getMessage().contains("验证码") || expected.getMessage().contains("配对"), "wrong PIN message is user-facing: " + expected.getMessage());
        }
        check(threw, "wrong PIN fails pairing");
        check(peer.eacsCount == 0, "no EACS after failed pairing");
        check(peer.configCount == 0, "no BasicConfig after failed pairing");
        peer.close();
        check(peer.joinAndCheck(), "peer thread exited cleanly");
    }

    private static void testSessionBadServerProof() throws Exception {
        System.out.println("Session: bad server proof");
        Scenario scenario = new Scenario();
        scenario.badServerProof = true;
        MockPeer peer = new MockPeer(scenario);
        RecordingListener listener = new RecordingListener("123456");
        NearbySession session = new NearbySession(peer.clientIn, peer.clientOut, listener);
        peer.start();
        boolean threw = false;
        try {
            session.pairAndReadConfig();
        } catch (ProtocolException expected) {
            threw = true;
            check(expected.getMessage().contains("证明") || expected.getMessage().contains("验证码"), "bad proof message: " + expected.getMessage());
        }
        check(threw, "bad server proof fails pairing");
        check(peer.eacsCount == 0, "no EACS after bad proof");
        peer.close();
        check(peer.joinAndCheck(), "peer thread exited cleanly");
    }

    private static void testSessionEacsFailure() throws Exception {
        System.out.println("Session: EACS failed");
        Scenario scenario = new Scenario();
        scenario.eacsAction = EacsAction.FAILURE;
        MockPeer peer = new MockPeer(scenario);
        NearbySession session = new NearbySession(peer.clientIn, peer.clientOut, new RecordingListener("123456"));
        peer.start();
        session.pairAndReadConfig();
        NearbySession.EraseResult result = session.eraseOnce();
        check(result.outcome == NearbySession.EraseOutcome.REPORTED_FAILURE, "failed state propagated");
        check("NeRDStateEACSFailed".equals(result.state), "failed state string");
        check(peer.eacsCount == 1, "one EACS sent");
        peer.close();
        check(peer.joinAndCheck(), "peer thread exited cleanly");
    }

    private static void testSessionUnknownState() throws Exception {
        System.out.println("Session: unknown EACS state");
        Scenario scenario = new Scenario();
        scenario.eacsAction = EacsAction.UNKNOWN_STATE;
        MockPeer peer = new MockPeer(scenario);
        NearbySession session = new NearbySession(peer.clientIn, peer.clientOut, new RecordingListener("123456"));
        peer.start();
        session.pairAndReadConfig();
        NearbySession.EraseResult result = session.eraseOnce();
        check(result.outcome == NearbySession.EraseOutcome.UNKNOWN, "unknown state is not treated as success");
        check("NeRDStateUnexpected".equals(result.state), "unknown state string preserved");
        check(peer.eacsCount == 1, "one EACS sent");
        peer.close();
        check(peer.joinAndCheck(), "peer thread exited cleanly");
    }

    private static void testSessionNoReport() throws Exception {
        System.out.println("Session: no EACS report");
        Scenario scenario = new Scenario();
        scenario.eacsAction = EacsAction.NONE;
        MockPeer peer = new MockPeer(scenario);
        NearbySession session = new NearbySession(peer.clientIn, peer.clientOut, new RecordingListener("123456"));
        peer.start();
        session.pairAndReadConfig();
        NearbySession.EraseResult result = session.eraseOnce();
        check(result.outcome == NearbySession.EraseOutcome.UNKNOWN, "silent disconnect after EACS is UNKNOWN");
        check(result.commandAttempted, "command attempted flag is set");
        check(peer.eacsCount == 1, "one EACS sent");
        peer.close();
        check(peer.joinAndCheck(), "peer thread exited cleanly");
    }

    private static void testSessionEacsErrorResponse() throws Exception {
        System.out.println("Session: EACS error response");
        Scenario scenario = new Scenario();
        scenario.eacsAction = EacsAction.ERROR;
        MockPeer peer = new MockPeer(scenario);
        NearbySession session = new NearbySession(peer.clientIn, peer.clientOut, new RecordingListener("123456"));
        peer.start();
        session.pairAndReadConfig();
        NearbySession.EraseResult result = session.eraseOnce();
        check(result.outcome == NearbySession.EraseOutcome.REPORTED_FAILURE, "explicit error is a reported failure");
        check(peer.eacsCount == 1, "one EACS sent");
        peer.close();
        check(peer.joinAndCheck(), "peer thread exited cleanly");
    }

    private static void testSessionConfigError() throws Exception {
        System.out.println("Session: BasicConfig error");
        Scenario scenario = new Scenario();
        scenario.errorConfig = true;
        MockPeer peer = new MockPeer(scenario);
        NearbySession session = new NearbySession(peer.clientIn, peer.clientOut, new RecordingListener("123456"));
        peer.start();
        boolean threw = false;
        try {
            session.pairAndReadConfig();
        } catch (ProtocolException expected) {
            threw = true;
            check(expected.getMessage().contains("配置"), "config error message: " + expected.getMessage());
        }
        check(threw, "BasicConfig error fails the session");
        check(peer.eacsCount == 0, "no EACS after config error");
        peer.close();
        check(peer.joinAndCheck(), "peer thread exited cleanly");
    }

    // ------------------------------------------------------------------ mock peer

    private enum EacsAction { SUCCESS, FAILURE, UNKNOWN_STATE, NONE, ERROR }

    private static final class Scenario {
        boolean wrongPin;
        boolean badServerProof;
        boolean mismatchConfig;
        boolean errorConfig;
        boolean noiseInEncryptedPhase;
        EacsAction eacsAction = EacsAction.SUCCESS;
    }

    private static final class RecordingListener implements NearbySession.Listener {
        final String pin;
        final List<NearbySession.ConfigResult> configs = new ArrayList<>();
        final List<String> logs = new ArrayList<>();

        RecordingListener(String pin) {
            this.pin = pin;
        }

        @Override public void log(String message) { logs.add(message); }
        @Override public String requestPin() { return pin; }
        @Override public void onConfig(NearbySession.ConfigResult result) { configs.add(result); }
    }

    private static final class MockPeer {
        final Scenario scenario;
        final PipedInputStream clientIn;
        final PipedOutputStream clientOut;
        final PipedInputStream serverIn;
        final PipedOutputStream serverOut;
        final Thread thread;
        volatile int configCount;
        volatile int eacsCount;
        volatile Throwable protocolError;
        volatile boolean finished;

        MockPeer(Scenario scenario) throws IOException {
            this.scenario = scenario;
            this.serverIn = new PipedInputStream(64 * 1024);
            this.clientOut = new PipedOutputStream(serverIn);
            this.clientIn = new PipedInputStream(64 * 1024);
            this.serverOut = new PipedOutputStream(clientIn);
            this.thread = new Thread(this::runServer, "mock-nearby-peer");
            this.thread.setDaemon(true);
        }

        void start() { thread.start(); }

        void close() {
            try { clientOut.close(); } catch (IOException ignored) { }
            try { clientIn.close(); } catch (IOException ignored) { }
            try { serverIn.close(); } catch (IOException ignored) { }
            try { serverOut.close(); } catch (IOException ignored) { }
        }

        boolean joinAndCheck() throws InterruptedException {
            thread.join(5000);
            if (thread.isAlive()) {
                protocolError = new AssertionError("mock peer thread did not exit");
                return false;
            }
            return protocolError == null;
        }

        private void runServer() {
            try {
                serve();
            } catch (IOException e) {
                // Normal when the test closes the pipe after the client is done.
            } catch (Throwable t) {
                protocolError = t;
            } finally {
                finished = true;
                try { serverOut.close(); } catch (IOException ignored) { }
            }
        }

        private void serve() throws Exception {
            InputStream in = serverIn;
            OutputStream out = serverOut;
            byte[] salt = new byte[16];
            for (int i = 0; i < salt.length; i++) salt[i] = (byte) i;
            String acceptedCode = scenario.wrongPin ? "654321" : "123456";
            BigInteger b = new BigInteger("123456789abcdef", 16);
            BigInteger x = new BigInteger(1, Crypto.sha512(salt, Crypto.sha512(
                    "Pair-Setup".getBytes(StandardCharsets.UTF_8), new byte[]{':'}, acceptedCode.getBytes(StandardCharsets.UTF_8))));
            BigInteger k = new BigInteger(1, Crypto.sha512(Srp.N_BYTES, Srp.padTo384(Srp.G_BYTES)));
            BigInteger B = k.multiply(Srp.G.modPow(x, Srp.N)).add(Srp.G.modPow(b, Srp.N)).mod(Srp.N);
            byte[] bBytes = Srp.minimalUnsigned(B);

            // M1
            FrameCodec.Frame m1 = FrameCodec.readFrame(in);
            if (m1.type != FrameCodec.FRAME_PS_START) throw new AssertionError("M1 frame type " + m1.type);
            Map<Integer, byte[]> m1Tlv = pairingTlv(m1.payload);
            if (!Arrays.equals(m1Tlv.get(6), new byte[]{1})) throw new AssertionError("M1 state");
            if (!Arrays.equals(m1Tlv.get(0), new byte[]{0})) throw new AssertionError("M1 method");
            if (!Arrays.equals(m1Tlv.get(0x13), new byte[]{0x10})) throw new AssertionError("M1 flags");
            if (scenario.wrongPin) {
                // Still send M2; rejection happens at M3.
            }

            // A NOOP and a PS config frame before M2 exercise the client's skip path.
            sendControlNoise(out);

            LinkedHashMap<Integer, byte[]> m2 = new LinkedHashMap<>();
            m2.put(6, new byte[]{2});
            m2.put(2, salt);
            m2.put(3, bBytes);
            m2.put(27, new byte[]{1});
            sendPairTlv(out, m2);

            // M3
            FrameCodec.Frame m3 = FrameCodec.readFrame(in);
            if (m3.type != FrameCodec.FRAME_PS_NEXT) throw new AssertionError("M3 frame type " + m3.type);
            Map<Integer, byte[]> m3Tlv = pairingTlv(m3.payload);
            byte[] aBytes = m3Tlv.get(3);
            byte[] clientProof = m3Tlv.get(4);
            if (aBytes == null || clientProof == null || clientProof.length != 64) throw new AssertionError("M3 fields");
            BigInteger A = new BigInteger(1, aBytes);
            BigInteger u = new BigInteger(1, Crypto.sha512(Srp.padTo384(aBytes), Srp.padTo384(bBytes)));
            BigInteger S = A.multiply(Srp.G.modPow(u.multiply(x), Srp.N)).mod(Srp.N).modPow(b, Srp.N);
            byte[] shared = Crypto.sha512(Srp.minimalUnsigned(S));
            byte[] hn = Crypto.sha512(Srp.N_BYTES);
            byte[] hg = Crypto.sha512(Srp.G_BYTES);
            byte[] mixed = new byte[64];
            for (int i = 0; i < mixed.length; i++) mixed[i] = (byte) (hn[i] ^ hg[i]);
            byte[] expectedClientProof = Crypto.sha512(mixed, Crypto.sha512("Pair-Setup".getBytes(StandardCharsets.UTF_8)),
                    salt, aBytes, bBytes, shared);
            if (!Crypto.constantTimeEquals(expectedClientProof, clientProof)) {
                sendPairError(out, 0x02);
                return;
            }
            byte[] serverProof = Crypto.sha512(aBytes, clientProof, shared);
            if (scenario.badServerProof) serverProof[0] ^= 1;
            LinkedHashMap<Integer, byte[]> m4 = new LinkedHashMap<>();
            m4.put(6, new byte[]{4});
            m4.put(4, serverProof);
            sendPairTlv(out, m4);
            if (scenario.badServerProof) return;

            byte[] serverEncrypt = Crypto.hkdfSha512(shared, null, "ServerEncrypt-main".getBytes(StandardCharsets.UTF_8), 32);
            byte[] serverDecrypt = Crypto.hkdfSha512(shared, null, "ClientEncrypt-main".getBytes(StandardCharsets.UTF_8), 32);
            SessionCipher cipher = new SessionCipher(serverEncrypt, serverDecrypt);

            while (true) {
                Map<Object, Object> msg;
                try {
                    msg = cipher.read(in);
                } catch (EOFException e) {
                    return;
                }
                if (msg == null) return;
                long type = number(msg.get(1L), -1);
                if (type == 2) {
                    Object id = msg.get(3L);
                    if ("_bsCf".equals(id)) {
                        configCount++;
                        long xid = number(msg.get(4L), -1);
                        Map<?, ?> body = (Map<?, ?>) msg.get(2L);
                        if (body == null || number(body.get("NeRDVersionKey"), -1) != 2
                                || !Boolean.TRUE.equals(body.get("NeRDSupportsMessaging"))
                                || !Boolean.TRUE.equals(body.get("NeRDSupportsOOBMessaging"))) {
                            throw new AssertionError("BasicConfig request fields");
                        }
                        if (scenario.noiseInEncryptedPhase) sendControlNoise(out);
                        cipher.write(out, basicConfigResponse(xid));
                    }
                } else if (type == 1 && "osrEventID".equals(msg.get(3L))) {
                    Object body = msg.get(2L);
                    if (body instanceof Map && "NeRDCommandEACS".equals(((Map<?, ?>) body).get("NeRDCommand"))) {
                        eacsCount++;
                        if (eacsCount > 1) throw new AssertionError("client sent more than one EACS");
                        if (scenario.noiseInEncryptedPhase) sendControlNoise(out);
                        switch (scenario.eacsAction) {
                            case SUCCESS:
                                cipher.write(out, stateEvent("NeRDStateEACSSuccess"));
                                break;
                            case FAILURE:
                                cipher.write(out, stateEvent("NeRDStateEACSFailed"));
                                break;
                            case UNKNOWN_STATE:
                                cipher.write(out, stateEvent("NeRDStateUnexpected"));
                                break;
                            case ERROR:
                                cipher.write(out, errorResponse("event rejected"));
                                break;
                            case NONE:
                                return;
                        }
                    }
                }
            }
        }

        private void sendControlNoise(OutputStream out) throws IOException {
            FrameCodec.writeFrame(out, FrameCodec.FRAME_NOOP, new byte[]{9, 9});
            LinkedHashMap<Object, Object> psConfig = new LinkedHashMap<>();
            psConfig.put("_pt", 2L);
            FrameCodec.writeFrame(out, FrameCodec.FRAME_PS_CONFIG, Opack.encode(psConfig));
        }

        private Map<Object, Object> basicConfigResponse(long xid) {
            LinkedHashMap<Object, Object> body = new LinkedHashMap<>();
            body.put("NeRDIntent", "NeRDIntentRecoveryMenu");
            body.put("NeRDVersionKey", scenario.mismatchConfig ? 3L : 2L);
            body.put("NeRDSupportsMessaging", Boolean.TRUE);
            body.put("NeRDSupportsOOBMessaging", Boolean.TRUE);
            body.put("NeRDSupportsEACS", Boolean.FALSE);
            body.put("NeRDSupportsErase", Boolean.TRUE);
            body.put("NeRDEraseEnabled", Boolean.FALSE);
            body.put("NeRDModel", "TestDevice1,1");
            LinkedHashMap<Object, Object> msg = new LinkedHashMap<>();
            if (scenario.errorConfig) {
                msg.put(1L, 3L);
                msg.put(4L, xid);
                msg.put("_ec", 1L);
                msg.put("_em", "config denied");
                return msg;
            }
            msg.put(1L, 3L);
            msg.put(2L, body);
            msg.put(4L, xid);
            return msg;
        }

        private Map<Object, Object> stateEvent(String state) {
            LinkedHashMap<Object, Object> body = new LinkedHashMap<>();
            body.put("NeRDState", state);
            LinkedHashMap<Object, Object> msg = new LinkedHashMap<>();
            msg.put(1L, 1L);
            msg.put(2L, body);
            msg.put(3L, "osrEventID");
            msg.put(4L, 1L);
            return msg;
        }

        private Map<Object, Object> errorResponse(String message) {
            LinkedHashMap<Object, Object> msg = new LinkedHashMap<>();
            msg.put(1L, 3L);
            msg.put("_ec", 1L);
            msg.put("_em", message);
            return msg;
        }

        private void sendPairError(OutputStream out, int code) throws IOException {
            LinkedHashMap<Integer, byte[]> tlv = new LinkedHashMap<>();
            tlv.put(7, new byte[]{(byte) code});
            sendPairTlv(out, tlv);
        }

        private void sendPairTlv(OutputStream out, Map<Integer, byte[]> tlv) throws IOException {
            LinkedHashMap<Object, Object> wrapper = new LinkedHashMap<>();
            wrapper.put("_pd", Tlv8.encode(tlv));
            FrameCodec.writeFrame(out, FrameCodec.FRAME_PS_NEXT, Opack.encode(wrapper));
        }

        private Map<Integer, byte[]> pairingTlv(byte[] payload) throws ProtocolException {
            Object decoded = Opack.decode(payload);
            if (!(decoded instanceof Map)) throw new AssertionError("pairing payload not a map");
            Object pd = ((Map<?, ?>) decoded).get("_pd");
            if (!(pd instanceof byte[])) throw new AssertionError("pairing payload missing _pd");
            return Tlv8.parse((byte[]) pd);
        }
    }

    private static final class SessionCipher {
        final byte[] encryptKey;
        final byte[] decryptKey;
        final byte[] txNonce = new byte[12];
        final byte[] rxNonce = new byte[12];

        SessionCipher(byte[] encryptKey, byte[] decryptKey) {
            this.encryptKey = encryptKey;
            this.decryptKey = decryptKey;
        }

        void write(OutputStream out, Map<Object, Object> message) throws Exception {
            byte[] plaintext = Opack.encode(message);
            byte[] header = FrameCodec.buildHeader(FrameCodec.FRAME_E_OPACK, plaintext.length + Crypto.AUTH_TAG_LENGTH);
            byte[] ciphertext = Crypto.chacha20Poly1305Encrypt(encryptKey, txNonce, header, plaintext);
            out.write(header);
            out.write(ciphertext);
            out.flush();
            Crypto.incrementNonce(txNonce);
        }

        Map<Object, Object> read(InputStream in) throws Exception {
            FrameCodec.Frame frame;
            do {
                frame = FrameCodec.readFrame(in);
            } while (frame.type == FrameCodec.FRAME_NOOP);
            if (frame.type != FrameCodec.FRAME_E_OPACK) throw new AssertionError("unexpected frame 0x" + Integer.toHexString(frame.type));
            byte[] plaintext = Crypto.chacha20Poly1305Decrypt(decryptKey, rxNonce, frame.header, frame.payload);
            Crypto.incrementNonce(rxNonce);
            Object decoded = Opack.decode(plaintext);
            if (!(decoded instanceof Map)) throw new AssertionError("encrypted payload not a map");
            @SuppressWarnings("unchecked")
            Map<Object, Object> map = (Map<Object, Object>) decoded;
            return map;
        }
    }

    private static long number(Object value, long fallback) {
        return value instanceof Number ? ((Number) value).longValue() : fallback;
    }
}
