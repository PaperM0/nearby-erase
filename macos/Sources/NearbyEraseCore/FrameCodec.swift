import Foundation

/// Blocking byte-stream reader (mirrors Java InputStream usage in FrameCodec).
public protocol ByteReader {
    func readExact(_ count: Int) throws -> Data
}

/// Blocking byte-stream writer (mirrors Java OutputStream usage in FrameCodec).
public protocol ByteWriter {
    func writeAll(_ data: Data) throws
}

/// SetupKit frame layer: a one-byte type followed by a 24-bit big-endian body
/// length. Frames are carried as a raw byte stream over the BLE L2CAP
/// connection-oriented channel.
public enum FrameCodec {
    public static let frameNoop = 1
    public static let framePsStart = 2
    public static let framePsNext = 3
    public static let frameEOpack = 5
    public static let framePsConfig = 8

    /// Upper bound for a single frame body, including an AEAD tag.
    public static let maxBodyLength = 1 << 20

    public struct Frame {
        public let type: Int
        public let header: Data
        public let payload: Data

        public var length: Int { payload.count }
    }

    public static func buildHeader(type: Int, bodyLength: Int) throws -> Data {
        if type < 0 || type > 0xFF { throw IllegalArgumentError("frame type out of range: \(type)") }
        if bodyLength < 0 || bodyLength > 0xFFFFFF {
            throw IllegalArgumentError("frame body length out of range: \(bodyLength)")
        }
        return Data([
            UInt8(type),
            UInt8((bodyLength >> 16) & 0xFF),
            UInt8((bodyLength >> 8) & 0xFF),
            UInt8(bodyLength & 0xFF),
        ])
    }

    public static func readFrame(from reader: ByteReader) throws -> Frame {
        let header = try reader.readExact(4)
        let type = Int(header[0])
        let length = (Int(header[1]) << 16) | (Int(header[2]) << 8) | Int(header[3])
        if length > maxBodyLength {
            throw ProtocolError("设备返回了过大的帧（\(length) 字节）")
        }
        let payload = length == 0 ? Data() : try reader.readExact(length)
        return Frame(type: type, header: header, payload: payload)
    }

    public static func writeFrame(to writer: ByteWriter, type: Int, payload: Data?) throws {
        let body = payload ?? Data()
        let header = try buildHeader(type: type, bodyLength: body.count)
        var frame = Data()
        frame.append(header)
        frame.append(body)
        try writer.writeAll(frame)
    }
}
