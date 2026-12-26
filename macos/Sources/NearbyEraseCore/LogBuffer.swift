import Foundation

/// In-memory run log (max 350 lines) with the F-6 erase-flow snapshot rules:
/// the last 120 lines, bounded to 12000 characters, restored with a separator
/// line on the next launch.
public struct LogBuffer {
    public static let maxLines = 350
    public static let maxPersistedLines = 120
    public static let maxPersistedChars = 12000

    public private(set) var lines: [String] = []

    public init() {}

    public var text: String {
        lines.joined(separator: "\n")
    }

    public mutating func append(_ line: String) {
        lines.append(line)
        while lines.count > Self.maxLines {
            lines.removeFirst()
        }
    }

    public mutating func clear() {
        lines.removeAll()
    }

    /// Restores a saved erase-flow log snapshot, adding the separator line.
    public mutating func restoreSnapshot(_ snapshot: String) {
        let restored = snapshot
            .components(separatedBy: "\n")
            .filter { !$0.isEmpty }
        lines.removeAll()
        guard !restored.isEmpty else { return }
        lines.append("—— 上次会话保存的抹除流程日志（\(restored.count) 行）——")
        lines.append(contentsOf: restored)
        while lines.count > Self.maxLines {
            lines.removeFirst()
        }
    }

    /// Saves the tail of the run log for the current erase attempt only.
    public func snapshot(maxLines: Int = LogBuffer.maxPersistedLines,
                         maxChars: Int = LogBuffer.maxPersistedChars) -> String {
        let from = max(0, lines.count - maxLines)
        var snapshot = lines[from...].joined(separator: "\n")
        if snapshot.count > maxChars {
            snapshot = String(snapshot.suffix(maxChars))
        }
        return snapshot
    }
}
