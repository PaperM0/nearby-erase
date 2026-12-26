import Foundation

/// The device's BasicConfig response and the strict profile gate.
///
/// The gate intentionally mirrors the reviewed macOS prototype: only a
/// nearby-recovery-menu session, protocol version 2, messaging and OOB
/// messaging enabled, and EACS advertised as unsupported is considered a
/// match. Other device-reported fields are shown but are not used to unlock
/// the erase command.
public enum BasicConfig {
    public static let keyIntent = "NeRDIntent"
    public static let keyVersion = "NeRDVersionKey"
    public static let keyMessaging = "NeRDSupportsMessaging"
    public static let keyOOB = "NeRDSupportsOOBMessaging"
    public static let keyEACS = "NeRDSupportsEACS"
    public static let keySupportsErase = "NeRDSupportsErase"
    public static let keyEraseEnabled = "NeRDEraseEnabled"
    public static let expectedIntent = "NeRDIntentRecoveryMenu"

    private static let preferredOrder = [
        keyIntent, keyVersion, keyMessaging, keyOOB, keyEACS,
        keySupportsErase, keyEraseEnabled,
    ]

    public static func isAudited(_ config: OpackMap?) -> Bool {
        auditReasons(config).isEmpty
    }

    /// Returns an empty list for a matching profile; otherwise every mismatch found.
    public static func auditReasons(_ config: OpackMap?) -> [String] {
        guard let config else { return ["设备没有返回配置"] }
        var reasons: [String] = []

        let intent = config.get(.string(keyIntent))
        if case .string(let value)? = intent, value == expectedIntent {
            // ok
        } else {
            reasons.append("\(keyIntent) 必须为 \(expectedIntent)，实际为 \(describe(intent))")
        }

        let version = config.get(.string(keyVersion))
        var integralTwo = false
        if case .int(let value)? = version, value == 2 {
            integralTwo = true
        }
        if !integralTwo {
            reasons.append("\(keyVersion) 必须为整数 2，实际为 \(describe(version))")
        }

        let messaging = config.get(.string(keyMessaging))
        if messaging != .bool(true) {
            reasons.append("\(keyMessaging) 必须为 true，实际为 \(describe(messaging))")
        }

        let oob = config.get(.string(keyOOB))
        if oob != .bool(true) {
            reasons.append("\(keyOOB) 必须为 true，实际为 \(describe(oob))")
        }

        let eacs = config.get(.string(keyEACS))
        if eacs != .bool(false) {
            reasons.append("\(keyEACS) 必须为 false，实际为 \(describe(eacs))")
        }
        return reasons
    }

    /// Formats every string-keyed entry, including fields the gate ignores.
    public static func format(_ config: OpackMap?) -> String {
        guard let config else { return "（无配置）" }
        var lines: [String] = []
        for key in preferredOrder where config.contains(.string(key)) {
            lines.append("\(key) = \(describe(config.get(.string(key))))")
        }
        var remaining: [String] = []
        for entry in config.entries {
            guard case .string(let key) = entry.key else { continue }
            if !preferredOrder.contains(key) { remaining.append(key) }
        }
        remaining.sort()
        for key in remaining {
            lines.append("\(key) = \(describe(config.get(.string(key))))")
        }
        return lines.joined(separator: "\n").trimmingCharacters(in: .whitespacesAndNewlines)
    }

    public static func describe(_ value: OpackValue?) -> String {
        guard let value else { return "null" }
        switch value {
        case .null: return "null"
        case .bool(let flag): return flag ? "true" : "false"
        case .int(let number): return String(number)
        case .double(let number): return String(number)
        case .string(let text): return "\"\(text)\""
        case .data(let bytes): return "<data \(bytes.count) bytes>"
        case .array(let items): return "<array \(items.count) items>"
        case .map(let map): return "<dict \(map.count) entries>"
        }
    }

    /// String-keyed copy of a decoded OPACK dictionary.
    public static func stringKeyed(_ raw: OpackMap?) -> OpackMap {
        var out = OpackMap()
        guard let raw else { return out }
        for entry in raw.entries {
            if case .string = entry.key {
                out.putIfAbsent(entry.key, entry.value)
            }
        }
        return out
    }
}
