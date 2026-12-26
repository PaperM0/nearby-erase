import Foundation

/// One pairing session against a device sitting in Nearby Recovery.
///
/// Flow: Pair-Setup M1-M4 (SRP-6a, transient) -> HKDF-SHA512 session keys ->
/// ChaCha20-Poly1305 frames -> BasicConfig (read-only) -> optional single EACS
/// event. There is no pair-verify step: the reviewed Apple flow opens the
/// encrypted "main" stream directly from the ephemeral pair-setup session.
///
/// The class is blocking and meant to run on a worker thread. It never retries
/// an erase command and never sends one unless the BasicConfig gate passed
/// immediately beforehand.
public final class NearbySession {
    public static let psm = 0x82

    private static let tlvMethod = 0
    private static let tlvSalt = 2
    private static let tlvPublicKey = 3
    private static let tlvProof = 4
    private static let tlvState = 6
    private static let tlvError = 7
    private static let tlvPairingFlags = 0x13
    private static let m1FlagsValue = 0x10

    private static let msgEvent: Int64 = 1
    private static let msgRequest: Int64 = 2
    private static let msgResponse: Int64 = 3

    private static let maxFramesPerStep = 64

    public protocol Listener: AnyObject {
        func log(_ message: String)

        /// Runs on the worker thread and blocks until the person enters the
        /// six-digit code shown on the target device. Return nil to cancel.
        /// The caller must not persist or log the returned code.
        func requestPin() -> String?

        /// Called whenever BasicConfig has been read and audited (post-pair and pre-erase).
        func onConfig(_ result: ConfigResult)
    }

    public struct ConfigResult {
        public let raw: OpackMap
        public let audited: Bool
        public let auditReasons: [String]

        init(raw: OpackMap, audited: Bool, auditReasons: [String]) {
            self.raw = raw
            self.audited = audited
            self.auditReasons = auditReasons
        }
    }

    public enum EraseOutcome {
        case notSent
        case reportedSuccess
        case reportedFailure
        case unknown
    }

    public struct EraseResult {
        public let outcome: EraseOutcome
        public let state: String?
        public let message: String
        public let commandAttempted: Bool

        init(outcome: EraseOutcome, state: String?, message: String, commandAttempted: Bool) {
            self.outcome = outcome
            self.state = state
            self.message = message
            self.commandAttempted = commandAttempted
        }
    }

    private final class StreamCipher {
        var encryptKey: Data
        var decryptKey: Data
        var txNonce = Data(count: Crypto.nonceLength)
        var rxNonce = Data(count: Crypto.nonceLength)

        init(encryptKey: Data, decryptKey: Data) {
            self.encryptKey = encryptKey
            self.decryptKey = decryptKey
        }
    }

    private let reader: ByteReader
    private let writer: ByteWriter
    private let listener: Listener
    private let transactionSeed: Int
    private var transactionId: Int
    private var cipher: StreamCipher?
    private var paired = false
    private var eacsAttempted = false

    public init(reader: ByteReader, writer: ByteWriter, listener: Listener) {
        self.reader = reader
        self.writer = writer
        self.listener = listener
        self.transactionSeed = Int.random(in: 0...Int(Int32.max))
        self.transactionId = transactionSeed == 0 ? 1 : transactionSeed
    }

    public var isPaired: Bool { paired }

    public var isEacsAttempted: Bool { eacsAttempted }

    /// Best-effort zeroization of the derived session keys. Swift strings (the
    /// six-digit code and the peer proofs) cannot be reliably erased from the
    /// heap; callers should close the transport and drop this object promptly.
    public func wipeSecrets() {
        guard let state = cipher else { return }
        Self.zero(&state.encryptKey)
        Self.zero(&state.decryptKey)
        Self.zero(&state.txNonce)
        Self.zero(&state.rxNonce)
    }

    private static func zero(_ data: inout Data) {
        data.withUnsafeMutableBytes { buffer in
            guard let base = buffer.baseAddress, buffer.count > 0 else { return }
            memset(base, 0, buffer.count)
        }
    }

    /// Pairs and reads BasicConfig. The caller decides whether to keep the session open.
    public func pairAndReadConfig() throws -> ConfigResult {
        if paired { throw ProtocolError("当前会话已经配对") }
        try pairSetup()
        return try readBasicConfigAndAudit()
    }

    /// Re-reads and re-audits BasicConfig, then sends exactly one EACS event.
    /// Pre-send failures throw; after the write is attempted, transport errors
    /// are returned as `.unknown`, never thrown or retried.
    public func eraseOnce() throws -> EraseResult {
        guard paired, cipher != nil else {
            return EraseResult(outcome: .notSent, state: nil, message: "尚未建立配对会话。", commandAttempted: false)
        }
        if eacsAttempted {
            return EraseResult(outcome: .notSent, state: nil, message: "本次会话已发送过抹除命令，不会重复发送。", commandAttempted: false)
        }

        let config = try readBasicConfigAndAudit()
        if !config.audited {
            return EraseResult(outcome: .notSent, state: nil,
                               message: "设备配置与已审阅条件不一致，未发送抹除命令。", commandAttempted: false)
        }

        let xid = nextTransactionId()
        var command = OpackMap()
        command.put(.string("NeRDCommand"), .string("NeRDCommandEACS"))
        var message = OpackMap()
        message.put(.int(1), .int(Self.msgEvent))
        message.put(.int(2), .map(command))
        message.put(.int(3), .string("osrEventID"))
        message.put(.int(4), .int(xid))

        listener.log("正在发送一次性 EACS 抹除命令（不重试、无兜底命令）…")
        eacsAttempted = true
        do {
            try sendEncrypted(message)
        } catch {
            return EraseResult(outcome: .unknown, state: nil,
                               message: "写入抹除命令失败，命令可能已经部分或全部送达设备；结果未知，请勿重试。",
                               commandAttempted: true)
        }

        listener.log("命令已写入连接，等待设备回报 NeRDState…")
        for _ in 0..<Self.maxFramesPerStep {
            let incoming: OpackMap
            do {
                incoming = try readEncrypted()
            } catch {
                return EraseResult(outcome: .unknown, state: nil,
                                   message: "等待设备状态时连接中断（\(errorMessage(error))）。命令可能已经送达，结果未知，请勿重试。",
                                   commandAttempted: true)
            }
            if Self.hasError(incoming) {
                return EraseResult(outcome: .reportedFailure, state: nil,
                                   message: "设备返回错误，抹除未确认：\(Self.describeError(incoming))",
                                   commandAttempted: true)
            }
            let type = Self.longValue(incoming.get(.int(1)), -1)
            if type != Self.msgEvent { continue }
            let id = incoming.get(.int(3))
            let body = incoming.get(.int(2))
            guard id == .string("osrEventID"), case .map(let bodyMap)? = body else { continue }
            guard case .string(let state)? = bodyMap.get(.string("NeRDState")) else { continue }
            listener.log("设备状态：\(state)")
            if state == "NeRDStateEACSSuccess" {
                return EraseResult(outcome: .reportedSuccess, state: state,
                                   message: "设备报告 EACS 标记成功。等待设备重启并完成擦除；最终以设备屏幕与系统版本为准。",
                                   commandAttempted: true)
            }
            if state == "NeRDStateEACSFailed" {
                return EraseResult(outcome: .reportedFailure, state: state,
                                   message: "设备报告 EACS 失败。未发送任何兜底命令，请停止并记录现象。",
                                   commandAttempted: true)
            }
            return EraseResult(outcome: .unknown, state: state,
                               message: "设备返回了未预期的状态：\"\(state)\"。结果未知，请勿重试。",
                               commandAttempted: true)
        }
        return EraseResult(outcome: .unknown, state: nil,
                           message: "发送后未在限定帧数内收到设备状态。命令可能已经送达，结果未知，请勿重试。",
                           commandAttempted: true)
    }

    private func pairSetup() throws {
        var m1 = TlvMap()
        m1.put(Self.tlvMethod, Data([0]))
        m1.put(Self.tlvState, Data([1]))
        m1.put(Self.tlvPairingFlags, Data([UInt8(Self.m1FlagsValue)]))
        listener.log("正在向目标设备发起配对请求…")
        try sendPairTlv(frameType: FrameCodec.framePsStart, tlv: m1)

        let m2 = try readPairTlv(expectedState: 2)
        guard let salt = m2[Self.tlvSalt], !salt.isEmpty,
              let serverB = m2[Self.tlvPublicKey], !serverB.isEmpty else {
            throw ProtocolError("设备没有返回有效的配对参数（salt / 公钥）。")
        }
        listener.log("目标设备应已显示六位验证码，请查看设备屏幕。")
        guard let code = listener.requestPin() else {
            throw ProtocolError("已取消配对。")
        }
        guard code.range(of: "^[0-9]{6}$", options: .regularExpression) != nil else {
            throw ProtocolError("验证码格式不对：需要 6 位数字。")
        }

        listener.log("正在验证六位验证码…")
        let keys: Srp.ClientKeys
        do {
            keys = try Srp.compute(salt: salt, serverPublicB: serverB, code: code)
        } catch {
            throw ProtocolError("SRP 计算失败：\(errorMessage(error))")
        }

        var m3 = TlvMap()
        m3.put(Self.tlvState, Data([3]))
        m3.put(Self.tlvPublicKey, keys.clientPublicA)
        m3.put(Self.tlvProof, keys.clientProof)
        try sendPairTlv(frameType: FrameCodec.framePsNext, tlv: m3)

        let m4 = try readPairTlv(expectedState: 4)
        guard let serverProof = m4[Self.tlvProof], serverProof.count == 64 else {
            throw ProtocolError("设备没有返回有效的配对证明。")
        }
        if !Crypto.constantTimeEquals(serverProof, keys.expectedServerProof) {
            throw ProtocolError("验证码不正确，或设备拒绝了本次配对。请核对屏幕上的六位数字；多次失败会触发限流。")
        }

        let encryptKey = try Crypto.hkdfSha512(ikm: keys.sharedSecret, info: "ClientEncrypt-main", length: Crypto.keyLength)
        let decryptKey = try Crypto.hkdfSha512(ikm: keys.sharedSecret, info: "ServerEncrypt-main", length: Crypto.keyLength)
        var mutableKeys = keys
        mutableKeys.wipe()
        cipher = StreamCipher(encryptKey: encryptKey, decryptKey: decryptKey)
        paired = true
        listener.log("配对成功，加密会话已建立。")
    }

    private func readBasicConfigAndAudit() throws -> ConfigResult {
        let xid = nextTransactionId()
        var clientConfig = OpackMap()
        clientConfig.put(.string("NeRDVersionKey"), .int(2))
        clientConfig.put(.string("NeRDSupportsMessaging"), .bool(true))
        clientConfig.put(.string("NeRDSupportsOOBMessaging"), .bool(true))
        var message = OpackMap()
        message.put(.int(1), .int(Self.msgRequest))
        message.put(.int(2), .map(clientConfig))
        message.put(.int(3), .string("_bsCf"))
        message.put(.int(4), .int(xid))
        listener.log("正在读取 BasicConfig（只读，不会抹除）…")
        try sendEncrypted(message)

        for _ in 0..<Self.maxFramesPerStep {
            let incoming = try readEncrypted()
            if Self.hasError(incoming) {
                throw ProtocolError("设备拒绝了配置读取：\(Self.describeError(incoming))")
            }
            let type = Self.longValue(incoming.get(.int(1)), -1)
            let id = Self.longValue(incoming.get(.int(4)), -1)
            if type != Self.msgResponse || id != xid { continue }
            guard case .map(let body)? = incoming.get(.int(2)) else {
                throw ProtocolError("设备返回的 BasicConfig 格式不对。")
            }
            let raw = BasicConfig.stringKeyed(body)
            let reasons = BasicConfig.auditReasons(raw)
            listener.log(reasons.isEmpty
                         ? "BasicConfig 校验通过：符合已审阅的恢复菜单配置。"
                         : "BasicConfig 校验未通过：\(reasons.joined(separator: "；"))")
            let result = ConfigResult(raw: raw, audited: reasons.isEmpty, auditReasons: reasons)
            listener.onConfig(result)
            return result
        }
        throw ProtocolError("没有收到 BasicConfig 响应。")
    }

    private func sendPairTlv(frameType: Int, tlv: TlvMap) throws {
        var wrapper = OpackMap()
        wrapper.put(.string("_pd"), .data(try Tlv8.encode(tlv)))
        try FrameCodec.writeFrame(to: writer, type: frameType, payload: try Opack.encode(.map(wrapper)))
    }

    private func readPairTlv(expectedState: Int) throws -> TlvMap {
        for _ in 0..<Self.maxFramesPerStep {
            let frame = try FrameCodec.readFrame(from: reader)
            if frame.type == FrameCodec.frameNoop || frame.type == FrameCodec.framePsConfig { continue }
            if frame.type != FrameCodec.framePsNext {
                throw ProtocolError("配对阶段收到意外帧类型 0x\(String(frame.type, radix: 16))。")
            }
            let decoded = try Opack.decode(frame.payload)
            guard case .map(let wrapper) = decoded else {
                throw ProtocolError("配对响应不是有效的 OPACK 字典。")
            }
            if Self.hasError(wrapper) {
                throw ProtocolError("设备拒绝了配对：\(Self.describeError(wrapper))")
            }
            guard case .data(let pd)? = wrapper.get(.string("_pd")) else {
                throw ProtocolError("配对响应缺少 _pd 数据。")
            }
            let tlv = try Tlv8.parse(pd)
            if let error = tlv[Self.tlvError] {
                throw ProtocolError(Self.pairingError(error.isEmpty ? 0x01 : Int(error[0])))
            }
            guard let state = tlv[Self.tlvState], state.count == 1, Int(state[0]) == expectedState else {
                throw ProtocolError("配对步骤顺序不对（期望步骤 \(expectedState)）。")
            }
            return tlv
        }
        throw ProtocolError("配对过程没有收到设备响应。")
    }

    private func sendEncrypted(_ message: OpackMap) throws {
        guard let cipher else { throw ProtocolError("加密会话尚未建立。") }
        let plaintext = try Opack.encode(.map(message))
        let header = try FrameCodec.buildHeader(type: FrameCodec.frameEOpack, bodyLength: plaintext.count + Crypto.authTagLength)
        let ciphertext = try Crypto.chacha20Poly1305Encrypt(key: cipher.encryptKey, nonce: cipher.txNonce, aad: header, plaintext: plaintext)
        var frame = Data()
        frame.append(header)
        frame.append(ciphertext)
        try writer.writeAll(frame)
        try Crypto.incrementNonce(&cipher.txNonce)
    }

    private func readEncrypted() throws -> OpackMap {
        guard let cipher else { throw ProtocolError("加密会话尚未建立。") }
        // The reference C receiver skips both NOOP and late PS_CONFIG frames,
        // but only for a bounded number of reads before giving up.
        var frame: FrameCodec.Frame?
        for _ in 0..<Self.maxFramesPerStep {
            let candidate = try FrameCodec.readFrame(from: reader)
            if candidate.type == FrameCodec.frameNoop || candidate.type == FrameCodec.framePsConfig { continue }
            frame = candidate
            break
        }
        guard let frame else { throw ProtocolError("设备只发送了空帧，未收到加密响应。") }
        if frame.type != FrameCodec.frameEOpack {
            throw ProtocolError("加密阶段收到意外帧类型 0x\(String(frame.type, radix: 16))。")
        }
        let plaintext: Data
        do {
            plaintext = try Crypto.chacha20Poly1305Decrypt(key: cipher.decryptKey, nonce: cipher.rxNonce, aad: frame.header, ciphertext: frame.payload)
        } catch {
            throw ProtocolError("加密帧校验失败：会话密钥不匹配、数据被篡改或连接已失效。")
        }
        try Crypto.incrementNonce(&cipher.rxNonce)
        let decoded = try Opack.decode(plaintext)
        guard case .map(let result) = decoded else {
            throw ProtocolError("加密消息不是有效的 OPACK 字典。")
        }
        return result
    }

    private func nextTransactionId() -> Int64 {
        transactionId = (transactionId + 1) & Int(Int32.max)
        if transactionId == 0 { transactionId = 1 }
        return Int64(transactionId)
    }

    private static func hasError(_ map: OpackMap) -> Bool {
        map.contains(.string("_ec")) || map.contains(.string("_em"))
    }

    private static func describeError(_ map: OpackMap) -> String {
        var parts: [String] = []
        if let code = map.get(.string("_ec")), code != .null {
            parts.append("错误码 \(BasicConfig.describe(code))")
        }
        if let message = map.get(.string("_em")), message != .null {
            parts.append("信息 \(BasicConfig.describe(message))")
        }
        return parts.isEmpty ? "未知错误" : parts.joined(separator: "，")
    }

    private static func pairingError(_ code: Int) -> String {
        let reason: String
        switch code {
        case 0x01: reason = "未知配对错误"
        case 0x02: reason = "验证码不正确"
        case 0x03: reason = "尝试次数过多，设备要求稍后再试"
        case 0x04: reason = "设备已达到最大配对数量"
        case 0x05: reason = "验证码尝试次数已达上限"
        case 0x06: reason = "设备当前不可配对"
        case 0x07: reason = "设备繁忙，请稍后再试"
        default: reason = "配对失败"
        }
        return reason + "（配对错误码 \(code)）。没有发送任何抹除命令。"
    }

    private static func longValue(_ value: OpackValue?, _ fallback: Int64) -> Int64 {
        if case .int(let number)? = value { return number }
        return fallback
    }
}
