import Foundation

/// OPACK value model: null, bool, integral number (Int64), double, string,
/// byte data, array and insertion-ordered map.
public enum OpackValue: Equatable {
    case null
    case bool(Bool)
    case int(Int64)
    case double(Double)
    case string(String)
    case data(Data)
    case array([OpackValue])
    case map(OpackMap)
}

/// Insertion-ordered OPACK map. Lookups return the first matching key, matching
/// the reference decoder's duplicate-key behaviour.
public struct OpackMap: Equatable {
    public var entries: [(key: OpackValue, value: OpackValue)]

    public init() {
        entries = []
    }

    public init(_ pairs: [(OpackValue, OpackValue)]) {
        entries = pairs
    }

    public var count: Int { entries.count }

    public func firstIndex(of key: OpackValue) -> Int? {
        entries.firstIndex(where: { $0.key == key })
    }

    public func get(_ key: OpackValue) -> OpackValue? {
        guard let index = firstIndex(of: key) else { return nil }
        return entries[index].value
    }

    public func contains(_ key: OpackValue) -> Bool {
        firstIndex(of: key) != nil
    }

    /// Replaces the first matching key or appends a new entry (LinkedHashMap.put).
    public mutating func put(_ key: OpackValue, _ value: OpackValue) {
        if let index = firstIndex(of: key) {
            entries[index].value = value
        } else {
            entries.append((key, value))
        }
    }

    /// Keeps the first value for a duplicate key (LinkedHashMap.putIfAbsent).
    public mutating func putIfAbsent(_ key: OpackValue, _ value: OpackValue) {
        if firstIndex(of: key) == nil {
            entries.append((key, value))
        }
    }

    public mutating func remove(_ key: OpackValue) {
        if let index = firstIndex(of: key) {
            entries.remove(at: index)
        }
    }

    public static func == (lhs: OpackMap, rhs: OpackMap) -> Bool {
        guard lhs.entries.count == rhs.entries.count else { return false }
        return zip(lhs.entries, rhs.entries).allSatisfy { $0.key == $1.key && $0.value == $1.value }
    }
}

/// OPACK binary object codec used inside SetupKit frames.
///
/// The decoder mirrors the reference implementation's object cache: extended
/// integers, non-empty strings, byte strings of at least two bytes, and floats
/// are referenceable by a later UID tag (up to 256 cached objects per message).
/// Containers are not referenceable. Limits on depth, node count and input size
/// keep a malformed or hostile frame from exhausting the app.
public enum Opack {
    private static let maxDepth = 32
    private static let maxNodes = 65536
    private static let maxUidCache = 256
    private static let maxInput = 8 << 20

    public static func encode(_ value: OpackValue) throws -> Data {
        var out = Data()
        try encodeValue(value, into: &out, depth: 0)
        return out
    }

    public static func encodeHex(_ value: OpackValue) throws -> String {
        Hex.encode(try encode(value))
    }

    public static func decode(_ data: Data) throws -> OpackValue {
        if data.isEmpty { throw ProtocolError("OPACK 数据为空") }
        if data.count > maxInput { throw ProtocolError("OPACK 数据过大") }
        var decoder = Decoder(data: data)
        let value = try decoder.readValue(depth: 0)
        if decoder.offset != data.count {
            throw ProtocolError("OPACK 数据末尾有多余字节")
        }
        return value
    }

    private static func encodeValue(_ value: OpackValue, into out: inout Data, depth: Int) throws {
        if depth > maxDepth { throw IllegalArgumentError("OPACK nesting too deep") }
        switch value {
        case .null:
            out.append(0x04)
        case .bool(let flag):
            out.append(flag ? 0x01 : 0x02)
        case .int(let number):
            encodeInteger(number, into: &out)
        case .double:
            throw IllegalArgumentError("OPACK floats are not supported by this encoder")
        case .string(let text):
            let bytes = Data(text.utf8)
            encodeStringHeader(bytes.count, into: &out)
            out.append(bytes)
        case .data(let bytes):
            encodeDataHeader(bytes.count, into: &out)
            out.append(bytes)
        case .array(let list):
            let size = list.count
            if size < 15 {
                out.append(UInt8(0xD0 | size))
            } else {
                out.append(0xDF)
            }
            for item in list {
                try encodeValue(item, into: &out, depth: depth + 1)
            }
            if size >= 15 { out.append(0x03) }
        case .map(let map):
            let size = map.entries.count
            if size < 15 {
                out.append(UInt8(0xE0 | size))
            } else {
                out.append(0xEF)
            }
            for entry in map.entries {
                try encodeValue(entry.key, into: &out, depth: depth + 1)
                try encodeValue(entry.value, into: &out, depth: depth + 1)
            }
            if size >= 15 { out.append(0x03) }
        }
    }

    private static func encodeInteger(_ value: Int64, into out: inout Data) {
        if value >= -1 && value <= 39 {
            out.append(UInt8(value + 8))
            return
        }
        if value >= Int64(Int8.min) && value <= Int64(Int8.max) {
            out.append(0x30)
            writeLittleEndian(value, bytes: 1, into: &out)
            return
        }
        if value >= Int64(Int16.min) && value <= Int64(Int16.max) {
            out.append(0x31)
            writeLittleEndian(value, bytes: 2, into: &out)
            return
        }
        if value >= Int64(Int32.min) && value <= Int64(Int32.max) {
            out.append(0x32)
            writeLittleEndian(value, bytes: 4, into: &out)
            return
        }
        out.append(0x33)
        writeLittleEndian(value, bytes: 8, into: &out)
    }

    private static func encodeStringHeader(_ length: Int, into out: inout Data) {
        if length <= 32 {
            out.append(UInt8(0x40 | length))
        } else if length <= 0xFF {
            out.append(0x61)
            out.append(UInt8(length))
        } else if length <= 0xFFFF {
            out.append(0x62)
            writeLittleEndian(Int64(length), bytes: 2, into: &out)
        } else if Int64(length) <= 0xFFFFFFFF {
            out.append(0x63)
            writeLittleEndian(Int64(length), bytes: 4, into: &out)
        } else {
            out.append(0x64)
            writeLittleEndian(Int64(length), bytes: 8, into: &out)
        }
    }

    private static func encodeDataHeader(_ length: Int, into out: inout Data) {
        if length <= 32 {
            out.append(UInt8(0x70 | length))
        } else if length <= 0xFF {
            out.append(0x91)
            out.append(UInt8(length))
        } else if length <= 0xFFFF {
            out.append(0x92)
            writeLittleEndian(Int64(length), bytes: 2, into: &out)
        } else if Int64(length) <= 0xFFFFFFFF {
            out.append(0x93)
            writeLittleEndian(Int64(length), bytes: 4, into: &out)
        } else {
            out.append(0x94)
            writeLittleEndian(Int64(length), bytes: 8, into: &out)
        }
    }

    private static func writeLittleEndian(_ value: Int64, bytes: Int, into out: inout Data) {
        let unsigned = UInt64(bitPattern: value)
        for index in 0..<bytes {
            out.append(UInt8((unsigned >> UInt64(index * 8)) & 0xFF))
        }
    }

    private struct Decoder {
        let buffer: Data
        var offset = 0
        var nodes = 0
        var uidCache: [OpackValue] = []

        init(data: Data) {
            buffer = data
        }

        mutating func readValue(depth: Int) throws -> OpackValue {
            if depth > maxDepth { throw ProtocolError("OPACK 嵌套过深") }
            if offset >= buffer.count { throw ProtocolError("OPACK 数据意外结束") }
            nodes += 1
            if nodes > maxNodes { throw ProtocolError("OPACK 节点过多") }
            let tag = try readByte()
            if tag == 0x01 { return .bool(true) }
            if tag == 0x02 { return .bool(false) }
            if tag == 0x04 { return .null }
            if tag >= 0x07 && tag <= 0x2F { return .int(Int64(tag - 8)) }
            if tag >= 0x30 && tag <= 0x33 {
                let width = 1 << (tag - 0x30)
                let value = try readSignedLittleEndian(width)
                cache(.int(value))
                return .int(value)
            }
            if tag == 0x35 {
                let bits = UInt32(try readUnsignedLittleEndian(4))
                let value = Double(Float(bitPattern: bits))
                cache(.double(value))
                return .double(value)
            }
            if tag == 0x36 {
                let bits = try readUnsignedLittleEndian(8)
                let value = Double(bitPattern: bits)
                cache(.double(value))
                return .double(value)
            }
            if tag >= 0x40 && tag <= 0x64 {
                let length = try readLength(tag, inlineBase: 0x40, inlineMax: 32,
                                            oneByteTag: 0x61, twoByteTag: 0x62,
                                            fourByteTag: 0x63, eightByteTag: 0x64)
                let bytes = try readBytes(length)
                let value = String(decoding: bytes, as: UTF8.self)
                if !value.isEmpty { cache(.string(value)) }
                return .string(value)
            }
            if tag >= 0x70 && tag <= 0x94 {
                let length = try readLength(tag, inlineBase: 0x70, inlineMax: 32,
                                            oneByteTag: 0x91, twoByteTag: 0x92,
                                            fourByteTag: 0x93, eightByteTag: 0x94)
                let value = try readBytes(length)
                if value.count >= 2 { cache(.data(value)) }
                return .data(value)
            }
            if tag >= 0xA0 && tag <= 0xC4 {
                var index = UInt64(tag - 0xA0)
                if tag >= 0xC1 {
                    let width = tag - 0xC0
                    index = try readUnsignedLittleEndian(width)
                }
                if index >= UInt64(uidCache.count) {
                    throw ProtocolError("OPACK 引用了不存在的对象 #\(index)")
                }
                return uidCache[Int(index)]
            }
            if tag >= 0xD0 && tag <= 0xDF {
                var list: [OpackValue] = []
                if tag < 0xDF {
                    let count = tag - 0xD0
                    for _ in 0..<count { list.append(try readValue(depth: depth + 1)) }
                } else {
                    while true {
                        if offset >= buffer.count { throw ProtocolError("OPACK 数组缺少结束标记") }
                        if buffer[offset] == 0x03 {
                            offset += 1
                            break
                        }
                        list.append(try readValue(depth: depth + 1))
                    }
                }
                return .array(list)
            }
            if tag >= 0xE0 && tag <= 0xEF {
                var map = OpackMap()
                if tag < 0xEF {
                    let count = tag - 0xE0
                    for _ in 0..<count {
                        let key = try readValue(depth: depth + 1)
                        let value = try readValue(depth: depth + 1)
                        map.putIfAbsent(key, value)
                    }
                } else {
                    while true {
                        if offset >= buffer.count { throw ProtocolError("OPACK 字典缺少结束标记") }
                        if buffer[offset] == 0x03 {
                            offset += 1
                            break
                        }
                        let key = try readValue(depth: depth + 1)
                        let value = try readValue(depth: depth + 1)
                        map.putIfAbsent(key, value)
                    }
                }
                return .map(map)
            }
            throw ProtocolError("不支持的 OPACK 标签 0x\(String(tag, radix: 16))")
        }

        private mutating func cache(_ value: OpackValue) {
            if uidCache.count < maxUidCache { uidCache.append(value) }
        }

        private mutating func readLength(_ tag: Int, inlineBase: Int, inlineMax: Int,
                                         oneByteTag: Int, twoByteTag: Int,
                                         fourByteTag: Int, eightByteTag: Int) throws -> Int {
            if tag <= inlineBase + inlineMax { return tag - inlineBase }
            if tag == oneByteTag {
                return try checkedLength(readUnsignedLittleEndian(1))
            }
            if tag == twoByteTag {
                return try checkedLength(readUnsignedLittleEndian(2))
            }
            if tag == fourByteTag {
                return try checkedLength(readUnsignedLittleEndian(4))
            }
            if tag == eightByteTag {
                return try checkedLength(readUnsignedLittleEndian(8))
            }
            throw ProtocolError("OPACK 长度标签无效 0x\(String(tag, radix: 16))")
        }

        private func checkedLength(_ value: UInt64) throws -> Int {
            if value > UInt64(maxInput) || value > UInt64(Int32.max) {
                throw ProtocolError("OPACK 长度越界")
            }
            return Int(value)
        }

        private mutating func readByte() throws -> Int {
            if offset >= buffer.count { throw ProtocolError("OPACK 数据意外结束") }
            let value = Int(buffer[offset])
            offset += 1
            return value
        }

        private mutating func readBytes(_ length: Int) throws -> Data {
            if length < 0 || buffer.count - offset < length {
                throw ProtocolError("OPACK 数据意外结束（需要 \(length) 字节）")
            }
            let result = buffer.subdata(in: offset..<(offset + length))
            offset += length
            return result
        }

        private mutating func readUnsignedLittleEndian(_ width: Int) throws -> UInt64 {
            if width < 1 || width > 8 || buffer.count - offset < width {
                throw ProtocolError("OPACK 整数字段不完整")
            }
            var value: UInt64 = 0
            for index in 0..<width {
                value |= UInt64(buffer[offset]) << UInt64(index * 8)
                offset += 1
            }
            return value
        }

        private mutating func readSignedLittleEndian(_ width: Int) throws -> Int64 {
            let value = try readUnsignedLittleEndian(width)
            if width == 8 { return Int64(bitPattern: value) }
            let signBit = UInt64(1) << UInt64(width * 8 - 1)
            if value & signBit != 0 {
                let mask = ~((signBit << 1) - 1)
                return Int64(bitPattern: value | mask)
            }
            return Int64(bitPattern: value)
        }
    }
}
