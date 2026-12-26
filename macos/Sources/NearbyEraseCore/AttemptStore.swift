import Foundation

/// Persistence for the last erase attempt and its log snapshot (macOS
/// counterpart of the Android SharedPreferences keys).
public protocol AttemptStoring: AnyObject {
    func loadAttempt() -> AttemptRecord?
    func loadLog() -> String?
    @discardableResult func saveAttempt(_ record: AttemptRecord) -> Bool
    @discardableResult func saveLog(_ snapshot: String) -> Bool
    @discardableResult func clearLog() -> Bool
    @discardableResult func clear() -> Bool
}

/// Stores two plain-text files under Application Support:
/// `last_attempt` (AttemptRecord.encode) and `last_attempt_log`.
///
/// The app is not sandboxed, so this is a user-level data directory (not an
/// OS-enforced private container). The directory is created with 0700 and the
/// files with 0600 permissions to limit access by other users on the Mac.
public final class FileAttemptStore: AttemptStoring {
    public let directory: URL
    private let attemptURL: URL
    private let logURL: URL

    public init(directory: URL) {
        self.directory = directory
        self.attemptURL = directory.appendingPathComponent("last_attempt")
        self.logURL = directory.appendingPathComponent("last_attempt_log")
    }

    public static func defaultDirectory(mock: Bool) -> URL {
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? URL(fileURLWithPath: NSHomeDirectory()).appendingPathComponent("Library/Application Support", isDirectory: true)
        return base.appendingPathComponent(mock ? "NearbyEraseMock" : "NearbyErase", isDirectory: true)
    }

    private func ensureDirectory() {
        try? FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true,
                                                 attributes: [.posixPermissions: 0o700])
        try? FileManager.default.setAttributes([.posixPermissions: 0o700], ofItemAtPath: directory.path)
    }

    private func write(_ data: Data, to url: URL) -> Bool {
        ensureDirectory()
        do {
            try data.write(to: url, options: .atomic)
            try? FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: url.path)
            return true
        } catch {
            return false
        }
    }

    public func loadAttempt() -> AttemptRecord? {
        guard let text = try? String(contentsOf: attemptURL, encoding: .utf8) else { return nil }
        return AttemptRecord.decode(text)
    }

    public func loadLog() -> String? {
        try? String(contentsOf: logURL, encoding: .utf8)
    }

    @discardableResult
    public func saveAttempt(_ record: AttemptRecord) -> Bool {
        write(Data(record.encode().utf8), to: attemptURL)
    }

    @discardableResult
    public func saveLog(_ snapshot: String) -> Bool {
        write(Data(snapshot.utf8), to: logURL)
    }

    @discardableResult
    public func clearLog() -> Bool {
        do {
            if FileManager.default.fileExists(atPath: logURL.path) {
                try FileManager.default.removeItem(at: logURL)
            }
            return true
        } catch {
            return false
        }
    }

    @discardableResult
    public func clear() -> Bool {
        var ok = true
        for url in [attemptURL, logURL] {
            do {
                if FileManager.default.fileExists(atPath: url.path) {
                    try FileManager.default.removeItem(at: url)
                }
            } catch {
                ok = false
            }
        }
        return ok
    }
}

/// In-memory store used by offline tests.
public final class MemoryAttemptStore: AttemptStoring {
    public var attemptText: String?
    public var logText: String?

    public init() {}

    public func loadAttempt() -> AttemptRecord? {
        AttemptRecord.decode(attemptText)
    }

    public func loadLog() -> String? {
        logText
    }

    @discardableResult
    public func saveAttempt(_ record: AttemptRecord) -> Bool {
        attemptText = record.encode()
        return true
    }

    @discardableResult
    public func saveLog(_ snapshot: String) -> Bool {
        logText = snapshot
        return true
    }

    @discardableResult
    public func clearLog() -> Bool {
        logText = nil
        return true
    }

    @discardableResult
    public func clear() -> Bool {
        attemptText = nil
        logText = nil
        return true
    }
}

/// Fault-injection store for testing fail-closed persistence paths.
public final class FailingAttemptStore: AttemptStoring {
    public var failAttemptSaves: Bool
    public var failLogSaves: Bool

    public init(failAttemptSaves: Bool = true, failLogSaves: Bool = true) {
        self.failAttemptSaves = failAttemptSaves
        self.failLogSaves = failLogSaves
    }

    public func loadAttempt() -> AttemptRecord? { nil }

    public func loadLog() -> String? { nil }

    @discardableResult
    public func saveAttempt(_ record: AttemptRecord) -> Bool { !failAttemptSaves }

    @discardableResult
    public func saveLog(_ snapshot: String) -> Bool { !failLogSaves }

    @discardableResult
    public func clearLog() -> Bool { true }

    @discardableResult
    public func clear() -> Bool { true }
}
