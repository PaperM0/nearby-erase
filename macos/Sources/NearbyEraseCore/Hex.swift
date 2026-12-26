import Foundation

/// Small hex helpers used by protocol diagnostics and offline tests.
public enum Hex {
    private static let digits: [Character] = Array("0123456789abcdef")

    public static func encode(_ data: Data?) -> String {
        guard let data else { return "" }
        var out = ""
        out.reserveCapacity(data.count * 2)
        for byte in data {
            out.append(digits[Int(byte >> 4)])
            out.append(digits[Int(byte & 0x0F)])
        }
        return out
    }

    public static func encode(_ bytes: [UInt8]) -> String {
        encode(Data(bytes))
    }

    public static func decode(_ text: String?) throws -> Data {
        guard let text else { throw IllegalArgumentError("null hex") }
        let clean = text
            .replacingOccurrences(of: " ", with: "")
            .replacingOccurrences(of: ":", with: "")
            .replacingOccurrences(of: "\n", with: "")
        if clean.count % 2 != 0 { throw IllegalArgumentError("odd hex length") }
        var out = Data()
        out.reserveCapacity(clean.count / 2)
        let chars = Array(clean)
        var index = 0
        while index < chars.count {
            guard let hi = chars[index].hexDigitValue, let lo = chars[index + 1].hexDigitValue else {
                throw IllegalArgumentError("bad hex digit")
            }
            out.append(UInt8((hi << 4) | lo))
            index += 2
        }
        return out
    }

    /// Formats at most `maxBytes` bytes, useful for error messages.
    public static func shortEncode(_ data: Data?, maxBytes: Int) -> String {
        guard let data else { return "<null>" }
        if data.count <= maxBytes { return encode(data) }
        return encode(data.prefix(maxBytes)) + "...(\(data.count) bytes)"
    }
}
