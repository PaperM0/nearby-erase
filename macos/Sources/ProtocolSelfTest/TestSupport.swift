import Foundation
import NearbyEraseCore

struct AssertionError: Error, LocalizedError {
    let message: String

    init(_ message: String) {
        self.message = message
    }

    var errorDescription: String? { message }
}

final class TestRunner {
    private(set) var passed = 0
    private(set) var failed = 0
    private(set) var corePassed = 0
    private(set) var coreFailed = 0
    private(set) var macPassed = 0
    private(set) var macFailed = 0
    var countingCore = true

    func section(_ title: String) {
        print(title)
    }

    func check(_ condition: Bool, _ what: String) {
        if condition {
            passed += 1
            if countingCore { corePassed += 1 } else { macPassed += 1 }
            print("  ok   \(what)")
        } else {
            failed += 1
            if countingCore { coreFailed += 1 } else { macFailed += 1 }
            print("  FAIL \(what)")
        }
    }

    func checkEquals(_ expected: String, _ actual: String, _ what: String) {
        if expected == actual {
            check(true, what)
        } else {
            check(false, what + "\n       expected \(expected)\n       actual   \(actual)")
        }
    }
}

final class DataReader: ByteReader {
    private let data: Data
    private var offset = 0

    init(_ data: Data) {
        self.data = data
    }

    func readExact(_ count: Int) throws -> Data {
        if data.count - offset < count {
            throw TransportError("连接已断开（在读取第 \(offset + 1)/\(count) 字节时）")
        }
        let result = data.subdata(in: offset..<(offset + count))
        offset += count
        return result
    }
}

final class DataWriter: ByteWriter {
    private(set) var data = Data()

    func writeAll(_ bytes: Data) throws {
        data.append(bytes)
    }
}

/// Blocking in-memory byte pipe (NSCondition-backed), the Swift counterpart of
/// Java's PipedInputStream/PipedOutputStream pair.
final class BytePipe: ByteReader, ByteWriter {
    private let condition = NSCondition()
    private var buffer = Data()
    private var closed = false

    func writeAll(_ data: Data) throws {
        condition.lock()
        if closed {
            condition.unlock()
            throw TransportError("管道已关闭")
        }
        buffer.append(data)
        condition.signal()
        condition.unlock()
    }

    func readExact(_ count: Int) throws -> Data {
        condition.lock()
        defer { condition.unlock() }
        var result = Data()
        while result.count < count {
            if !buffer.isEmpty {
                let take = min(count - result.count, buffer.count)
                result.append(buffer.prefix(take))
                buffer.removeFirst(take)
                continue
            }
            if closed {
                throw TransportError("连接已断开（在读取第 \(result.count + 1)/\(count) 字节时）")
            }
            condition.wait()
        }
        return result
    }

    func close() {
        condition.lock()
        closed = true
        condition.broadcast()
        condition.unlock()
    }
}

final class RecordingListener: NearbySession.Listener {
    let pin: String
    private(set) var configs: [NearbySession.ConfigResult] = []
    private(set) var logs: [String] = []

    init(_ pin: String) {
        self.pin = pin
    }

    func log(_ message: String) {
        logs.append(message)
    }

    func requestPin() -> String? {
        pin
    }

    func onConfig(_ result: NearbySession.ConfigResult) {
        configs.append(result)
    }
}

final class SessionCipher {
    let encryptKey: Data
    let decryptKey: Data
    var txNonce = Data(count: 12)
    var rxNonce = Data(count: 12)

    init(encryptKey: Data, decryptKey: Data) {
        self.encryptKey = encryptKey
        self.decryptKey = decryptKey
    }

    func write(to writer: ByteWriter, message: OpackMap) throws {
        let plaintext = try Opack.encode(.map(message))
        let header = try FrameCodec.buildHeader(type: FrameCodec.frameEOpack, bodyLength: plaintext.count + Crypto.authTagLength)
        let ciphertext = try Crypto.chacha20Poly1305Encrypt(key: encryptKey, nonce: txNonce, aad: header, plaintext: plaintext)
        var frame = Data()
        frame.append(header)
        frame.append(ciphertext)
        try writer.writeAll(frame)
        try Crypto.incrementNonce(&txNonce)
    }

    func read(from reader: ByteReader) throws -> OpackMap {
        var frame: FrameCodec.Frame
        repeat {
            frame = try FrameCodec.readFrame(from: reader)
        } while frame.type == FrameCodec.frameNoop
        if frame.type != FrameCodec.frameEOpack {
            throw AssertionError("unexpected frame 0x\(String(frame.type, radix: 16))")
        }
        let plaintext = try Crypto.chacha20Poly1305Decrypt(key: decryptKey, nonce: rxNonce, aad: frame.header, ciphertext: frame.payload)
        try Crypto.incrementNonce(&rxNonce)
        let decoded = try Opack.decode(plaintext)
        guard case .map(let map) = decoded else {
            throw AssertionError("encrypted payload not a map")
        }
        return map
    }
}

func number(_ value: OpackValue?, _ fallback: Int64) -> Int64 {
    if case .int(let v)? = value { return v }
    return fallback
}

func mapOf(_ pairs: [(OpackValue, OpackValue)]) -> OpackMap {
    OpackMap(pairs)
}
