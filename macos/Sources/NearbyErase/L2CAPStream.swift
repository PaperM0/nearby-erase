import Foundation
import CoreBluetooth
import NearbyEraseCore

/// ByteReader/ByteWriter over a CBL2CAPChannel's NSStream pair.
///
/// All NSStream access (open/read/write/status/close) is serialized on one
/// private queue so the worker thread's blocking I/O and the main/Bluetooth
/// queue's close() cannot race on the same stream. Each queue section is
/// non-blocking: when the stream is not ready, the caller sleeps outside the
/// queue so close() can run promptly and unblock the worker.
final class L2CAPStream: ByteReader, ByteWriter {
    private let input: InputStream
    private let output: OutputStream
    private let ioQueue = DispatchQueue(label: "com.papermo.nearbyerase.l2cap-stream")
    private var closed = false

    init(channel: CBL2CAPChannel) {
        self.input = channel.inputStream
        self.output = channel.outputStream
        ioQueue.sync {
            input.open()
            output.open()
        }
    }

    func close() {
        ioQueue.sync {
            guard !closed else { return }
            closed = true
            input.close()
            output.close()
        }
    }

    private func failureReason(_ stream: Stream) -> String? {
        switch stream.streamStatus {
        case .error:
            return stream.streamError?.localizedDescription ?? "流错误"
        case .closed, .atEnd:
            return "连接已断开"
        default:
            return nil
        }
    }

    private enum ReadOutcome {
        case closed
        case failed(String)
        case notReady
        case bytes(Int)
    }

    private enum WriteOutcome {
        case closed
        case failed(String)
        case notReady
        case written(Int)
    }

    func readExact(_ count: Int) throws -> Data {
        var result = Data()
        result.reserveCapacity(count)
        var buffer = [UInt8](repeating: 0, count: min(max(count, 1), 65536))
        while result.count < count {
            let want = min(buffer.count, count - result.count)
            let outcome: ReadOutcome = ioQueue.sync {
                if closed { return .closed }
                if let reason = failureReason(input) { return .failed(reason) }
                if !input.hasBytesAvailable { return .notReady }
                let read = buffer.withUnsafeMutableBytes { raw -> Int in
                    input.read(raw.bindMemory(to: UInt8.self).baseAddress!, maxLength: want)
                }
                if read < 0 {
                    return .failed(input.streamError?.localizedDescription ?? "未知错误")
                }
                if read == 0 { return .notReady }
                return .bytes(read)
            }
            switch outcome {
            case .closed:
                throw TransportError("连接已断开（在读取第 \(result.count + 1)/\(count) 字节时）：已取消或连接已关闭")
            case .failed(let reason):
                throw TransportError("连接已断开（在读取第 \(result.count + 1)/\(count) 字节时）：\(reason)")
            case .notReady:
                usleep(5_000)
            case .bytes(let read):
                result.append(contentsOf: buffer[0..<read])
            }
        }
        return result
    }

    func writeAll(_ data: Data) throws {
        let bytes = [UInt8](data)
        var offset = 0
        while offset < bytes.count {
            let chunk = min(bytes.count - offset, 65536)
            let outcome: WriteOutcome = ioQueue.sync {
                if closed { return .closed }
                if let reason = failureReason(output) { return .failed(reason) }
                if !output.hasSpaceAvailable { return .notReady }
                let written = bytes.withUnsafeBytes { raw -> Int in
                    let pointer = raw.bindMemory(to: UInt8.self).baseAddress!.advanced(by: offset)
                    return output.write(pointer, maxLength: chunk)
                }
                if written < 0 {
                    return .failed(output.streamError?.localizedDescription ?? "未知错误")
                }
                if written == 0 { return .notReady }
                return .written(written)
            }
            switch outcome {
            case .closed:
                throw TransportError("连接已断开（写入时）：已取消或连接已关闭")
            case .failed(let reason):
                throw TransportError("连接已断开（写入时）：\(reason)")
            case .notReady:
                usleep(5_000)
            case .written(let written):
                offset += written
            }
        }
    }
}
