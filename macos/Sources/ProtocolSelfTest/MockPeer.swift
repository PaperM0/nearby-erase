import Foundation
import NearbyEraseCore

enum EacsAction {
    case success
    case failure
    case unknownState
    case none
    case error
}

final class Scenario {
    var wrongPin = false
    var badServerProof = false
    var mismatchConfig = false
    var errorConfig = false
    var noiseInEncryptedPhase = false
    var eacsAction: EacsAction = .success
}

/// In-process mock device implementing the server half of Pair-Setup (SRP),
/// BasicConfig and the EACS state event over two byte pipes.
final class MockPeer {
    let scenario: Scenario
    private let clientToServer = BytePipe()
    private let serverToClient = BytePipe()
    private let stateLock = NSLock()
    private let done = DispatchSemaphore(value: 0)
    private var _configCount = 0
    private var _eacsCount = 0
    private var _protocolError: Error?
    private var _finished = false

    var clientReader: ByteReader { serverToClient }
    var clientWriter: ByteWriter { clientToServer }

    var configCount: Int {
        stateLock.lock()
        defer { stateLock.unlock() }
        return _configCount
    }

    var eacsCount: Int {
        stateLock.lock()
        defer { stateLock.unlock() }
        return _eacsCount
    }

    var protocolError: Error? {
        stateLock.lock()
        defer { stateLock.unlock() }
        return _protocolError
    }

    var finished: Bool {
        stateLock.lock()
        defer { stateLock.unlock() }
        return _finished
    }

    init(scenario: Scenario) {
        self.scenario = scenario
    }

    func start() {
        DispatchQueue.global(qos: .userInitiated).async { [self] in
            runServer()
        }
    }

    func close() {
        clientToServer.close()
        serverToClient.close()
    }

    func joinAndCheck() -> Bool {
        let result = done.wait(timeout: .now() + 5)
        if result == .timedOut {
            setProtocolError(AssertionError("mock peer thread did not exit"))
            return false
        }
        return protocolError == nil
    }

    private func incrementConfigCount() {
        stateLock.lock()
        _configCount += 1
        stateLock.unlock()
    }

    private func incrementEacsCount() {
        stateLock.lock()
        _eacsCount += 1
        stateLock.unlock()
    }

    private func setProtocolError(_ error: Error) {
        stateLock.lock()
        _protocolError = error
        stateLock.unlock()
    }

    private func runServer() {
        defer {
            serverToClient.close()
            stateLock.lock()
            _finished = true
            stateLock.unlock()
            done.signal()
        }
        do {
            try serve()
        } catch is TransportError {
            // Normal when the test closes the pipe after the client is done.
        } catch {
            setProtocolError(error)
        }
    }

    private func serve() throws {
        let reader = clientToServer
        let writer = serverToClient
        let salt = Data((0..<16).map { UInt8($0) })
        let acceptedCode = scenario.wrongPin ? "654321" : "123456"
        let b = BigUInt(bigEndianBytes: [0x01, 0x23, 0x45, 0x67, 0x89, 0xab, 0xcd, 0xef])
        let inner = Crypto.sha512(Srp.username, Data([0x3A]), Data(acceptedCode.utf8))
        let x = BigUInt(bigEndianBytes: Crypto.sha512(salt, inner))
        let k = BigUInt(bigEndianBytes: Crypto.sha512(Srp.nBytes, try Srp.padTo384(Srp.gBytes)))
        let context = MontgomeryContext(modulus: Srp.N)
        let gx = context.modPow(Srp.G, x)
        let gb = context.modPow(Srp.G, b)
        let sum = context.mulMod(k, gx) + gb
        let serverB = sum >= Srp.N ? sum - Srp.N : sum
        let bBytes = Data(serverB.minimalUnsigned())

        // M1
        let m1 = try FrameCodec.readFrame(from: reader)
        if m1.type != FrameCodec.framePsStart { throw AssertionError("M1 frame type \(m1.type)") }
        let m1Tlv = try pairingTlv(m1.payload)
        if m1Tlv[6] != Data([1]) { throw AssertionError("M1 state") }
        if m1Tlv[0] != Data([0]) { throw AssertionError("M1 method") }
        if m1Tlv[0x13] != Data([0x10]) { throw AssertionError("M1 flags") }

        // A NOOP and a PS config frame before M2 exercise the client's skip path.
        try sendControlNoise(to: writer)

        var m2 = TlvMap()
        m2.put(6, Data([2]))
        m2.put(2, salt)
        m2.put(3, bBytes)
        m2.put(27, Data([1]))
        try sendPairTlv(to: writer, tlv: m2)

        // M3
        let m3 = try FrameCodec.readFrame(from: reader)
        if m3.type != FrameCodec.framePsNext { throw AssertionError("M3 frame type \(m3.type)") }
        let m3Tlv = try pairingTlv(m3.payload)
        guard let aBytes = m3Tlv[3], let clientProof = m3Tlv[4], clientProof.count == 64 else {
            throw AssertionError("M3 fields")
        }
        let A = BigUInt(bigEndianBytes: aBytes)
        let u = BigUInt(bigEndianBytes: Crypto.sha512(try Srp.padTo384(aBytes), try Srp.padTo384(bBytes)))
        let gux = context.modPow(Srp.G, u * x)
        let sBase = context.mulMod(A, gux)
        let S = context.modPow(sBase, b)
        let shared = Crypto.sha512(Data(S.minimalUnsigned()))
        let hn = Crypto.sha512(Srp.nBytes)
        let hg = Crypto.sha512(Srp.gBytes)
        var mixed = Data(count: 64)
        for index in 0..<64 {
            mixed[index] = hn[index] ^ hg[index]
        }
        let expectedClientProof = Crypto.sha512(mixed, Crypto.sha512(Srp.username), salt, aBytes, bBytes, shared)
        if !Crypto.constantTimeEquals(expectedClientProof, clientProof) {
            try sendPairError(to: writer, code: 0x02)
            return
        }
        var serverProof = Crypto.sha512(aBytes, clientProof, shared)
        if scenario.badServerProof { serverProof[0] ^= 1 }
        var m4 = TlvMap()
        m4.put(6, Data([4]))
        m4.put(4, serverProof)
        try sendPairTlv(to: writer, tlv: m4)
        if scenario.badServerProof { return }

        let serverEncrypt = try Crypto.hkdfSha512(ikm: shared, info: "ServerEncrypt-main", length: 32)
        let serverDecrypt = try Crypto.hkdfSha512(ikm: shared, info: "ClientEncrypt-main", length: 32)
        let cipher = SessionCipher(encryptKey: serverEncrypt, decryptKey: serverDecrypt)

        while true {
            let msg: OpackMap
            do {
                msg = try cipher.read(from: reader)
            } catch is TransportError {
                return
            }
            let type = number(msg.get(.int(1)), -1)
            if type == 2 {
                if msg.get(.int(3)) == .string("_bsCf") {
                    incrementConfigCount()
                    let xid = number(msg.get(.int(4)), -1)
                    guard case .map(let body)? = msg.get(.int(2)),
                          number(body.get(.string("NeRDVersionKey")), -1) == 2,
                          body.get(.string("NeRDSupportsMessaging")) == .bool(true),
                          body.get(.string("NeRDSupportsOOBMessaging")) == .bool(true) else {
                        throw AssertionError("BasicConfig request fields")
                    }
                    if scenario.noiseInEncryptedPhase { try sendControlNoise(to: writer) }
                    try cipher.write(to: writer, message: basicConfigResponse(xid: xid))
                }
            } else if type == 1 && msg.get(.int(3)) == .string("osrEventID") {
                if case .map(let body)? = msg.get(.int(2)),
                   body.get(.string("NeRDCommand")) == .string("NeRDCommandEACS") {
                    incrementEacsCount()
                    if eacsCount > 1 { throw AssertionError("client sent more than one EACS") }
                    if scenario.noiseInEncryptedPhase { try sendControlNoise(to: writer) }
                    switch scenario.eacsAction {
                    case .success:
                        try cipher.write(to: writer, message: stateEvent("NeRDStateEACSSuccess"))
                    case .failure:
                        try cipher.write(to: writer, message: stateEvent("NeRDStateEACSFailed"))
                    case .unknownState:
                        try cipher.write(to: writer, message: stateEvent("NeRDStateUnexpected"))
                    case .error:
                        try cipher.write(to: writer, message: errorResponse("event rejected"))
                    case .none:
                        return
                    }
                }
            }
        }
    }

    private func sendControlNoise(to writer: ByteWriter) throws {
        try FrameCodec.writeFrame(to: writer, type: FrameCodec.frameNoop, payload: Data([9, 9]))
        var psConfig = OpackMap()
        psConfig.put(.string("_pt"), .int(2))
        try FrameCodec.writeFrame(to: writer, type: FrameCodec.framePsConfig, payload: try Opack.encode(.map(psConfig)))
    }

    private func basicConfigResponse(xid: Int64) -> OpackMap {
        var body = OpackMap()
        body.put(.string("NeRDIntent"), .string("NeRDIntentRecoveryMenu"))
        body.put(.string("NeRDVersionKey"), .int(scenario.mismatchConfig ? 3 : 2))
        body.put(.string("NeRDSupportsMessaging"), .bool(true))
        body.put(.string("NeRDSupportsOOBMessaging"), .bool(true))
        body.put(.string("NeRDSupportsEACS"), .bool(false))
        body.put(.string("NeRDSupportsErase"), .bool(true))
        body.put(.string("NeRDEraseEnabled"), .bool(false))
        body.put(.string("NeRDModel"), .string("TestDevice1,1"))
        var msg = OpackMap()
        if scenario.errorConfig {
            msg.put(.int(1), .int(3))
            msg.put(.int(4), .int(xid))
            msg.put(.string("_ec"), .int(1))
            msg.put(.string("_em"), .string("config denied"))
            return msg
        }
        msg.put(.int(1), .int(3))
        msg.put(.int(2), .map(body))
        msg.put(.int(4), .int(xid))
        return msg
    }

    private func stateEvent(_ state: String) -> OpackMap {
        var body = OpackMap()
        body.put(.string("NeRDState"), .string(state))
        var msg = OpackMap()
        msg.put(.int(1), .int(1))
        msg.put(.int(2), .map(body))
        msg.put(.int(3), .string("osrEventID"))
        msg.put(.int(4), .int(1))
        return msg
    }

    private func errorResponse(_ message: String) -> OpackMap {
        var msg = OpackMap()
        msg.put(.int(1), .int(3))
        msg.put(.string("_ec"), .int(1))
        msg.put(.string("_em"), .string(message))
        return msg
    }

    private func sendPairError(to writer: ByteWriter, code: Int) throws {
        var tlv = TlvMap()
        tlv.put(7, Data([UInt8(code)]))
        try sendPairTlv(to: writer, tlv: tlv)
    }

    private func sendPairTlv(to writer: ByteWriter, tlv: TlvMap) throws {
        var wrapper = OpackMap()
        wrapper.put(.string("_pd"), .data(try Tlv8.encode(tlv)))
        try FrameCodec.writeFrame(to: writer, type: FrameCodec.framePsNext, payload: try Opack.encode(.map(wrapper)))
    }

    private func pairingTlv(_ payload: Data) throws -> TlvMap {
        let decoded = try Opack.decode(payload)
        guard case .map(let map) = decoded else { throw AssertionError("pairing payload not a map") }
        guard case .data(let pd)? = map.get(.string("_pd")) else {
            throw AssertionError("pairing payload missing _pd")
        }
        return try Tlv8.parse(pd)
    }
}
