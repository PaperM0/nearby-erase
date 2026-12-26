import Foundation

/// Protocol-level failure with a user-facing message (mirrors Java ProtocolException).
public struct ProtocolError: Error, LocalizedError, Equatable {
    public let message: String

    public init(_ message: String) {
        self.message = message
    }

    public var errorDescription: String? { message }
}

/// Invalid argument (mirrors Java IllegalArgumentException).
public struct IllegalArgumentError: Error, LocalizedError, Equatable {
    public let message: String

    public init(_ message: String) {
        self.message = message
    }

    public var errorDescription: String? { message }
}

/// Invalid state (mirrors Java IllegalStateException).
public struct IllegalStateError: Error, LocalizedError, Equatable {
    public let message: String

    public init(_ message: String) {
        self.message = message
    }

    public var errorDescription: String? { message }
}

/// Transport / stream failure (mirrors Java IOException on the BLE socket).
public struct TransportError: Error, LocalizedError, Equatable {
    public let message: String

    public init(_ message: String) {
        self.message = message
    }

    public var errorDescription: String? { message }
}

/// Cryptographic failure (mirrors Java GeneralSecurityException).
public struct CryptoError: Error, LocalizedError, Equatable {
    public let message: String

    public init(_ message: String) {
        self.message = message
    }

    public var errorDescription: String? { message }
}

public func errorMessage(_ error: Error?) -> String {
    guard let error else { return "未知错误" }
    if let localized = error as? LocalizedError, let description = localized.errorDescription, !description.isEmpty {
        return description
    }
    let text = String(describing: error)
    return text.isEmpty ? String(describing: type(of: error)) : text
}
