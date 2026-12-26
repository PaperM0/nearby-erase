import Foundation
import CoreBluetooth
import NearbyEraseCore

/// ByteReader/ByteWriter over a CBL2CAPChannel's NSStream pair.
///
/// Polls stream availability (the same approach as the upstream macOS C
/// client) and checks a cancellation flag so the watchdog/cancel path can
/// unblock a worker stuck in read/write.
final class L2CAPStream: ByteReader, ByteWriter {
    private let input: InputStream
    private let output: OutputStream
    private let lock = NSLock()
    private var closed = false

    init(channel: CBL2CAPChannel) {
        self.input = channel.inputStream
        self.output = channel.outputStream
        input.open()
        output.open()
    }

    private var isClosed: Bool {
        lock.lock()
        defer { lock.unlock() }
        return closed
    }

    func close() {
        lock.lock()
        if closed {
            lock.unlock()
            return
        }
        closed = true
        lock.unlock()
        input.close()
        output.close()
    }

    private func failReason(_ stream: Stream) -> String? {
        if isClosed { return "已取消或连接已关闭" }
        switch stream.streamStatus {
        case .error:
            return stream.streamError?.localizedDescription ?? "流错误"
        case .closed, .atEnd:
            return "连接已断开"
        default:
            return nil
        }
    }

    func readExact(_ count: Int) throws -> Data {
        var result = Data()
        result.reserveCapacity(count)
        var buffer = [UInt8](repeating: 0, count: min(max(count, 1), 65536))
        while result.count < count {
            if let reason = failReason(input) {
                throw TransportError("连接已断开（在读取第 \(result.count + 1)/\(count) 字节时）：\(reason)")
            }
            if !input.hasBytesAvailable {
                usleep(5_000)
                continue
            }
            let want = min(buffer.count, count - result.count)
            let read = buffer.withUnsafeMutableBytes { raw -> Int in
                input.read(raw.bindMemory(to: UInt8.self).baseAddress!, maxLength: want)
            }
            if read < 0 {
                throw TransportError("读取失败：\(input.streamError?.localizedDescription ?? "未知错误")")
            }
            if read == 0 {
                usleep(5_000)
                continue
            }
            result.append(contentsOf: buffer[0..<read])
        }
        return result
    }

    func writeAll(_ data: Data) throws {
        let bytes = [UInt8](data)
        var offset = 0
        while offset < bytes.count {
            if let reason = failReason(output) {
                throw TransportError("连接已断开（写入时）：\(reason)")
            }
            if !output.hasSpaceAvailable {
                usleep(5_000)
                continue
            }
            let chunk = min(bytes.count - offset, 65536)
            let written = bytes.withUnsafeBytes { raw -> Int in
                let pointer = raw.bindMemory(to: UInt8.self).baseAddress!.advanced(by: offset)
                return output.write(pointer, maxLength: chunk)
            }
            if written < 0 {
                throw TransportError("写入失败：\(output.streamError?.localizedDescription ?? "未知错误")")
            }
            if written == 0 {
                usleep(5_000)
                continue
            }
            offset += written
        }
    }
}
