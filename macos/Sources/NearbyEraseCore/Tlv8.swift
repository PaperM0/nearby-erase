import Foundation

/// Insertion-ordered TLV item map (mirrors Java LinkedHashMap<Integer, byte[]>).
public struct TlvMap: Equatable {
    public var entries: [(type: Int, value: Data)]

    public init() {
        entries = []
    }

    public var count: Int { entries.count }

    public subscript(type: Int) -> Data? {
        get { entries.first(where: { $0.type == type })?.value }
        set {
            if let index = entries.firstIndex(where: { $0.type == type }) {
                if let newValue {
                    entries[index].value = newValue
                } else {
                    entries.remove(at: index)
                }
            } else if let newValue {
                entries.append((type, newValue))
            }
        }
    }

    public mutating func put(_ type: Int, _ value: Data) {
        self[type] = value
    }

    public static func == (lhs: TlvMap, rhs: TlvMap) -> Bool {
        guard lhs.entries.count == rhs.entries.count else { return false }
        return zip(lhs.entries, rhs.entries).allSatisfy { $0.type == $1.type && $0.value == $1.value }
    }
}

/// Minimal TLV8 codec, as used by Apple's pairing messages.
///
/// Each item is `type (1 byte) || length (1 byte) || value`. Values longer
/// than 255 bytes are split into consecutive chunks of the same type; the
/// parser joins adjacent chunks back together. Parsing is strict: a truncated
/// item or trailing garbage is an error, not a partial success.
public enum Tlv8 {
    public static let maxValueLength = 1 << 20

    public static func encode(_ items: TlvMap) throws -> Data {
        var out = Data()
        for entry in items.entries {
            let type = entry.type
            if type < 0 || type > 255 { throw IllegalArgumentError("TLV type out of range: \(type)") }
            let value = entry.value
            if value.count > maxValueLength { throw IllegalArgumentError("TLV value too large") }
            if value.isEmpty {
                out.append(UInt8(type))
                out.append(0)
                continue
            }
            var offset = 0
            while offset < value.count {
                let chunk = min(255, value.count - offset)
                out.append(UInt8(type))
                out.append(UInt8(chunk))
                out.append(value.subdata(in: offset..<(offset + chunk)))
                offset += chunk
            }
        }
        return out
    }

    public static func parse(_ data: Data?) throws -> TlvMap {
        guard let data else { throw ProtocolError("设备返回了空的配对数据") }
        var chunks: [(type: Int, value: Data)] = []
        var offset = 0
        while offset < data.count {
            if data.count - offset < 2 {
                throw ProtocolError("配对数据不完整（TLV 头被截断）")
            }
            let type = Int(data[offset])
            offset += 1
            let length = Int(data[offset])
            offset += 1
            if length > data.count - offset {
                throw ProtocolError("配对数据不完整（TLV 长度越界）")
            }
            let chunk = data.subdata(in: offset..<(offset + length))
            if let index = chunks.firstIndex(where: { $0.type == type }) {
                chunks[index].value.append(chunk)
            } else {
                chunks.append((type, chunk))
            }
            offset += length
        }
        var result = TlvMap()
        for chunk in chunks {
            result.put(chunk.type, chunk.value)
        }
        return result
    }

    /// Builds an ordered TLV list from alternating type/value pairs.
    public static func items(_ typeValuePairs: Int...) throws -> TlvMap {
        if typeValuePairs.count % 2 != 0 { throw IllegalArgumentError("expected type/value pairs") }
        var out = TlvMap()
        var index = 0
        while index < typeValuePairs.count {
            let type = typeValuePairs[index]
            let value = typeValuePairs[index + 1]
            out.put(type, Data([UInt8(truncatingIfNeeded: value)]))
            index += 2
        }
        return out
    }
}
