import Foundation
import CryptoKit
import Security

/// Cryptographic primitives used by the pairing and encrypted-frame layers.
public enum Crypto {
    public static let sha512Length = 64
    public static let keyLength = 32
    public static let nonceLength = 12
    public static let authTagLength = 16

    public static func randomBytes(_ count: Int) -> Data {
        var data = Data(count: count)
        if count > 0 {
            let status = data.withUnsafeMutableBytes { buffer -> OSStatus in
                SecRandomCopyBytes(kSecRandomDefault, count, buffer.baseAddress!)
            }
            precondition(status == errSecSuccess, "SecRandomCopyBytes failed (\(status))")
        }
        return data
    }

    public static func sha512(_ parts: Data...) -> Data {
        sha512(parts)
    }

    public static func sha512(_ parts: [Data]) -> Data {
        var hasher = SHA512()
        for part in parts where !part.isEmpty {
            hasher.update(data: part)
        }
        return Data(hasher.finalize())
    }

    public static func constantTimeEquals(_ a: Data?, _ b: Data?) -> Bool {
        guard let a, let b, a.count == b.count else { return false }
        var difference: UInt8 = 0
        for index in 0..<a.count {
            difference |= a[index] ^ b[index]
        }
        return difference == 0
    }

    /// HKDF-SHA512 (RFC 5869) with an empty salt treated as 64 zero bytes and
    /// the info string used verbatim, without a trailing NUL.
    public static func hkdfSha512(ikm: Data, salt: Data?, info: Data?, length: Int) throws -> Data {
        if length < 0 || length > 255 * sha512Length {
            throw IllegalArgumentError("bad HKDF length")
        }
        if length == 0 { return Data() }
        let effectiveSalt = (salt == nil || salt!.isEmpty) ? Data(count: sha512Length) : salt!
        let prkKey = SymmetricKey(data: Data(HMAC<SHA512>.authenticationCode(for: ikm, using: SymmetricKey(data: effectiveSalt))))
        var previous = Data()
        var output = Data()
        output.reserveCapacity(length)
        var counter: UInt8 = 1
        while output.count < length {
            var input = Data()
            input.append(previous)
            if let info, !info.isEmpty { input.append(info) }
            input.append(counter)
            previous = Data(HMAC<SHA512>.authenticationCode(for: input, using: prkKey))
            output.append(previous)
            counter = counter &+ 1
        }
        return Data(output.prefix(length))
    }

    public static func hkdfSha512(ikm: Data, info: String?, length: Int) throws -> Data {
        try hkdfSha512(ikm: ikm, salt: nil, info: info.map { Data($0.utf8) }, length: length)
    }

    public static func chacha20Poly1305Encrypt(key: Data, nonce: Data, aad: Data?, plaintext: Data) throws -> Data {
        guard key.count == keyLength else { throw CryptoError("ChaCha20-Poly1305 key must be 32 bytes") }
        guard nonce.count == nonceLength else { throw CryptoError("ChaCha20-Poly1305 nonce must be 12 bytes") }
        do {
            let nonceValue = try ChaChaPoly.Nonce(data: nonce)
            let sealed = try ChaChaPoly.seal(plaintext, using: SymmetricKey(data: key), nonce: nonceValue, authenticating: aad ?? Data())
            var combined = Data()
            combined.reserveCapacity(sealed.ciphertext.count + sealed.tag.count)
            combined.append(sealed.ciphertext)
            combined.append(sealed.tag)
            return combined
        } catch {
            throw CryptoError(errorMessage(error))
        }
    }

    public static func chacha20Poly1305Decrypt(key: Data, nonce: Data, aad: Data?, ciphertext: Data) throws -> Data {
        guard key.count == keyLength else { throw CryptoError("ChaCha20-Poly1305 key must be 32 bytes") }
        guard nonce.count == nonceLength else { throw CryptoError("ChaCha20-Poly1305 nonce must be 12 bytes") }
        guard ciphertext.count >= authTagLength else { throw CryptoError("ciphertext too short") }
        do {
            let nonceValue = try ChaChaPoly.Nonce(data: nonce)
            let body = ciphertext.prefix(ciphertext.count - authTagLength)
            let tag = ciphertext.suffix(authTagLength)
            let box = try ChaChaPoly.SealedBox(nonce: nonceValue, ciphertext: body, tag: tag)
            return try ChaChaPoly.open(box, using: SymmetricKey(data: key), authenticating: aad ?? Data())
        } catch {
            throw CryptoError(errorMessage(error))
        }
    }

    /// Little-endian 96-bit nonce increment, matching Apple's stream counter.
    public static func incrementNonce(_ nonce: inout Data) throws {
        guard nonce.count == nonceLength else { throw IllegalArgumentError("nonce must be 12 bytes") }
        var bytes = [UInt8](nonce)
        for index in 0..<bytes.count {
            let value = Int(bytes[index]) + 1
            bytes[index] = UInt8(value & 0xFF)
            if (value & 0xFF) != 0 { break }
        }
        nonce = Data(bytes)
    }
}
