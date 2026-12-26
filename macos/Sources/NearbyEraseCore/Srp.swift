import Foundation

/// SRP-6a client for Apple's pairing setup (RFC 5054 3072-bit group, g = 5,
/// SHA-512, username `Pair-Setup`).
///
/// This matches the observed Apple implementation: the client's private
/// exponent is 32 random bytes interpreted as an unsigned integer plus 3072.
/// Only the client half is implemented here; the offline test server computes
/// the matching server half independently.
public enum Srp {
    private static let primeHex =
        "ffffffffffffffffc90fdaa22168c234c4c6628b80dc1cd129024e088a67cc74"
        + "020bbea63b139b22514a08798e3404ddef9519b3cd3a431b302b0a6df25f1437"
        + "4fe1356d6d51c245e485b576625e7ec6f44c42e9a637ed6b0bff5cb6f406b7ed"
        + "ee386bfb5a899fa5ae9f24117c4b1fe649286651ece45b3dc2007cb8a163bf05"
        + "98da48361c55d39a69163fa8fd24cf5f83655d23dca3ad961c62f356208552bb"
        + "9ed529077096966d670c354e4abc9804f1746c08ca18217c32905e462e36ce3b"
        + "e39e772c180e86039b2783a2ec07a28fb5c55df06f4c52c9de2bcbf6955817183"
        + "995497cea956ae515d2261898fa051015728e5a8aaac42dad33170d04507a33a"
        + "85521abdf1cba64ecfb850458dbef0a8aea71575d060c7db3970f85a6e1e4c7a"
        + "bf5ae8cdb0933d71e8c94e04a25619dcee3d2261ad2ee6bf12ffa06d98a0864d"
        + "87602733ec86a64521f2b18177b200cbbe117577a615d6c770988c0bad946e20"
        + "8e24fa074e5ab3143db5bfce0fd108e4b82d120a93ad2caffffffffffffffff"

    public static let nBytes: Data = {
        guard let raw = try? Hex.decode(primeHex), raw.count == 384 else {
            fatalError("bad SRP prime length")
        }
        return raw
    }()
    public static let gBytes = Data([5])
    public static let username = Data("Pair-Setup".utf8)
    public static let N: BigUInt = {
        let value = BigUInt(bigEndianBytes: nBytes)
        guard value.bitLength == 3072 else { fatalError("bad SRP prime size") }
        return value
    }()
    public static let G = BigUInt(5)

    public struct ClientKeys {
        public let clientPublicA: Data
        public let clientProof: Data
        public let expectedServerProof: Data
        public var sharedSecret: Data

        /// Overwrites the shared secret when the caller is done with it.
        public mutating func wipe() {
            sharedSecret = Data(count: sharedSecret.count)
        }
    }

    public static func compute(salt: Data, serverPublicB: Data, code: String) throws -> ClientKeys {
        try compute(salt: salt, serverPublicB: serverPublicB, code: code, seed: Crypto.randomBytes(32))
    }

    /// Testable form with an explicit 32-byte private seed. The same seed and
    /// server challenge always produce the same A, proofs and shared secret.
    public static func compute(salt: Data, serverPublicB: Data, code: String, seed: Data) throws -> ClientKeys {
        if salt.isEmpty { throw IllegalArgumentError("SRP salt is empty") }
        if salt.count > 64 { throw IllegalArgumentError("SRP salt is too long") }
        if serverPublicB.isEmpty || serverPublicB.count > 384 {
            throw IllegalArgumentError("invalid SRP server public key B length")
        }
        if seed.isEmpty { throw IllegalArgumentError("SRP seed is empty") }

        let serverB = BigUInt(bigEndianBytes: serverPublicB)
        if serverB.isZero || serverB >= N {
            throw IllegalArgumentError("SRP server public key B out of range")
        }

        let context = MontgomeryContext(modulus: N)
        let a = BigUInt(bigEndianBytes: seed) + BigUInt(3072)
        let publicA = context.modPow(G, a)
        if publicA.isZero { throw IllegalStateError("degenerate SRP public key A") }
        let aBytes = Data(publicA.minimalUnsigned())

        let k = BigUInt(bigEndianBytes: Crypto.sha512(nBytes, try padTo384(gBytes)))
        if k.isZero { throw IllegalStateError("SRP multiplier k == 0") }
        let u = BigUInt(bigEndianBytes: Crypto.sha512(try padTo384(aBytes), try padTo384(serverPublicB)))
        if u.isZero { throw IllegalStateError("SRP scrambling parameter u == 0") }

        let inner = Crypto.sha512(username, Data([0x3A]), Data(code.utf8))
        let x = BigUInt(bigEndianBytes: Crypto.sha512(salt, inner))

        let gx = context.modPow(G, x)
        let kgx = context.mulMod(k, gx)
        let base: BigUInt
        if serverB >= kgx {
            base = serverB - kgx
        } else {
            base = (serverB + N) - kgx
        }
        let exponent = a + (u * x)
        let s = context.modPow(base, exponent)
        if s.isZero { throw IllegalStateError("degenerate SRP shared secret") }
        let sharedSecret = Crypto.sha512(Data(s.minimalUnsigned()))

        let hn = Crypto.sha512(nBytes)
        let hg = Crypto.sha512(gBytes)
        var mixed = Data(count: 64)
        for index in 0..<64 {
            mixed[index] = hn[index] ^ hg[index]
        }

        let m1 = Crypto.sha512(mixed, Crypto.sha512(username), salt, aBytes, serverPublicB, sharedSecret)
        let m2 = Crypto.sha512(aBytes, m1, sharedSecret)
        return ClientKeys(clientPublicA: aBytes, clientProof: m1, expectedServerProof: m2, sharedSecret: sharedSecret)
    }

    public static func minimalUnsigned(_ value: BigUInt) -> Data {
        Data(value.minimalUnsigned())
    }

    public static func padTo384(_ data: Data) throws -> Data {
        if data.count == 384 { return data }
        if data.count > 384 { throw IllegalArgumentError("integer exceeds 384 bytes") }
        return Data(count: 384 - data.count) + data
    }
}
