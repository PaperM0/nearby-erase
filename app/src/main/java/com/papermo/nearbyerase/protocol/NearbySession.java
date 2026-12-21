package com.papermo.nearbyerase.protocol;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One pairing session against a device sitting in Nearby Recovery.
 *
 * <p>Flow: Pair-Setup M1-M4 (SRP-6a, transient) -&gt; HKDF-SHA512 session keys
 * -&gt; ChaCha20-Poly1305 frames -&gt; BasicConfig (read-only) -&gt; optional single
 * EACS event. There is no pair-verify step: the reviewed Apple flow opens the
 * encrypted "main" stream directly from the ephemeral pair-setup session.
 *
 * <p>The class is blocking and meant to run on a worker thread. It never
 * retries an erase command and never sends one unless the BasicConfig gate
 * passed immediately beforehand.
 */
public final class NearbySession {
    public static final int PSM = 0x82;

    private static final int TLV_METHOD = 0;
    private static final int TLV_SALT = 2;
    private static final int TLV_PUBLIC_KEY = 3;
    private static final int TLV_PROOF = 4;
    private static final int TLV_STATE = 6;
    private static final int TLV_ERROR = 7;
    private static final int TLV_PAIRING_FLAGS = 0x13;
    private static final int M1_FLAGS_VALUE = 0x10;

    private static final long MSG_EVENT = 1L;
    private static final long MSG_REQUEST = 2L;
    private static final long MSG_RESPONSE = 3L;

    private static final int MAX_FRAMES_PER_STEP = 64;

    public interface Listener {
        void log(String message);

        /**
         * Runs on the worker thread and blocks until the person enters the
         * six-digit code shown on the target device. Return {@code null} to
         * cancel. The caller must not persist or log the returned code.
         */
        String requestPin();

        /** Called whenever BasicConfig has been read and audited (post-pair and pre-erase). */
        void onConfig(ConfigResult result);
    }

    public static final class ConfigResult {
        public final LinkedHashMap<String, Object> raw;
        public final boolean audited;
        public final List<String> auditReasons;

        ConfigResult(LinkedHashMap<String, Object> raw, boolean audited, List<String> auditReasons) {
            this.raw = raw;
            this.audited = audited;
            this.auditReasons = Collections.unmodifiableList(new ArrayList<>(auditReasons));
        }
    }

    public enum EraseOutcome {
        NOT_SENT,
        REPORTED_SUCCESS,
        REPORTED_FAILURE,
        UNKNOWN
    }

    public static final class EraseResult {
        public final EraseOutcome outcome;
        public final String state;
        public final String message;
        public final boolean commandAttempted;

        EraseResult(EraseOutcome outcome, String state, String message, boolean commandAttempted) {
            this.outcome = outcome;
            this.state = state;
            this.message = message;
            this.commandAttempted = commandAttempted;
        }
    }

    private static final class StreamCipher {
        final byte[] encryptKey;
        final byte[] decryptKey;
        final byte[] txNonce = new byte[Crypto.NONCE_LENGTH];
        final byte[] rxNonce = new byte[Crypto.NONCE_LENGTH];

        StreamCipher(byte[] encryptKey, byte[] decryptKey) {
            this.encryptKey = encryptKey;
            this.decryptKey = decryptKey;
        }
    }

    private final FrameCodecReader reader;
    private final OutputStream output;
    private final Listener listener;
    private final int transactionSeed = new SecureRandom().nextInt() & Integer.MAX_VALUE;
    private int transactionId;
    private StreamCipher cipher;
    private boolean paired;
    private boolean eacsAttempted;

    public NearbySession(InputStream input, OutputStream output, Listener listener) {
        if (input == null || output == null || listener == null) throw new IllegalArgumentException("null argument");
        this.reader = new FrameCodecReader(input);
        this.output = output;
        this.listener = listener;
        this.transactionId = transactionSeed == 0 ? 1 : transactionSeed;
    }

    public boolean isPaired() {
        return paired;
    }

    public boolean isEacsAttempted() {
        return eacsAttempted;
    }

    /**
     * Best-effort zeroization of the derived session keys. Java strings (the
     * six-digit code and the peer proofs) cannot be reliably erased from the
     * heap; callers should close the transport and drop this object promptly.
     */
    public void wipeSecrets() {
        StreamCipher state = cipher;
        if (state != null) {
            Arrays.fill(state.encryptKey, (byte) 0);
            Arrays.fill(state.decryptKey, (byte) 0);
            Arrays.fill(state.txNonce, (byte) 0);
            Arrays.fill(state.rxNonce, (byte) 0);
        }
    }

    /** Pairs and reads BasicConfig. The caller decides whether to keep the session open. */
    public ConfigResult pairAndReadConfig() throws IOException, ProtocolException, GeneralSecurityException {
        if (paired) throw new ProtocolException("当前会话已经配对");
        pairSetup();
        return readBasicConfigAndAudit();
    }

    /**
     * Re-reads and re-audits BasicConfig, then sends exactly one EACS event.
     * Pre-send failures throw; after the write is attempted, transport errors
     * are returned as {@link EraseOutcome#UNKNOWN}, never thrown or retried.
     */
    public EraseResult eraseOnce() throws IOException, ProtocolException, GeneralSecurityException {
        if (!paired || cipher == null) {
            return new EraseResult(EraseOutcome.NOT_SENT, null, "尚未建立配对会话。", false);
        }
        if (eacsAttempted) {
            return new EraseResult(EraseOutcome.NOT_SENT, null, "本次会话已发送过抹除命令，不会重复发送。", false);
        }

        ConfigResult config = readBasicConfigAndAudit();
        if (!config.audited) {
            return new EraseResult(EraseOutcome.NOT_SENT, null,
                    "设备配置与已审阅条件不一致，未发送抹除命令。", false);
        }

        long xid = nextTransactionId();
        LinkedHashMap<Object, Object> command = new LinkedHashMap<>();
        command.put("NeRDCommand", "NeRDCommandEACS");
        LinkedHashMap<Object, Object> message = new LinkedHashMap<>();
        message.put(1L, MSG_EVENT);
        message.put(2L, command);
        message.put(3L, "osrEventID");
        message.put(4L, xid);

        listener.log("正在发送一次性 EACS 抹除命令（不重试、无兜底命令）…");
        eacsAttempted = true;
        try {
            sendEncrypted(message);
        } catch (IOException | GeneralSecurityException | RuntimeException e) {
            return new EraseResult(EraseOutcome.UNKNOWN, null,
                    "写入抹除命令失败，命令可能已经部分或全部送达设备；结果未知，请勿重试。", true);
        }

        listener.log("命令已写入连接，等待设备回报 NeRDState…");
        for (int i = 0; i < MAX_FRAMES_PER_STEP; i++) {
            Map<Object, Object> incoming;
            try {
                incoming = readEncrypted();
            } catch (IOException | GeneralSecurityException | ProtocolException e) {
                return new EraseResult(EraseOutcome.UNKNOWN, null,
                        "等待设备状态时连接中断（" + safeMessage(e) + "）。命令可能已经送达，结果未知，请勿重试。", true);
            }
            if (hasError(incoming)) {
                return new EraseResult(EraseOutcome.REPORTED_FAILURE, null,
                        "设备返回错误，抹除未确认：" + describeError(incoming), true);
            }
            long type = longValue(incoming.get(1L), -1L);
            if (type != MSG_EVENT) continue;
            Object id = incoming.get(3L);
            Object body = incoming.get(2L);
            if (!"osrEventID".equals(id) || !(body instanceof Map)) continue;
            Object stateValue = ((Map<?, ?>) body).get("NeRDState");
            if (!(stateValue instanceof String)) continue;
            String state = (String) stateValue;
            listener.log("设备状态：" + state);
            if ("NeRDStateEACSSuccess".equals(state)) {
                return new EraseResult(EraseOutcome.REPORTED_SUCCESS, state,
                        "设备报告 EACS 标记成功。等待设备重启并完成擦除；最终以设备屏幕与系统版本为准。", true);
            }
            if ("NeRDStateEACSFailed".equals(state)) {
                return new EraseResult(EraseOutcome.REPORTED_FAILURE, state,
                        "设备报告 EACS 失败。未发送任何兜底命令，请停止并记录现象。", true);
            }
            return new EraseResult(EraseOutcome.UNKNOWN, state,
                    "设备返回了未预期的状态：\"" + state + "\"。结果未知，请勿重试。", true);
        }
        return new EraseResult(EraseOutcome.UNKNOWN, null,
                "发送后未在限定帧数内收到设备状态。命令可能已经送达，结果未知，请勿重试。", true);
    }

    private void pairSetup() throws IOException, ProtocolException, GeneralSecurityException {
        LinkedHashMap<Integer, byte[]> m1 = new LinkedHashMap<>();
        m1.put(TLV_METHOD, new byte[]{0});
        m1.put(TLV_STATE, new byte[]{1});
        m1.put(TLV_PAIRING_FLAGS, new byte[]{(byte) M1_FLAGS_VALUE});
        listener.log("正在向目标设备发起配对请求…");
        sendPairTlv(FrameCodec.FRAME_PS_START, m1);

        Map<Integer, byte[]> m2 = readPairTlv(2);
        byte[] salt = m2.get(TLV_SALT);
        byte[] serverB = m2.get(TLV_PUBLIC_KEY);
        if (salt == null || salt.length == 0 || serverB == null || serverB.length == 0) {
            throw new ProtocolException("设备没有返回有效的配对参数（salt / 公钥）。");
        }
        listener.log("目标设备应已显示六位验证码，请查看设备屏幕。");
        String code = listener.requestPin();
        if (code == null) throw new ProtocolException("已取消配对。");
        if (!code.matches("[0-9]{6}")) throw new ProtocolException("验证码格式不对：需要 6 位数字。");

        listener.log("正在验证六位验证码…");
        Srp.ClientKeys keys;
        try {
            keys = Srp.compute(salt, serverB, code);
        } catch (RuntimeException e) {
            throw new ProtocolException("SRP 计算失败：" + safeMessage(e), e);
        }

        LinkedHashMap<Integer, byte[]> m3 = new LinkedHashMap<>();
        m3.put(TLV_STATE, new byte[]{3});
        m3.put(TLV_PUBLIC_KEY, keys.clientPublicA);
        m3.put(TLV_PROOF, keys.clientProof);
        sendPairTlv(FrameCodec.FRAME_PS_NEXT, m3);

        Map<Integer, byte[]> m4 = readPairTlv(4);
        byte[] serverProof = m4.get(TLV_PROOF);
        if (serverProof == null || serverProof.length != 64) {
            throw new ProtocolException("设备没有返回有效的配对证明。");
        }
        if (!Crypto.constantTimeEquals(serverProof, keys.expectedServerProof)) {
            throw new ProtocolException("验证码不正确，或设备拒绝了本次配对。请核对屏幕上的六位数字；多次失败会触发限流。");
        }

        byte[] encryptKey = Crypto.hkdfSha512(keys.sharedSecret, null,
                "ClientEncrypt-main".getBytes(StandardCharsets.UTF_8), Crypto.KEY_LENGTH);
        byte[] decryptKey = Crypto.hkdfSha512(keys.sharedSecret, null,
                "ServerEncrypt-main".getBytes(StandardCharsets.UTF_8), Crypto.KEY_LENGTH);
        keys.wipe();
        cipher = new StreamCipher(encryptKey, decryptKey);
        paired = true;
        listener.log("配对成功，加密会话已建立。");
    }

    private ConfigResult readBasicConfigAndAudit() throws IOException, ProtocolException, GeneralSecurityException {
        long xid = nextTransactionId();
        LinkedHashMap<Object, Object> clientConfig = new LinkedHashMap<>();
        clientConfig.put("NeRDVersionKey", 2L);
        clientConfig.put("NeRDSupportsMessaging", Boolean.TRUE);
        clientConfig.put("NeRDSupportsOOBMessaging", Boolean.TRUE);
        LinkedHashMap<Object, Object> message = new LinkedHashMap<>();
        message.put(1L, MSG_REQUEST);
        message.put(2L, clientConfig);
        message.put(3L, "_bsCf");
        message.put(4L, xid);
        listener.log("正在读取 BasicConfig（只读，不会抹除）…");
        sendEncrypted(message);

        for (int i = 0; i < MAX_FRAMES_PER_STEP; i++) {
            Map<Object, Object> incoming = readEncrypted();
            if (hasError(incoming)) throw new ProtocolException("设备拒绝了配置读取：" + describeError(incoming));
            long type = longValue(incoming.get(1L), -1L);
            long id = longValue(incoming.get(4L), -1L);
            if (type != MSG_RESPONSE || id != xid) continue;
            Object body = incoming.get(2L);
            if (!(body instanceof Map)) throw new ProtocolException("设备返回的 BasicConfig 格式不对。");
            LinkedHashMap<String, Object> raw = BasicConfig.stringKeyed((Map<?, ?>) body);
            List<String> reasons = BasicConfig.auditReasons(raw);
            listener.log(reasons.isEmpty()
                    ? "BasicConfig 校验通过：符合已审阅的恢复菜单配置。"
                    : "BasicConfig 校验未通过：" + String.join("；", reasons));
            ConfigResult result = new ConfigResult(raw, reasons.isEmpty(), reasons);
            listener.onConfig(result);
            return result;
        }
        throw new ProtocolException("没有收到 BasicConfig 响应。");
    }

    private void sendPairTlv(int frameType, Map<Integer, byte[]> tlv) throws IOException {
        LinkedHashMap<Object, Object> wrapper = new LinkedHashMap<>();
        wrapper.put("_pd", Tlv8.encode(tlv));
        FrameCodec.writeFrame(output, frameType, Opack.encode(wrapper));
    }

    private Map<Integer, byte[]> readPairTlv(int expectedState) throws IOException, ProtocolException {
        for (int i = 0; i < MAX_FRAMES_PER_STEP; i++) {
            FrameCodec.Frame frame = reader.readFrame();
            if (frame.type == FrameCodec.FRAME_NOOP || frame.type == FrameCodec.FRAME_PS_CONFIG) continue;
            if (frame.type != FrameCodec.FRAME_PS_NEXT) {
                throw new ProtocolException("配对阶段收到意外帧类型 0x" + Integer.toHexString(frame.type) + "。");
            }
            Object decoded = Opack.decode(frame.payload);
            if (!(decoded instanceof Map)) throw new ProtocolException("配对响应不是有效的 OPACK 字典。");
            Map<?, ?> wrapper = (Map<?, ?>) decoded;
            if (hasError(wrapper)) throw new ProtocolException("设备拒绝了配对：" + describeError(wrapper));
            Object pd = wrapper.get("_pd");
            if (!(pd instanceof byte[])) throw new ProtocolException("配对响应缺少 _pd 数据。");
            Map<Integer, byte[]> tlv = Tlv8.parse((byte[]) pd);
            byte[] error = tlv.get(TLV_ERROR);
            if (error != null) throw new ProtocolException(pairingError(error.length > 0 ? (error[0] & 0xFF) : 0x01));
            byte[] state = tlv.get(TLV_STATE);
            if (state == null || state.length != 1 || (state[0] & 0xFF) != expectedState) {
                throw new ProtocolException("配对步骤顺序不对（期望步骤 " + expectedState + "）。");
            }
            return tlv;
        }
        throw new ProtocolException("配对过程没有收到设备响应。");
    }

    private void sendEncrypted(Map<Object, Object> message) throws IOException, GeneralSecurityException, ProtocolException {
        if (cipher == null) throw new ProtocolException("加密会话尚未建立。");
        byte[] plaintext = Opack.encode(message);
        byte[] header = FrameCodec.buildHeader(FrameCodec.FRAME_E_OPACK, plaintext.length + Crypto.AUTH_TAG_LENGTH);
        byte[] ciphertext = Crypto.chacha20Poly1305Encrypt(cipher.encryptKey, cipher.txNonce, header, plaintext);
        output.write(header);
        output.write(ciphertext);
        output.flush();
        Crypto.incrementNonce(cipher.txNonce);
    }

    private Map<Object, Object> readEncrypted() throws IOException, ProtocolException, GeneralSecurityException {
        if (cipher == null) throw new ProtocolException("加密会话尚未建立。");
        // The reference C receiver skips both NOOP and late PS_CONFIG frames,
        // but only for a bounded number of reads before giving up.
        FrameCodec.Frame frame = null;
        for (int i = 0; i < MAX_FRAMES_PER_STEP; i++) {
            FrameCodec.Frame candidate = reader.readFrame();
            if (candidate.type == FrameCodec.FRAME_NOOP || candidate.type == FrameCodec.FRAME_PS_CONFIG) continue;
            frame = candidate;
            break;
        }
        if (frame == null) throw new ProtocolException("设备只发送了空帧，未收到加密响应。");
        if (frame.type != FrameCodec.FRAME_E_OPACK) {
            throw new ProtocolException("加密阶段收到意外帧类型 0x" + Integer.toHexString(frame.type) + "。");
        }
        byte[] plaintext;
        try {
            plaintext = Crypto.chacha20Poly1305Decrypt(cipher.decryptKey, cipher.rxNonce, frame.header, frame.payload);
        } catch (GeneralSecurityException e) {
            throw new ProtocolException("加密帧校验失败：会话密钥不匹配、数据被篡改或连接已失效。", e);
        }
        Crypto.incrementNonce(cipher.rxNonce);
        Object decoded = Opack.decode(plaintext);
        if (!(decoded instanceof Map)) throw new ProtocolException("加密消息不是有效的 OPACK 字典。");
        @SuppressWarnings("unchecked")
        Map<Object, Object> result = (Map<Object, Object>) decoded;
        return result;
    }

    private long nextTransactionId() {
        transactionId = (transactionId + 1) & Integer.MAX_VALUE;
        if (transactionId == 0) transactionId = 1;
        return transactionId;
    }

    private static boolean hasError(Map<?, ?> map) {
        return map != null && (map.containsKey("_ec") || map.containsKey("_em"));
    }

    private static String describeError(Map<?, ?> map) {
        Object code = map.get("_ec");
        Object message = map.get("_em");
        StringBuilder out = new StringBuilder();
        if (code != null) out.append("错误码 ").append(BasicConfig.describe(code));
        if (message != null) {
            if (out.length() > 0) out.append("，");
            out.append("信息 ").append(BasicConfig.describe(message));
        }
        return out.length() == 0 ? "未知错误" : out.toString();
    }

    private static String pairingError(int code) {
        String reason;
        switch (code) {
            case 0x01: reason = "未知配对错误"; break;
            case 0x02: reason = "验证码不正确"; break;
            case 0x03: reason = "尝试次数过多，设备要求稍后再试"; break;
            case 0x04: reason = "设备已达到最大配对数量"; break;
            case 0x05: reason = "验证码尝试次数已达上限"; break;
            case 0x06: reason = "设备当前不可配对"; break;
            case 0x07: reason = "设备繁忙，请稍后再试"; break;
            default: reason = "配对失败"; break;
        }
        return reason + "（配对错误码 " + code + "）。没有发送任何抹除命令。";
    }

    private static long longValue(Object value, long fallback) {
        return value instanceof Number ? ((Number) value).longValue() : fallback;
    }

    private static String safeMessage(Throwable e) {
        String message = e == null ? null : e.getMessage();
        return message == null || message.isEmpty() ? e.getClass().getSimpleName() : message;
    }

    /** Small wrapper so the session can read frames from an InputStream. */
    private static final class FrameCodecReader {
        private final InputStream input;

        FrameCodecReader(InputStream input) {
            this.input = input;
        }

        FrameCodec.Frame readFrame() throws IOException, ProtocolException {
            return FrameCodec.readFrame(input);
        }
    }
}
