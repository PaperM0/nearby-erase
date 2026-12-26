import Foundation

/// Parses a mock-build target PSM: decimal (129) or hex (0x0081), 1...65535.
public enum PsmParser {
    public static func parse(_ raw: String?) -> Int? {
        guard let raw else { return nil }
        let text = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        if text.isEmpty { return nil }
        let value: Int?
        if text.hasPrefix("0x") || text.hasPrefix("0X") {
            value = Int(text.dropFirst(2), radix: 16)
        } else {
            value = Int(text, radix: 10)
        }
        guard let parsed = value, parsed >= 1 && parsed <= 65535 else { return nil }
        return parsed
    }
}
