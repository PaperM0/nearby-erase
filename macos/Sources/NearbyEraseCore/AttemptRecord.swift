import Foundation

/// Summary of the most recent EACS attempt, persisted app-privately so the
/// "one attempt per scan cycle" rule and its result survive process death.
///
/// This closes the cross-process gap F-1 from the independent review: when the
/// app is reopened after an attempt that may have reached the device
/// (IN_PROGRESS / SUCCESS / FAILURE / UNKNOWN), new scans are locked until the
/// person explicitly confirms they have checked the device. NOT_SENT is the
/// only phase that does not block, because no erase command was written.
///
/// It never stores the six-digit code, session keys or any protocol payload:
/// only time, BLE address/UUID, phase and a short sanitized detail line.
public struct AttemptRecord: Equatable {
    public static let phaseInProgress = "IN_PROGRESS"
    public static let phaseSuccess = "SUCCESS"
    public static let phaseFailure = "FAILURE"
    public static let phaseUnknown = "UNKNOWN"
    public static let phaseNotSent = "NOT_SENT"

    public static let maxDetailLength = 160
    public static let unknownAddress = "(未知地址)"

    private static let formatVersion = "v1"

    public let startedAt: Int64
    /// 0 until the attempt reaches a terminal phase.
    public let finishedAt: Int64
    public let address: String
    public let phase: String
    public let detail: String

    private init(startedAt: Int64, finishedAt: Int64, address: String, phase: String, detail: String) {
        self.startedAt = startedAt
        self.finishedAt = finishedAt
        self.address = address
        self.phase = phase
        self.detail = detail
    }

    /// Creates the record written right before the erase worker starts (phase IN_PROGRESS).
    public static func start(address: String?, now: Int64) -> AttemptRecord {
        AttemptRecord(startedAt: now, finishedAt: 0, address: cleanAddress(address),
                      phase: phaseInProgress, detail: "")
    }

    /// Returns a finished copy; the receiver is left untouched.
    public func finish(phase newPhase: String, detail newDetail: String?, now: Int64) throws -> AttemptRecord {
        if !Self.isValidPhase(newPhase) || newPhase == Self.phaseInProgress {
            throw IllegalArgumentError("not a terminal phase: \(newPhase)")
        }
        return AttemptRecord(startedAt: startedAt, finishedAt: max(now, 0), address: address,
                             phase: newPhase, detail: Self.sanitizeDetail(newDetail))
    }

    public var isFinished: Bool {
        phase != Self.phaseInProgress
    }

    /// True when a new scan must stay locked until the person explicitly
    /// confirms the device state. Only NOT_SENT (nothing was written) is safe.
    public var isBlocking: Bool {
        phase != Self.phaseNotSent
    }

    public func phaseLabel() -> String {
        switch phase {
        case Self.phaseInProgress: return "进行中（无结果记录）"
        case Self.phaseSuccess: return "设备回报成功"
        case Self.phaseFailure: return "设备回报失败"
        case Self.phaseUnknown: return "结果未知"
        case Self.phaseNotSent: return "未发送"
        default: return phase
        }
    }

    /// One-sentence safety guidance shown in the banner dialog.
    public func guidance() -> String {
        switch phase {
        case Self.phaseInProgress:
            return "上次抹除流程没有记录到结果（进程被结束、崩溃或仍在进行）。命令可能已经送达设备；"
                + "在确认设备状态之前，不要重新扫描或再次尝试。"
        case Self.phaseSuccess:
            return "设备上次回报 EACS 标记成功。不要重复发送；请以设备重启后的屏幕与系统版本为准。"
        case Self.phaseFailure:
            return "设备上次报告 EACS 失败（或返回错误）。不要连续重试；先冷却并确认设备状态。"
        case Self.phaseUnknown:
            return "上次命令可能已经送达设备，但没有收到明确状态。请等待设备反应；不要重试。"
        case Self.phaseNotSent:
            return "上次在发送前就结束了，没有发出抹除命令。排查原因后可以重新开始。"
        default:
            return ""
        }
    }

    /// e.g. `12-22 14:03 · AA:BB:CC:DD:EE:FF · 结果未知`.
    public func summaryLine(timeZone: TimeZone = .current) -> String {
        "\(Self.formatTime(startedAt, timeZone: timeZone)) · \(address) · \(phaseLabel())"
    }

    public static func formatTime(_ epochMillis: Int64, timeZone: TimeZone) -> String {
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.dateFormat = "MM-dd HH:mm"
        formatter.timeZone = timeZone
        return formatter.string(from: Date(timeIntervalSince1970: Double(epochMillis) / 1000.0))
    }

    /// Single line, trimmed, bounded; used for both display and storage.
    public static func sanitizeDetail(_ raw: String?) -> String {
        guard let raw else { return "" }
        var oneLine = raw
            .replacingOccurrences(of: "\r", with: " ")
            .replacingOccurrences(of: "\n", with: " ")
            .replacingOccurrences(of: "\t", with: " ")
            .trimmingCharacters(in: .whitespacesAndNewlines)
        while oneLine.contains("  ") {
            oneLine = oneLine.replacingOccurrences(of: "  ", with: " ")
        }
        if oneLine.count > maxDetailLength {
            let prefix = String(oneLine.prefix(maxDetailLength - 1)).trimmingCharacters(in: .whitespacesAndNewlines)
            oneLine = prefix + "…"
        }
        return oneLine
    }

    /// Plain-text encoding stored in the app-private attempt file (never JSON, never protocol data).
    public func encode() -> String {
        Self.formatVersion + "\n" + String(startedAt) + "\n" + String(finishedAt) + "\n"
            + Self.oneLine(address) + "\n" + phase + "\n" + Self.oneLine(detail)
    }

    /// Returns nil for nil/corrupt/unknown input instead of throwing.
    public static func decode(_ encoded: String?) -> AttemptRecord? {
        guard let encoded, !encoded.isEmpty else { return nil }
        let parts = encoded.components(separatedBy: "\n")
        guard parts.count == 6, parts[0] == formatVersion else { return nil }
        guard let startedAt = Int64(parts[1]), let finishedAt = Int64(parts[2]) else { return nil }
        let phase = parts[4]
        guard startedAt > 0, finishedAt >= 0, isValidPhase(phase) else { return nil }
        if phase == phaseInProgress && finishedAt != 0 { return nil }
        return AttemptRecord(startedAt: startedAt, finishedAt: finishedAt,
                             address: cleanAddress(parts[3]), phase: phase,
                             detail: sanitizeDetail(parts[5]))
    }

    private static func isValidPhase(_ value: String) -> Bool {
        value == phaseInProgress || value == phaseSuccess || value == phaseFailure
            || value == phaseUnknown || value == phaseNotSent
    }

    private static func cleanAddress(_ raw: String?) -> String {
        let value = oneLine(raw)
        return value.isEmpty ? unknownAddress : value
    }

    private static func oneLine(_ raw: String?) -> String {
        guard let raw else { return "" }
        return raw
            .replacingOccurrences(of: "\r", with: " ")
            .replacingOccurrences(of: "\n", with: " ")
            .replacingOccurrences(of: "\t", with: " ")
            .trimmingCharacters(in: .whitespacesAndNewlines)
    }
}
