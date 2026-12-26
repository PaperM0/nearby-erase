import Foundation
import NearbyEraseCore

setbuf(stdout, nil)
let runner = TestRunner()

func testTlv() throws {
    runner.section("TLV8")
    var items = TlvMap()
    var big = Data()
    for index in 0..<600 { big.append(UInt8(truncatingIfNeeded: index)) }
    items.put(2, big)
    items.put(6, Data([1]))
    items.put(7, Data([2]))
    let encoded = try Tlv8.encode(items)
    let parsed = try Tlv8.parse(encoded)
    runner.check(parsed[2] == big, "600-byte value is split and rejoined")
    runner.check(parsed[6] == Data([1]) && parsed[7] == Data([2]), "small values preserved")
    runner.check(try Tlv8.encode(Tlv8.items(6, 3, 4, 9)).count == 6, "empty/short item encoding")

    var rejected = false
    do {
        _ = try Tlv8.parse(Data([6, 5, 1, 2]))
    } catch is ProtocolError {
        rejected = true
    }
    runner.check(rejected, "truncated TLV is rejected")
}

func testOpack() throws {
    runner.section("OPACK")
    var m = OpackMap()
    m.put(.int(1), .int(2))
    m.put(.int(2), .int(1000))
    m.put(.int(3), .int(-1000))
    m.put(.string("s"), .string("hello"))
    m.put(.string("d"), .data(Data([1, 2, 3])))
    m.put(.string("b"), .bool(true))
    m.put(.string("n"), .null)
    let encoded = try Opack.encode(.map(m))
    let decoded = try Opack.decode(encoded)
    guard case .map(let out) = decoded else {
        runner.check(false, "roundtrip returns a map")
        return
    }
    runner.check(true, "roundtrip returns a map")
    runner.check(number(out.get(.int(2)), -1) == 1000, "positive extended integer")
    runner.check(number(out.get(.int(3)), 0) == -1000, "negative extended integer")
    runner.check(out.get(.string("s")) == .string("hello"), "string")
    runner.check(out.get(.string("d")) == .data(Data([1, 2, 3])), "data")
    runner.check(out.get(.string("b")) == .bool(true), "bool")
    runner.check(out.contains(.string("n")) && out.get(.string("n")) == .null, "null")

    // UID references: {"a":"hello"} followed by references to both strings.
    let uidMessage = try Hex.decode("e2 41 61 45 68 65 6c 6c 6f a0 a1")
    let uidDecoded = try Opack.decode(uidMessage)
    if case .map(let uidMap) = uidDecoded {
        runner.check(true, "UID reference message decodes")
        runner.check(uidMap.get(.string("a")) == .string("hello"), "UID references resolve to cached strings")
    } else {
        runner.check(false, "UID reference message decodes")
        runner.check(false, "UID references resolve to cached strings")
    }

    var badRef = false
    do {
        _ = try Opack.decode(try Hex.decode("e1 a0 04"))
    } catch is ProtocolError {
        badRef = true
    }
    runner.check(badRef, "out-of-range UID reference rejected")

    var trailing = false
    do {
        _ = try Opack.decode(try Hex.decode("04 04"))
    } catch is ProtocolError {
        trailing = true
    }
    runner.check(trailing, "trailing bytes rejected")

    // OPACK reference encoding for the empty/short forms used by the protocol.
    runner.checkEquals("e1416104", try Opack.encodeHex(.map(mapOf([(.string("a"), .null)]))), "small dictionary encoding")
    runner.checkEquals("08", try Opack.encodeHex(.int(0)), "inline zero")
    runner.checkEquals("2f", try Opack.encodeHex(.int(39)), "inline 39")
    runner.checkEquals("3080", try Opack.encodeHex(.int(-128)), "one-byte signed -128")
}

func testSrpAndCrypto() throws {
    runner.section("SRP / HKDF / AEAD")
    let seed = Data((0..<32).map { UInt8($0) })
    let salt = Data((0..<16).map { UInt8($0) })
    let serverB = try Hex.decode(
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
            + "38dcc56ce1e9fa9142324bcb457c434c0c2f1420bfbac93e624193449c949d43")
    let keys = try Srp.compute(salt: salt, serverPublicB: serverB, code: "123456", seed: seed)
    runner.checkEquals("9ce8c329204c629f0a68f3a96151794e5580966d0e9090f4b1dc8469f6accdf4"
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
        Hex.encode(keys.clientPublicA), "SRP A matches independent Python oracle")
    runner.checkEquals("c35be6202bb6a8f81c23bf5c73eb99c19c9e2814e0a2ae99c7a322ae4df67f717a4132a0fea4fff331ec74284ea2bf3dfd78101ef02d1c2c062c631f6667ed06",
        Hex.encode(keys.clientProof), "SRP client proof matches oracle")
    runner.checkEquals("3ce625a30ed44995f0c1af02292ff6c567fc40adda267704c4772bec483befe186b44231d4ec0bd14c1cea739c86cd2676e86087ce48d63215776be650afe2b7",
        Hex.encode(keys.expectedServerProof), "SRP server proof matches oracle")
    runner.checkEquals("332ecb41a68f285fe753e9e747b8f120e754131e8cc411118c502d3c11a7880cbee87fe2b246c03a97ce5edabacc9db5e4575064c64810de3ed524197970cfbf",
        Hex.encode(keys.sharedSecret), "SRP shared secret matches oracle")

    var ikm = Data()
    for index in 0..<64 { ikm.append(UInt8(truncatingIfNeeded: index * 3)) }
    let hkdf = try Crypto.hkdfSha512(ikm: ikm, salt: nil, info: Data("ClientEncrypt-main".utf8), length: 32)
    runner.checkEquals("2f27ff4f3f83ebf10534f207c32a8b07c62a68c935983ef5f2fc6330d12a3182",
        Hex.encode(hkdf), "HKDF-SHA512 matches independent Python calculation")
    runner.check(hkdf == (try Crypto.hkdfSha512(ikm: ikm, salt: nil, info: Data("ClientEncrypt-main".utf8), length: 32)),
        "HKDF is deterministic")

    let key = Data((0..<32).map { UInt8($0) })
    let nonce = Data((0..<12).map { UInt8($0 * 7) })
    let aad = try Hex.decode("05000013")
    let plaintext = Data("hello nearby recovery".utf8)
    let ciphertext = try Crypto.chacha20Poly1305Encrypt(key: key, nonce: nonce, aad: aad, plaintext: plaintext)
    runner.check(ciphertext.count == plaintext.count + 16, "AEAD appends a 16-byte tag")
    runner.check(try Crypto.chacha20Poly1305Decrypt(key: key, nonce: nonce, aad: aad, ciphertext: ciphertext) == plaintext, "AEAD roundtrip")
    var tampered = Data(ciphertext)
    tampered[tampered.startIndex] ^= 1
    var rejected = false
    do {
        _ = try Crypto.chacha20Poly1305Decrypt(key: key, nonce: nonce, aad: aad, ciphertext: tampered)
    } catch {
        rejected = true
    }
    runner.check(rejected, "AEAD rejects tampered ciphertext")
    var wrongAad = false
    do {
        _ = try Crypto.chacha20Poly1305Decrypt(key: key, nonce: nonce, aad: try Hex.decode("05000014"), ciphertext: ciphertext)
    } catch {
        wrongAad = true
    }
    runner.check(wrongAad, "AEAD authenticates the frame header as AAD")

    let rfcKey = try Hex.decode("808182838485868788898a8b8c8d8e8f909192939495969798999a9b9c9d9e9f")
    let rfcNonce = try Hex.decode("070000004041424344454647")
    let rfcAad = try Hex.decode("50515253c0c1c2c3c4c5c6c7")
    let rfcPlaintext = Data("Ladies and Gentlemen of the class of '99: If I could offer you only one tip for the future, sunscreen would be it.".utf8)
    let rfcCiphertext = try Crypto.chacha20Poly1305Encrypt(key: rfcKey, nonce: rfcNonce, aad: rfcAad, plaintext: rfcPlaintext)
    runner.checkEquals("d31a8d34648e60db7b86afbc53ef7ec2a4aded51296e08fea9e2b5a736ee62d63dbea45e8ca9671282fafb69da92728b1a71de0a9e060b2905d6a5b67ecd3b3692ddbd7f2d778b8c9803aee328091b58fab324e4fad675945585808b4831d7bc3ff4def08e4b7a9de576d26586cec64b6116"
        + "1ae10b594f09e26a7e902ecbd0600691",
        Hex.encode(rfcCiphertext), "AEAD matches RFC 8439 §2.8.2 known-answer vector")
    runner.check(Crypto.randomBytes(32).count == 32, "randomBytes returns the requested length")

    var counter = Data(count: 12)
    try Crypto.incrementNonce(&counter)
    runner.check(counter[0] == 1 && counter[1] == 0, "nonce increments little-endian")
    var max = Data(count: 12)
    for index in 0..<12 { max[index] = 0xFF }
    try Crypto.incrementNonce(&max)
    runner.check(max == Data(count: 12), "nonce wraps at 96 bits")
}

func testBasicConfigGate() {
    runner.section("BasicConfig gate")
    var good = OpackMap()
    good.put(.string("NeRDIntent"), .string("NeRDIntentRecoveryMenu"))
    good.put(.string("NeRDVersionKey"), .int(2))
    good.put(.string("NeRDSupportsMessaging"), .bool(true))
    good.put(.string("NeRDSupportsOOBMessaging"), .bool(true))
    good.put(.string("NeRDSupportsEACS"), .bool(false))
    good.put(.string("NeRDSupportsErase"), .bool(true))
    good.put(.string("NeRDEraseEnabled"), .bool(false))
    runner.check(BasicConfig.isAudited(good), "reviewed profile passes")
    runner.check(BasicConfig.format(good).contains("NeRDSupportsErase = true"), "extra flags are shown, not dropped")

    var bad = good
    bad.put(.string("NeRDSupportsEACS"), .bool(true))
    runner.check(!BasicConfig.isAudited(bad), "EACS=true is rejected")
    runner.check(BasicConfig.auditReasons(bad).count == 1, "mismatch reason reported")

    var wrongVersion = good
    wrongVersion.put(.string("NeRDVersionKey"), .int(3))
    runner.check(!BasicConfig.isAudited(wrongVersion), "version 3 is rejected")

    var wrongIntent = good
    wrongIntent.put(.string("NeRDIntent"), .string("NeRDIntentRecovery"))
    runner.check(!BasicConfig.isAudited(wrongIntent), "non-menu intent is rejected")

    var missing = good
    missing.remove(.string("NeRDSupportsOOBMessaging"))
    runner.check(!BasicConfig.isAudited(missing), "missing OOB flag is rejected")
    runner.check(BasicConfig.auditReasons(nil).count == 1, "null config rejected")
}

func testAuditEdgeCases() throws {
    runner.section("Review fixes: protocol edges (F-8)")

    let duplicate = try Opack.decode(try Hex.decode("e2 41 61 09 41 61 0a"))
    if case .map(let duplicateMap) = duplicate {
        runner.check(true, "duplicate-key OPACK dictionary decodes")
        runner.check(duplicateMap.get(.string("a")) == .int(1), "duplicate OPACK key keeps the first value")
    } else {
        runner.check(false, "duplicate-key OPACK dictionary decodes")
        runner.check(false, "duplicate OPACK key keeps the first value")
    }

    var saltRejected = false
    do {
        _ = try Srp.compute(salt: Data(count: 65), serverPublicB: Data([1]), code: "123456", seed: Data([1]))
    } catch let error as IllegalArgumentError {
        saltRejected = error.message.contains("salt")
    } catch {
        saltRejected = false
    }
    runner.check(saltRejected, "SRP salt longer than 64 bytes is rejected")

    var good = OpackMap()
    good.put(.string("NeRDIntent"), .string("NeRDIntentRecoveryMenu"))
    good.put(.string("NeRDVersionKey"), .int(2))
    good.put(.string("NeRDSupportsMessaging"), .bool(true))
    good.put(.string("NeRDSupportsOOBMessaging"), .bool(true))
    good.put(.string("NeRDSupportsEACS"), .bool(false))
    runner.check(BasicConfig.isAudited(good), "Integer NeRDVersionKey=2 is accepted")
    var floatVersion = good
    floatVersion.put(.string("NeRDVersionKey"), .double(2.0))
    runner.check(!BasicConfig.isAudited(floatVersion), "floating-point NeRDVersionKey=2.0 is rejected")
    var stringVersion = good
    stringVersion.put(.string("NeRDVersionKey"), .string("2"))
    runner.check(!BasicConfig.isAudited(stringVersion), "string NeRDVersionKey=\"2\" is rejected")
}

func testAttemptRecord() throws {
    runner.section("Attempt record (F-1 / F-6)")
    let t0: Int64 = 1_797_000_000_000

    let started = AttemptRecord.start(address: "AA:BB:CC:DD:EE:FF", now: t0)
    runner.check(started.phase == AttemptRecord.phaseInProgress, "start() begins IN_PROGRESS")
    runner.check(started.isBlocking, "IN_PROGRESS blocks new scans after restart")
    runner.check(!started.isFinished, "IN_PROGRESS is not finished")

    let success = try started.finish(phase: AttemptRecord.phaseSuccess, detail: "设备回报\nNeRDStateEACSSuccess", now: t0 + 5000)
    runner.check(success.startedAt == t0 && success.finishedAt == t0 + 5000, "timestamps preserved")
    runner.check(success.phase == AttemptRecord.phaseSuccess, "finish() sets the terminal phase")
    runner.check(success.isBlocking && success.isFinished, "SUCCESS blocks and is finished")
    runner.check(!success.detail.contains("\n"), "detail is stored on one line")

    let decoded = AttemptRecord.decode(success.encode())
    runner.check(decoded != nil, "record decodes after encode")
    runner.check(decoded != nil && decoded!.startedAt == success.startedAt && decoded!.finishedAt == success.finishedAt
                    && decoded!.address == success.address && decoded!.phase == success.phase
                    && decoded!.detail == success.detail,
                "encode/decode roundtrip is lossless")

    let unknown = try started.finish(phase: AttemptRecord.phaseUnknown, detail: "断线", now: t0 + 1000)
    let failure = try started.finish(phase: AttemptRecord.phaseFailure, detail: "EACSFailed", now: t0 + 1000)
    let notSent = try started.finish(phase: AttemptRecord.phaseNotSent, detail: "配置复核失败", now: t0 + 1000)
    runner.check(unknown.isBlocking, "UNKNOWN blocks new scans")
    runner.check(failure.isBlocking, "FAILURE blocks new scans")
    runner.check(!notSent.isBlocking, "NOT_SENT does not block (nothing was written)")
    runner.check(!unknown.guidance().isEmpty && !notSent.guidance().isEmpty, "every phase has guidance text")

    runner.check(AttemptRecord.decode(nil) == nil, "null record decodes to null")
    runner.check(AttemptRecord.decode("garbage") == nil, "garbage record decodes to null")
    runner.check(AttemptRecord.decode(success.encode().replacingOccurrences(of: "\nSUCCESS", with: "\nBOGUS")) == nil,
                "unknown phase decodes to null")
    runner.check(AttemptRecord.decode(success.encode().replacingOccurrences(of: "\n\(t0 + 5000)\n", with: "\nabc\n")) == nil,
                "non-numeric timestamps decode to null")
    runner.check(AttemptRecord.unknownAddress == AttemptRecord.start(address: "  ", now: t0).address,
                "blank address becomes placeholder")

    let longDetail = String(repeating: "x", count: 400)
    let truncated = try started.finish(phase: AttemptRecord.phaseUnknown, detail: longDetail, now: t0 + 1)
    runner.check(truncated.detail.count <= AttemptRecord.maxDetailLength, "detail is length-bounded")
    runner.check(truncated.detail.hasSuffix("…"), "truncated detail ends with an ellipsis")

    var rejectedInProgressFinish = false
    do {
        _ = try started.finish(phase: AttemptRecord.phaseInProgress, detail: "", now: t0 + 1)
    } catch is IllegalArgumentError {
        rejectedInProgressFinish = true
    }
    runner.check(rejectedInProgressFinish, "finish(IN_PROGRESS) is rejected")

    let utc = TimeZone(identifier: "UTC")!
    let summary = success.summaryLine(timeZone: utc)
    runner.check(summary.hasPrefix(AttemptRecord.formatTime(t0, timeZone: utc)), "summary starts with formatted time")
    runner.check(summary.contains("AA:BB:CC:DD:EE:FF") && summary.contains("设备回报成功"),
                "summary contains address and phase label")
}

func testFraming() throws {
    runner.section("Framing")
    runner.checkEquals("03000013", Hex.encode(try FrameCodec.buildHeader(type: 3, bodyLength: 19)), "header encoding")
    var tooBig = false
    do {
        _ = try FrameCodec.buildHeader(type: 5, bodyLength: 0x1000000)
    } catch is IllegalArgumentError {
        tooBig = true
    }
    runner.check(tooBig, "24-bit length overflow rejected")
    let out = DataWriter()
    try FrameCodec.writeFrame(to: out, type: FrameCodec.framePsNext, payload: Data([1, 2, 3]))
    let frame = try FrameCodec.readFrame(from: DataReader(out.data))
    runner.check(frame.type == FrameCodec.framePsNext, "frame type preserved")
    runner.check(frame.payload == Data([1, 2, 3]), "frame payload preserved")
}

func testSessionSuccess() throws {
    runner.section("Session: success")
    let scenario = Scenario()
    scenario.eacsAction = .success
    let peer = MockPeer(scenario: scenario)
    let listener = RecordingListener("123456")
    let session = NearbySession(reader: peer.clientReader, writer: peer.clientWriter, listener: listener)
    peer.start()
    let config = try session.pairAndReadConfig()
    runner.check(config.audited, "pair + BasicConfig passes audit")
    runner.check(peer.configCount == 1, "one BasicConfig request during pair")
    runner.check(listener.configs.count == 1, "listener received config")
    let result = try session.eraseOnce()
    runner.check(result.outcome == .reportedSuccess, "reported success propagated")
    runner.check(result.state == "NeRDStateEACSSuccess", "state string preserved")
    runner.check(peer.eacsCount == 1, "exactly one EACS sent")
    runner.check(peer.configCount == 2, "BasicConfig re-read immediately before EACS")
    let second = try session.eraseOnce()
    runner.check(second.outcome == .notSent, "second eraseOnce is refused")
    runner.check(peer.eacsCount == 1, "second eraseOnce does not reach the peer")
    runner.check(peer.protocolError == nil, "peer saw no protocol error: \(String(describing: peer.protocolError))")
    peer.close()
    runner.check(peer.joinAndCheck(), "peer thread exited cleanly")
}

func testSessionSkipsControlNoiseInEncryptedPhase() throws {
    runner.section("Session: NOOP + PS_CONFIG noise in encrypted phase")
    let scenario = Scenario()
    scenario.noiseInEncryptedPhase = true
    let peer = MockPeer(scenario: scenario)
    let listener = RecordingListener("123456")
    let session = NearbySession(reader: peer.clientReader, writer: peer.clientWriter, listener: listener)
    peer.start()
    let config = try session.pairAndReadConfig()
    runner.check(config.audited, "BasicConfig still audited after skipping NOOP/PS_CONFIG frames")
    let result = try session.eraseOnce()
    runner.check(result.outcome == .reportedSuccess, "EACS success parsed after skipping NOOP/PS_CONFIG frames")
    runner.check(peer.eacsCount == 1, "exactly one EACS sent")
    runner.check(peer.configCount == 2, "BasicConfig re-read immediately before EACS")
    runner.check(peer.protocolError == nil, "peer saw no protocol error: \(String(describing: peer.protocolError))")
    peer.close()
    runner.check(peer.joinAndCheck(), "peer thread exited cleanly")
}

func testSessionConfigMismatch() throws {
    runner.section("Session: config mismatch")
    let scenario = Scenario()
    scenario.mismatchConfig = true
    let peer = MockPeer(scenario: scenario)
    let listener = RecordingListener("123456")
    let session = NearbySession(reader: peer.clientReader, writer: peer.clientWriter, listener: listener)
    peer.start()
    let config = try session.pairAndReadConfig()
    runner.check(!config.audited, "mismatched profile fails audit")
    runner.check(!config.auditReasons.isEmpty, "audit reason available")
    let result = try session.eraseOnce()
    runner.check(result.outcome == .notSent, "EACS is not sent on mismatch")
    runner.check(peer.eacsCount == 0, "peer received no EACS")
    peer.close()
    runner.check(peer.joinAndCheck(), "peer thread exited cleanly")
}

func testSessionWrongPin() throws {
    runner.section("Session: wrong PIN")
    let scenario = Scenario()
    scenario.wrongPin = true
    let peer = MockPeer(scenario: scenario)
    let listener = RecordingListener("000000")
    let session = NearbySession(reader: peer.clientReader, writer: peer.clientWriter, listener: listener)
    peer.start()
    var threw = false
    do {
        _ = try session.pairAndReadConfig()
    } catch let error as ProtocolError {
        threw = true
        runner.check(error.message.contains("验证码") || error.message.contains("配对"), "wrong PIN message is user-facing: \(error.message)")
    }
    runner.check(threw, "wrong PIN fails pairing")
    runner.check(peer.eacsCount == 0, "no EACS after failed pairing")
    runner.check(peer.configCount == 0, "no BasicConfig after failed pairing")
    peer.close()
    runner.check(peer.joinAndCheck(), "peer thread exited cleanly")
}

func testSessionBadServerProof() throws {
    runner.section("Session: bad server proof")
    let scenario = Scenario()
    scenario.badServerProof = true
    let peer = MockPeer(scenario: scenario)
    let listener = RecordingListener("123456")
    let session = NearbySession(reader: peer.clientReader, writer: peer.clientWriter, listener: listener)
    peer.start()
    var threw = false
    do {
        _ = try session.pairAndReadConfig()
    } catch let error as ProtocolError {
        threw = true
        runner.check(error.message.contains("证明") || error.message.contains("验证码"), "bad proof message: \(error.message)")
    }
    runner.check(threw, "bad server proof fails pairing")
    runner.check(peer.eacsCount == 0, "no EACS after bad proof")
    peer.close()
    runner.check(peer.joinAndCheck(), "peer thread exited cleanly")
}

func testSessionEacsFailure() throws {
    runner.section("Session: EACS failed")
    let scenario = Scenario()
    scenario.eacsAction = .failure
    let peer = MockPeer(scenario: scenario)
    let session = NearbySession(reader: peer.clientReader, writer: peer.clientWriter, listener: RecordingListener("123456"))
    peer.start()
    _ = try session.pairAndReadConfig()
    let result = try session.eraseOnce()
    runner.check(result.outcome == .reportedFailure, "failed state propagated")
    runner.check(result.state == "NeRDStateEACSFailed", "failed state string")
    runner.check(peer.eacsCount == 1, "one EACS sent")
    peer.close()
    runner.check(peer.joinAndCheck(), "peer thread exited cleanly")
}

func testSessionUnknownState() throws {
    runner.section("Session: unknown EACS state")
    let scenario = Scenario()
    scenario.eacsAction = .unknownState
    let peer = MockPeer(scenario: scenario)
    let session = NearbySession(reader: peer.clientReader, writer: peer.clientWriter, listener: RecordingListener("123456"))
    peer.start()
    _ = try session.pairAndReadConfig()
    let result = try session.eraseOnce()
    runner.check(result.outcome == .unknown, "unknown state is not treated as success")
    runner.check(result.state == "NeRDStateUnexpected", "unknown state string preserved")
    runner.check(peer.eacsCount == 1, "one EACS sent")
    peer.close()
    runner.check(peer.joinAndCheck(), "peer thread exited cleanly")
}

func testSessionNoReport() throws {
    runner.section("Session: no EACS report")
    let scenario = Scenario()
    scenario.eacsAction = .none
    let peer = MockPeer(scenario: scenario)
    let session = NearbySession(reader: peer.clientReader, writer: peer.clientWriter, listener: RecordingListener("123456"))
    peer.start()
    _ = try session.pairAndReadConfig()
    let result = try session.eraseOnce()
    runner.check(result.outcome == .unknown, "silent disconnect after EACS is UNKNOWN")
    runner.check(result.commandAttempted, "command attempted flag is set")
    runner.check(peer.eacsCount == 1, "one EACS sent")
    peer.close()
    runner.check(peer.joinAndCheck(), "peer thread exited cleanly")
}

func testSessionEacsErrorResponse() throws {
    runner.section("Session: EACS error response")
    let scenario = Scenario()
    scenario.eacsAction = .error
    let peer = MockPeer(scenario: scenario)
    let session = NearbySession(reader: peer.clientReader, writer: peer.clientWriter, listener: RecordingListener("123456"))
    peer.start()
    _ = try session.pairAndReadConfig()
    let result = try session.eraseOnce()
    runner.check(result.outcome == .reportedFailure, "explicit error is a reported failure")
    runner.check(peer.eacsCount == 1, "one EACS sent")
    peer.close()
    runner.check(peer.joinAndCheck(), "peer thread exited cleanly")
}

func testSessionConfigError() throws {
    runner.section("Session: BasicConfig error")
    let scenario = Scenario()
    scenario.errorConfig = true
    let peer = MockPeer(scenario: scenario)
    let session = NearbySession(reader: peer.clientReader, writer: peer.clientWriter, listener: RecordingListener("123456"))
    peer.start()
    var threw = false
    do {
        _ = try session.pairAndReadConfig()
    } catch let error as ProtocolError {
        threw = true
        runner.check(error.message.contains("配置"), "config error message: \(error.message)")
    }
    runner.check(threw, "BasicConfig error fails the session")
    runner.check(peer.eacsCount == 0, "no EACS after config error")
    peer.close()
    runner.check(peer.joinAndCheck(), "peer thread exited cleanly")
}

// ------------------------------------------------------------------ macOS-specific tests

func testAdvertisementFilter() {
    runner.section("macOS: advertisement filter")
    runner.check(AdvertisementFilter.isNearbyRecoveryAdvertisement(Data([0x4C, 0x00, 0x0F, 0x03, 0x40, 0x25, 0x00])),
                "company ID + 0x0F/0x25 matches")
    runner.check(AdvertisementFilter.isNearbyRecoveryAdvertisement(Data([0x0F, 0x03, 0x40, 0x25, 0x00])),
                "payload without company ID matches")
    runner.check(!AdvertisementFilter.isNearbyRecoveryAdvertisement(Data([0x4C, 0x00, 0x0F, 0x03, 0x80, 0x25, 0x00])),
                "high flag with length < 5 is rejected")
    runner.check(AdvertisementFilter.isNearbyRecoveryAdvertisement(Data([0x4C, 0x00, 0x0F, 0x05, 0x80, 0x25, 0x01, 0x02, 0x03])),
                "high flag with length 5 matches")
    runner.check(!AdvertisementFilter.isNearbyRecoveryAdvertisement(Data([0x4C, 0x00, 0x0F, 0x03, 0x40, 0x24, 0x00])),
                "wrong action subtype is rejected")
    runner.check(!AdvertisementFilter.isNearbyRecoveryAdvertisement(nil), "nil data is rejected")
    runner.check(!AdvertisementFilter.isNearbyRecoveryAdvertisement(Data()), "empty data is rejected")
    runner.check(!AdvertisementFilter.isNearbyRecoveryAdvertisement(Data([0x4C, 0x00, 0x0F, 0x09, 0x40])),
                "truncated TLV is rejected")
    runner.check(!AdvertisementFilter.isNearbyRecoveryAdvertisement(Data([0x4C, 0x00, 0x00, 0x00, 0x0F, 0x03, 0x40, 0x25, 0x00])),
                "type 0 terminator stops parsing")
}

func testPsmParser() {
    runner.section("macOS: mock PSM parser")
    runner.check(PsmParser.parse("129") == 129, "decimal PSM parses")
    runner.check(PsmParser.parse("0x0081") == 129, "hex PSM parses")
    runner.check(PsmParser.parse("0X82") == 130, "uppercase hex prefix parses")
    runner.check(PsmParser.parse("0") == nil, "zero is rejected")
    runner.check(PsmParser.parse("65536") == nil, "out-of-range PSM is rejected")
    runner.check(PsmParser.parse("abc") == nil, "non-numeric PSM is rejected")
    runner.check(PsmParser.parse("  0x82  ") == 130, "whitespace is trimmed")
    runner.check(PsmParser.parse("") == nil, "empty PSM is rejected")
    runner.check(PsmParser.parseMock("0x0081") == 129, "mock PSM parser accepts non-production PSM")
    runner.check(PsmParser.parseMock("0x0082") == nil, "mock PSM parser rejects production PSM 0x0082")
    runner.check(PsmParser.parseMock("130") == nil, "mock PSM parser rejects decimal 130")
}

func testLogBuffer() {
    runner.section("macOS: log buffer / F-6 snapshot")
    var buffer = LogBuffer()
    for index in 0..<400 { buffer.append("line \(index)") }
    runner.check(buffer.lines.count == 350, "in-memory log is capped at 350 lines")
    runner.check(buffer.lines.first == "line 50", "oldest lines are dropped first")
    let snapshot = buffer.snapshot()
    let snapshotLines = snapshot.components(separatedBy: "\n")
    runner.check(snapshotLines.count == 120, "snapshot keeps the last 120 lines")
    runner.check(snapshotLines.first == "line 280", "snapshot starts at the right line")
    var restored = LogBuffer()
    restored.restoreSnapshot(snapshot)
    runner.check(restored.lines.first == "—— 上次会话保存的抹除流程日志（120 行）——" && restored.lines.count == 121,
                "restore adds the separator line")
    var longBuffer = LogBuffer()
    longBuffer.append(String(repeating: "y", count: 20000))
    runner.check(longBuffer.snapshot().count <= LogBuffer.maxPersistedChars, "snapshot is bounded to 12000 chars")
}

func testAttemptStore() throws {
    runner.section("macOS: attempt store")
    let memory = MemoryAttemptStore()
    let record = AttemptRecord.start(address: "UUID-TEST", now: 1_797_000_000_000)
    runner.check(memory.saveAttempt(record) && memory.loadAttempt() == record, "memory store roundtrips attempt")
    runner.check(memory.saveLog("log line") && memory.loadLog() == "log line", "memory store roundtrips log")
    runner.check(memory.clear() && memory.loadAttempt() == nil && memory.loadLog() == nil, "memory store clears both")

    let failing = FailingAttemptStore()
    runner.check(!failing.saveAttempt(record) && !failing.saveLog("x"), "failing store reports save failures")
    failing.failAttemptSaves = false
    failing.failLogSaves = false
    runner.check(failing.saveAttempt(record) && failing.saveLog("x"), "failing store can be toggled to succeed")

    let directory = FileManager.default.temporaryDirectory
        .appendingPathComponent("nearby-erase-test-\(UUID().uuidString)", isDirectory: true)
    defer { try? FileManager.default.removeItem(at: directory) }
    let store = FileAttemptStore(directory: directory)
    runner.check(store.loadAttempt() == nil, "missing attempt file decodes to nil")
    let finished = try record.finish(phase: AttemptRecord.phaseUnknown, detail: "断线", now: 1_797_000_005_000)
    runner.check(store.saveAttempt(finished) && store.saveLog("snapshot"), "file store writes attempt and log")
    let reloaded = FileAttemptStore(directory: directory)
    runner.check(reloaded.loadAttempt() == finished && reloaded.loadLog() == "snapshot", "file store reloads from disk")
    let dirAttributes = try? FileManager.default.attributesOfItem(atPath: directory.path)
    let dirPerms = (dirAttributes?[.posixPermissions] as? NSNumber)?.intValue
    let fileAttributes = try? FileManager.default.attributesOfItem(atPath: directory.appendingPathComponent("last_attempt").path)
    let filePerms = (fileAttributes?[.posixPermissions] as? NSNumber)?.intValue
    runner.check(dirPerms == 0o700, "file store directory is 0700")
    runner.check(filePerms == 0o600, "file store attempt file is 0600")
    runner.check(reloaded.clear() && reloaded.loadAttempt() == nil && reloaded.loadLog() == nil, "file store clears both files")
}

do {
    try testTlv()
    try testOpack()
    try testSrpAndCrypto()
    testBasicConfigGate()
    try testAuditEdgeCases()
    try testAttemptRecord()
    try testFraming()
    try testSessionSuccess()
    try testSessionSkipsControlNoiseInEncryptedPhase()
    try testSessionConfigMismatch()
    try testSessionWrongPin()
    try testSessionBadServerProof()
    try testSessionEacsFailure()
    try testSessionUnknownState()
    try testSessionNoReport()
    try testSessionEacsErrorResponse()
    try testSessionConfigError()
    print("core protocol parity: \(runner.corePassed) passed, \(runner.coreFailed) failed")

    runner.countingCore = false
    testAdvertisementFilter()
    testPsmParser()
    testLogBuffer()
    try testAttemptStore()
    print("macOS-specific: \(runner.macPassed) passed, \(runner.macFailed) failed")
} catch {
    print("UNCAUGHT ERROR: \(error)")
    exit(2)
}

print()
print("\(runner.passed) passed, \(runner.failed) failed")
if runner.failed != 0 { exit(1) }
