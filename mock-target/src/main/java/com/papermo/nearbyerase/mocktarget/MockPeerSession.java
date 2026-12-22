package com.papermo.nearbyerase.mocktarget;

import com.papermo.nearbyerase.protocol.Crypto;
import com.papermo.nearbyerase.protocol.FrameCodec;
import com.papermo.nearbyerase.protocol.Hex;
import com.papermo.nearbyerase.protocol.Opack;
import com.papermo.nearbyerase.protocol.ProtocolException;
import com.papermo.nearbyerase.protocol.Srp;
import com.papermo.nearbyerase.protocol.Tlv8;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Apple-side Pair-Setup (SRP server), encrypted stream, BasicConfig and EACS
 * responder for one mock-target connection.
 *
 * <p>This is a port of the {@code MockPeer} used by
 * {@code tools/ProtocolSelfTest.java}, with the BasicConfig / EACS scenarios
 * exposed through {@link MockScenarios}. It uses only the shared protocol
 * classes and has no Android dependency, so it also runs in the JVM loopback
 * test under {@code mock-target/tools}.
 *
 * <p>The fixed code is {@value #FIXED_PIN}. This is a test aid, not a secure
 * Apple device emulator.
 */
public final class MockPeerSession {
    /** The six-digit Pair-Setup code the mock target accepts. */
    public static final String FIXED_PIN = "123456";

    /** H("Pair-Setup"), used once in the client-proof hash. */
    private static final byte[] PAIR_SETUP_HASH = Crypto.sha512(Srp.USERNAME);

    public interface Listener {
        /** Called from the session thread. */
        void log(String message);

        /** Called from the session thread for every EACS command received. */
        void onEacsReceived(int sessionCount);
    }

    private final InputStream input;
    private final OutputStream output;
    private final MockScenarios.Config config;
    private final MockScenarios.EacsAction eacsAction;
    private final Listener listener;
    private final CipherState cipher = new CipherState();
    private int eacsCount;

    public MockPeerSession(InputStream input, OutputStream output,
                           MockScenarios.Config config, MockScenarios.EacsAction eacsAction,
                           Listener listener) {
        if (input == null || output == null || config == null || eacsAction == null || listener == null) {
            throw new IllegalArgumentException("null argument");
        }
        this.input = input;
        this.output = output;
        this.config = config;
        this.eacsAction = eacsAction;
        this.listener = listener;
    }

    /** Runs the whole connection on the calling thread and never throws. */
    public void run() {
        try {
            serve();
        } catch (EOFException e) {
            listener.log("客户端关闭了连接（EOF）。");
        } catch (IOException e) {
            // Closing the socket from Stop() also lands here; keep it short.
            listener.log("连接结束：" + safeMessage(e));
        } catch (ProtocolException | GeneralSecurityException e) {
            listener.log("协议/加密错误，关闭会话：" + safeMessage(e));
        } catch (RuntimeException e) {
            listener.log("会话异常，关闭连接：" + e);
        } finally {
            cipher.wipe();
        }
    }

    private void serve() throws IOException, ProtocolException, GeneralSecurityException {
        // ---- M1 -----------------------------------------------------------------
        FrameCodec.Frame m1 = FrameCodec.readFrame(input);
        if (m1.type != FrameCodec.FRAME_PS_START) {
            throw new ProtocolException("M1 帧类型应为 2，实际为 " + m1.type);
        }
        Map<Integer, byte[]> m1Tlv = pairingTlv(m1.payload);
        if (!tlvEquals(m1Tlv, 6, 1) || !tlvEquals(m1Tlv, 0, 0) || !tlvEquals(m1Tlv, 0x13, 0x10)) {
            listener.log("M1 校验失败：期望 state=1、method=0、tag 0x13=0x10，实际 "
                    + "state=" + hexOrNull(m1Tlv.get(6))
                    + " method=" + hexOrNull(m1Tlv.get(0))
                    + " flags=" + hexOrNull(m1Tlv.get(0x13)));
            sendPairError(0x01);
            return;
        }
        listener.log("收到 M1：state=1、method=0、flags=0x10，校验通过。");

        // ---- SRP server parameters and M2 --------------------------------------
        byte[] salt = Crypto.randomBytes(16);
        BigInteger serverPrivateB = new BigInteger(1, Crypto.randomBytes(32));
        if (serverPrivateB.signum() == 0) serverPrivateB = BigInteger.ONE;

        byte[] inner = Crypto.sha512(Srp.USERNAME, new byte[]{':'}, FIXED_PIN.getBytes(StandardCharsets.UTF_8));
        BigInteger x = new BigInteger(1, Crypto.sha512(salt, inner));
        BigInteger k = new BigInteger(1, Crypto.sha512(Srp.N_BYTES, Srp.padTo384(Srp.G_BYTES)));
        BigInteger serverPublicB = k.multiply(Srp.G.modPow(x, Srp.N))
                .add(Srp.G.modPow(serverPrivateB, Srp.N))
                .mod(Srp.N);
        byte[] serverPublicBytes = Srp.minimalUnsigned(serverPublicB);

        // Same "skip test" frames the reference MockPeer sends before M2.
        FrameCodec.writeFrame(output, FrameCodec.FRAME_NOOP, new byte[]{9, 9});
        LinkedHashMap<Object, Object> psConfig = new LinkedHashMap<>();
        psConfig.put("_pt", 2L);
        FrameCodec.writeFrame(output, FrameCodec.FRAME_PS_CONFIG, Opack.encode(psConfig));

        LinkedHashMap<Integer, byte[]> m2 = new LinkedHashMap<>();
        m2.put(6, new byte[]{2});
        m2.put(2, salt);
        m2.put(3, serverPublicBytes);
        m2.put(27, new byte[]{1});
        sendPairTlv(m2);
        listener.log("已发送 NOOP + PS_CONFIG，以及 M2（salt=" + Hex.encode(salt)
                + "，B=" + Hex.shortEncode(serverPublicBytes, 8) + "）。");

        // ---- M3 -----------------------------------------------------------------
        FrameCodec.Frame m3 = FrameCodec.readFrame(input);
        if (m3.type != FrameCodec.FRAME_PS_NEXT) {
            throw new ProtocolException("M3 帧类型应为 3，实际为 " + m3.type);
        }
        Map<Integer, byte[]> m3Tlv = pairingTlv(m3.payload);
        byte[] aBytes = m3Tlv.get(3);
        byte[] clientProof = m3Tlv.get(4);
        if (aBytes == null || aBytes.length == 0 || clientProof == null || clientProof.length != 64) {
            listener.log("M3 字段无效：A=" + hexOrNull(aBytes)
                    + "，clientProof=" + (clientProof == null ? "null" : clientProof.length + " bytes"));
            sendPairError(0x01);
            return;
        }

        // Shared secret S = (A * g^(u*x))^b mod N; session key K = SHA512(S).
        BigInteger A = new BigInteger(1, aBytes);
        BigInteger u = new BigInteger(1, Crypto.sha512(Srp.padTo384(aBytes), Srp.padTo384(serverPublicBytes)));
        BigInteger sharedBase = A.multiply(Srp.G.modPow(u.multiply(x), Srp.N)).mod(Srp.N);
        BigInteger S = sharedBase.modPow(serverPrivateB, Srp.N);
        if (S.signum() == 0) {
            listener.log("SRP 共享密钥退化，拒绝配对。");
            sendPairError(0x01);
            return;
        }
        byte[] sharedSecret = Crypto.sha512(Srp.minimalUnsigned(S));

        byte[] hn = Crypto.sha512(Srp.N_BYTES);
        byte[] hg = Crypto.sha512(Srp.G_BYTES);
        byte[] mixed = new byte[64];
        for (int i = 0; i < mixed.length; i++) mixed[i] = (byte) (hn[i] ^ hg[i]);

        byte[] expectedClientProof = Crypto.sha512(mixed, PAIR_SETUP_HASH, salt, aBytes,
                serverPublicBytes, sharedSecret);
        if (!Crypto.constantTimeEquals(expectedClientProof, clientProof)) {
            Arrays.fill(sharedSecret, (byte) 0);
            listener.log("M3 验证码校验失败（客户端证明不匹配），回配对错误 0x02 并结束。");
            sendPairError(0x02);
            return;
        }

        byte[] serverProof = Crypto.sha512(aBytes, clientProof, sharedSecret);
        LinkedHashMap<Integer, byte[]> m4 = new LinkedHashMap<>();
        m4.put(6, new byte[]{4});
        m4.put(4, serverProof);
        sendPairTlv(m4);
        listener.log("M3 通过，已发送 M4（serverProof=" + Hex.shortEncode(serverProof, 8) + "）。");

        // ---- Session keys (opposite directions from the client) ----------------
        byte[] serverEncrypt = Crypto.hkdfSha512(sharedSecret, null,
                "ServerEncrypt-main".getBytes(StandardCharsets.UTF_8), Crypto.KEY_LENGTH);
        byte[] serverDecrypt = Crypto.hkdfSha512(sharedSecret, null,
                "ClientEncrypt-main".getBytes(StandardCharsets.UTF_8), Crypto.KEY_LENGTH);
        Arrays.fill(sharedSecret, (byte) 0);
        cipher.setKeys(serverEncrypt, serverDecrypt);
        listener.log("配对成功，加密会话已建立（ServerEncrypt-main / ClientEncrypt-main）。");

        // ---- Encrypted messages -------------------------------------------------
        while (true) {
            FrameCodec.Frame frame = FrameCodec.readFrame(input);
            if (frame.type == FrameCodec.FRAME_NOOP || frame.type == FrameCodec.FRAME_PS_CONFIG) {
                listener.log("加密阶段忽略帧类型 " + frame.type + "。");
                continue;
            }
            if (frame.type != FrameCodec.FRAME_E_OPACK) {
                listener.log("加密阶段收到未处理的帧类型 " + frame.type + "，已忽略。");
                continue;
            }
            byte[] plaintext;
            try {
                plaintext = Crypto.chacha20Poly1305Decrypt(cipher.decryptKey, cipher.rxNonce,
                        frame.header, frame.payload);
            } catch (GeneralSecurityException e) {
                throw new GeneralSecurityException("加密帧校验失败（nonce 不同步、密钥不匹配或数据被篡改）", e);
            }
            Crypto.incrementNonce(cipher.rxNonce);
            Object decoded = Opack.decode(plaintext);
            if (!(decoded instanceof Map)) {
                listener.log("加密消息不是 OPACK 字典，已忽略。");
                continue;
            }
            @SuppressWarnings("unchecked")
            Map<Object, Object> message = (Map<Object, Object>) decoded;
            if (!handleEncryptedMessage(message)) {
                listener.log("按场景主动关闭连接。");
                return;
            }
        }
    }

    /** Handles one decrypted message. Returns false when the connection should close. */
    private boolean handleEncryptedMessage(Map<Object, Object> message)
            throws IOException, GeneralSecurityException {
        long type = number(message.get(1L), -1L);
        Object id = message.get(3L);
        Object body = message.get(2L);

        if (type == 2L && "_bsCf".equals(id)) {
            long xid = number(message.get(4L), 0L);
            listener.log("收到 BasicConfig 请求（xid=" + xid + "），配置场景=" + config.label
                    + "（" + config.description + "）。");
            sendEncrypted(basicConfigResponse(xid));
            listener.log("已发送 BasicConfig 响应（xid=" + xid + "，场景=" + config.label + "）。");
            return true;
        }

        if (type == 1L && "osrEventID".equals(id) && body instanceof Map
                && "NeRDCommandEACS".equals(((Map<?, ?>) body).get("NeRDCommand"))) {
            eacsCount++;
            listener.onEacsReceived(eacsCount);
            listener.log("收到 EACS 命令（本会话第 " + eacsCount + " 次），EACS 场景="
                    + eacsAction.label + "（" + eacsAction.description + "）。");
            if (eacsCount > 1) {
                listener.log("注意：同一会话收到多次 EACS；真实客户端应每会话只发一次。");
            }
            switch (eacsAction) {
                case SUCCESS:
                    sendEncrypted(stateEvent("NeRDStateEACSSuccess"));
                    listener.log("已回报 NeRDStateEACSSuccess（mock 成功标记，不代表真实擦除）。");
                    return true;
                case FAILED:
                    sendEncrypted(stateEvent("NeRDStateEACSFailed"));
                    listener.log("已回报 NeRDStateEACSFailed。");
                    return true;
                case UNEXPECTED:
                    sendEncrypted(stateEvent("NeRDStateUnexpected"));
                    listener.log("已回报 NeRDStateUnexpected。");
                    return true;
                case DROP:
                    listener.log("Drop 场景：不发送任何状态，直接断开连接。");
                    return false;
                case ERROR:
                    sendEncrypted(errorResponse(1L, "mock rejected"));
                    listener.log("已发送加密错误响应 {_ec:1, _em:\"mock rejected\"}。");
                    return true;
                default:
                    listener.log("未知 EACS 场景：" + eacsAction + "。");
                    return true;
            }
        }

        listener.log("收到未处理的加密消息：type=" + type + "，id=" + id
                + (body instanceof Map ? "，body 键数=" + ((Map<?, ?>) body).size() : "") + "。");
        return true;
    }

    private Map<Object, Object> basicConfigResponse(long xid) {
        LinkedHashMap<Object, Object> body = new LinkedHashMap<>();
        body.put("NeRDIntent", "NeRDIntentRecoveryMenu");
        body.put("NeRDVersionKey", config == MockScenarios.Config.VERSION_3 ? 3L : 2L);
        body.put("NeRDSupportsMessaging", Boolean.TRUE);
        if (config != MockScenarios.Config.MISSING_OOB) {
            body.put("NeRDSupportsOOBMessaging", Boolean.TRUE);
        }
        body.put("NeRDSupportsEACS", config == MockScenarios.Config.EACS_TRUE);
        body.put("NeRDSupportsErase", Boolean.TRUE);
        body.put("NeRDEraseEnabled", Boolean.FALSE);
        body.put("NeRDModel", "MockTarget");

        LinkedHashMap<Object, Object> message = new LinkedHashMap<>();
        message.put(1L, 3L);
        message.put(2L, body);
        message.put(4L, xid);
        return message;
    }

    private Map<Object, Object> stateEvent(String state) {
        LinkedHashMap<Object, Object> body = new LinkedHashMap<>();
        body.put("NeRDState", state);
        LinkedHashMap<Object, Object> message = new LinkedHashMap<>();
        message.put(1L, 1L);
        message.put(2L, body);
        message.put(3L, "osrEventID");
        message.put(4L, 1L);
        return message;
    }

    private Map<Object, Object> errorResponse(long code, String text) {
        LinkedHashMap<Object, Object> message = new LinkedHashMap<>();
        message.put(1L, 3L);
        message.put("_ec", code);
        message.put("_em", text);
        return message;
    }

    private void sendEncrypted(Map<Object, Object> message) throws IOException, GeneralSecurityException {
        byte[] plaintext = Opack.encode(message);
        byte[] header = FrameCodec.buildHeader(FrameCodec.FRAME_E_OPACK,
                plaintext.length + Crypto.AUTH_TAG_LENGTH);
        byte[] ciphertext = Crypto.chacha20Poly1305Encrypt(cipher.encryptKey, cipher.txNonce,
                header, plaintext);
        output.write(header);
        output.write(ciphertext);
        output.flush();
        Crypto.incrementNonce(cipher.txNonce);
    }

    private void sendPairError(int code) throws IOException {
        LinkedHashMap<Integer, byte[]> tlv = new LinkedHashMap<>();
        tlv.put(7, new byte[]{(byte) code});
        sendPairTlv(tlv);
    }

    private void sendPairTlv(Map<Integer, byte[]> tlv) throws IOException {
        LinkedHashMap<Object, Object> wrapper = new LinkedHashMap<>();
        wrapper.put("_pd", Tlv8.encode(tlv));
        FrameCodec.writeFrame(output, FrameCodec.FRAME_PS_NEXT, Opack.encode(wrapper));
    }

    private Map<Integer, byte[]> pairingTlv(byte[] payload) throws ProtocolException {
        Object decoded = Opack.decode(payload);
        if (!(decoded instanceof Map)) {
            throw new ProtocolException("配对消息不是有效的 OPACK 字典");
        }
        Object pd = ((Map<?, ?>) decoded).get("_pd");
        if (!(pd instanceof byte[])) {
            throw new ProtocolException("配对消息缺少 _pd 数据");
        }
        return Tlv8.parse((byte[]) pd);
    }

    private static boolean tlvEquals(Map<Integer, byte[]> tlv, int type, int value) {
        byte[] data = tlv.get(type);
        return data != null && data.length == 1 && (data[0] & 0xFF) == value;
    }

    private static String hexOrNull(byte[] value) {
        return value == null ? "null" : Hex.shortEncode(value, 16);
    }

    private static long number(Object value, long fallback) {
        return value instanceof Number ? ((Number) value).longValue() : fallback;
    }

    private static String safeMessage(Throwable e) {
        String message = e == null ? null : e.getMessage();
        return message == null || message.isEmpty() ? e.getClass().getSimpleName() : message;
    }

    /** Per-connection key and nonce state; server and client counters are independent. */
    private static final class CipherState {
        byte[] encryptKey;
        byte[] decryptKey;
        final byte[] txNonce = new byte[Crypto.NONCE_LENGTH];
        final byte[] rxNonce = new byte[Crypto.NONCE_LENGTH];

        void setKeys(byte[] encryptKey, byte[] decryptKey) {
            this.encryptKey = encryptKey;
            this.decryptKey = decryptKey;
        }

        void wipe() {
            if (encryptKey != null) Arrays.fill(encryptKey, (byte) 0);
            if (decryptKey != null) Arrays.fill(decryptKey, (byte) 0);
            Arrays.fill(txNonce, (byte) 0);
            Arrays.fill(rxNonce, (byte) 0);
        }
    }
}
