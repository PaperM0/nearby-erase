import Foundation

/// Minimal unsigned big integer (little-endian 32-bit limbs) with Montgomery
/// modular exponentiation. Self-contained so the macOS port has no external
/// package dependency and can build offline.
public struct BigUInt: Equatable, Comparable {
    public private(set) var limbs: [UInt32]

    public init() {
        limbs = []
    }

    public init(_ value: UInt64) {
        if value == 0 {
            limbs = []
        } else if value <= UInt64(UInt32.max) {
            limbs = [UInt32(value)]
        } else {
            limbs = [UInt32(value & 0xFFFF_FFFF), UInt32(value >> 32)]
        }
    }

    public init(bigEndianBytes bytes: [UInt8]) {
        var start = 0
        while start < bytes.count && bytes[start] == 0 { start += 1 }
        var result: [UInt32] = []
        var index = bytes.count
        while index > start {
            let chunkStart = max(start, index - 4)
            var value: UInt32 = 0
            for position in chunkStart..<index {
                value = (value << 8) | UInt32(bytes[position])
            }
            result.append(value)
            index = chunkStart
        }
        limbs = result
    }

    public init(bigEndianBytes data: Data) {
        self.init(bigEndianBytes: [UInt8](data))
    }

    init(limbs: [UInt32]) {
        var normalized = limbs
        while let last = normalized.last, last == 0 {
            normalized.removeLast()
        }
        self.limbs = normalized
    }

    public var isZero: Bool { limbs.isEmpty }

    public var bitLength: Int {
        guard let last = limbs.last else { return 0 }
        return (limbs.count - 1) * 32 + (32 - last.leadingZeroBitCount)
    }

    public func bit(at index: Int) -> Bool {
        guard index >= 0 else { return false }
        let limbIndex = index / 32
        guard limbIndex < limbs.count else { return false }
        return (limbs[limbIndex] >> UInt32(index % 32)) & 1 != 0
    }

    /// Big-endian minimal unsigned bytes; zero encodes as [0] (like BigInteger.toByteArray).
    public func minimalUnsigned() -> [UInt8] {
        guard !limbs.isEmpty else { return [0] }
        var out: [UInt8] = []
        out.reserveCapacity(limbs.count * 4)
        for limb in limbs.reversed() {
            out.append(UInt8((limb >> 24) & 0xFF))
            out.append(UInt8((limb >> 16) & 0xFF))
            out.append(UInt8((limb >> 8) & 0xFF))
            out.append(UInt8(limb & 0xFF))
        }
        var start = 0
        while start < out.count - 1 && out[start] == 0 { start += 1 }
        return Array(out[start...])
    }

    public func padded(to count: Int) throws -> [UInt8] {
        let minimal = minimalUnsigned()
        if minimal.count == count { return minimal }
        if minimal.count > count { throw IllegalArgumentError("integer exceeds \(count) bytes") }
        return [UInt8](repeating: 0, count: count - minimal.count) + minimal
    }

    public static func < (lhs: BigUInt, rhs: BigUInt) -> Bool {
        if lhs.limbs.count != rhs.limbs.count { return lhs.limbs.count < rhs.limbs.count }
        for index in stride(from: lhs.limbs.count - 1, through: 0, by: -1) {
            if lhs.limbs[index] != rhs.limbs[index] {
                return lhs.limbs[index] < rhs.limbs[index]
            }
        }
        return false
    }

    public static func + (lhs: BigUInt, rhs: BigUInt) -> BigUInt {
        let count = max(lhs.limbs.count, rhs.limbs.count)
        var result = [UInt32](repeating: 0, count: count + 1)
        var carry: UInt64 = 0
        for index in 0..<count {
            let a = index < lhs.limbs.count ? UInt64(lhs.limbs[index]) : 0
            let b = index < rhs.limbs.count ? UInt64(rhs.limbs[index]) : 0
            let sum = a + b + carry
            result[index] = UInt32(truncatingIfNeeded: sum)
            carry = sum >> 32
        }
        result[count] = UInt32(truncatingIfNeeded: carry)
        return BigUInt(limbs: result)
    }

    /// Subtraction assuming lhs >= rhs.
    public static func - (lhs: BigUInt, rhs: BigUInt) -> BigUInt {
        var result = [UInt32](repeating: 0, count: lhs.limbs.count)
        var borrow: Int64 = 0
        for index in 0..<lhs.limbs.count {
            let a = Int64(lhs.limbs[index])
            let b = index < rhs.limbs.count ? Int64(rhs.limbs[index]) : 0
            var diff = a - b - borrow
            if diff < 0 {
                diff += Int64(1) << 32
                borrow = 1
            } else {
                borrow = 0
            }
            result[index] = UInt32(truncatingIfNeeded: diff)
        }
        return BigUInt(limbs: result)
    }

    public static func * (lhs: BigUInt, rhs: BigUInt) -> BigUInt {
        if lhs.isZero || rhs.isZero { return BigUInt() }
        var result = [UInt32](repeating: 0, count: lhs.limbs.count + rhs.limbs.count)
        for i in 0..<lhs.limbs.count {
            let ai = UInt64(lhs.limbs[i])
            var carry: UInt64 = 0
            for j in 0..<rhs.limbs.count {
                let sum = UInt64(result[i + j]) + ai * UInt64(rhs.limbs[j]) + carry
                result[i + j] = UInt32(truncatingIfNeeded: sum)
                carry = sum >> 32
            }
            var position = i + rhs.limbs.count
            while carry > 0 {
                let sum = UInt64(result[position]) + carry
                result[position] = UInt32(truncatingIfNeeded: sum)
                carry = sum >> 32
                position += 1
            }
        }
        return BigUInt(limbs: result)
    }

    public func shiftLeft1() -> BigUInt {
        if limbs.isEmpty { return BigUInt() }
        var result = [UInt32](repeating: 0, count: limbs.count + 1)
        var carry: UInt32 = 0
        for index in 0..<limbs.count {
            let next = limbs[index] >> 31
            result[index] = (limbs[index] << 1) | carry
            carry = next
        }
        result[limbs.count] = carry
        return BigUInt(limbs: result)
    }

    private func addingSmall(_ value: UInt32) -> BigUInt {
        if limbs.isEmpty { return BigUInt(UInt64(value)) }
        var result = limbs
        var carry = UInt64(value)
        var index = 0
        while carry > 0 && index < result.count {
            let sum = UInt64(result[index]) + carry
            result[index] = UInt32(truncatingIfNeeded: sum)
            carry = sum >> 32
            index += 1
        }
        if carry > 0 { result.append(UInt32(truncatingIfNeeded: carry)) }
        return BigUInt(limbs: result)
    }

    /// Remainder by binary long division. Used only for occasional reductions.
    public func mod(_ modulus: BigUInt) -> BigUInt {
        precondition(!modulus.isZero, "modulus must be non-zero")
        if self < modulus { return self }
        var remainder = BigUInt()
        for index in stride(from: bitLength - 1, through: 0, by: -1) {
            remainder = remainder.shiftLeft1()
            if bit(at: index) { remainder = remainder.addingSmall(1) }
            if remainder >= modulus { remainder = remainder - modulus }
        }
        return remainder
    }

    public func modPow(_ exponent: BigUInt, _ modulus: BigUInt) -> BigUInt {
        MontgomeryContext(modulus: modulus).modPow(self, exponent)
    }
}

/// Montgomery multiplication context for an odd modulus.
public struct MontgomeryContext {
    public let modulus: BigUInt
    private let n: [UInt32]
    private let n0prime: UInt32
    private let r2: [UInt32]
    private let one: [UInt32]

    public init(modulus: BigUInt) {
        precondition(!modulus.isZero && (modulus.limbs[0] & 1) == 1, "Montgomery modulus must be odd")
        self.modulus = modulus
        let n = modulus.limbs
        self.n = n
        var inverse: UInt32 = 1
        for _ in 0..<5 {
            inverse = inverse &* (2 &- n[0] &* inverse)
        }
        self.n0prime = 0 &- inverse
        let totalBits = 32 * n.count
        var r = BigUInt(1)
        for _ in 0..<totalBits {
            r = r.shiftLeft1()
            if r >= modulus { r = r - modulus }
        }
        var r2 = r
        for _ in 0..<totalBits {
            r2 = r2.shiftLeft1()
            if r2 >= modulus { r2 = r2 - modulus }
        }
        self.r2 = MontgomeryContext.pad(r2.limbs, to: n.count)
        self.one = [1] + [UInt32](repeating: 0, count: max(0, n.count - 1))
    }

    private static func pad(_ limbs: [UInt32], to count: Int) -> [UInt32] {
        if limbs.count >= count { return Array(limbs.prefix(count)) }
        return limbs + [UInt32](repeating: 0, count: count - limbs.count)
    }

    private func montMul(_ a: [UInt32], _ b: [UInt32]) -> [UInt32] {
        let k = n.count
        return a.withUnsafeBufferPointer { aBuffer in
            b.withUnsafeBufferPointer { bBuffer in
                n.withUnsafeBufferPointer { nBuffer in
                    let t = UnsafeMutablePointer<UInt32>.allocate(capacity: k + 2)
                    defer { t.deallocate() }
                    t.initialize(repeating: 0, count: k + 2)
                    let aPtr = aBuffer.baseAddress!
                    let bPtr = bBuffer.baseAddress!
                    let nPtr = nBuffer.baseAddress!
                    let n0 = UInt64(n0prime)
                    for i in 0..<k {
                        var carry: UInt64 = 0
                        let bi = UInt64(bPtr[i])
                        for j in 0..<k {
                            let sum = UInt64(t[j]) &+ UInt64(aPtr[j]) &* bi &+ carry
                            t[j] = UInt32(truncatingIfNeeded: sum)
                            carry = sum >> 32
                        }
                        var sum = UInt64(t[k]) &+ carry
                        t[k] = UInt32(truncatingIfNeeded: sum)
                        t[k + 1] = UInt32(sum >> 32)
                        let mLow = UInt32(truncatingIfNeeded: UInt64(t[0]) &* n0)
                        let m64 = UInt64(mLow)
                        var reductionCarry: UInt64 = (UInt64(t[0]) &+ m64 &* UInt64(nPtr[0])) >> 32
                        for j in 1..<k {
                            let value = UInt64(t[j]) &+ m64 &* UInt64(nPtr[j]) &+ reductionCarry
                            t[j - 1] = UInt32(truncatingIfNeeded: value)
                            reductionCarry = value >> 32
                        }
                        sum = UInt64(t[k]) &+ reductionCarry
                        t[k - 1] = UInt32(truncatingIfNeeded: sum)
                        t[k] = t[k + 1] &+ UInt32(sum >> 32)
                    }
                    var result = [UInt32](repeating: 0, count: k)
                    let high = t[k]
                    for j in 0..<k { result[j] = t[j] }
                    if high != 0 || MontgomeryContext.compare(result, n) >= 0 {
                        result = MontgomeryContext.subtract(result, n)
                    }
                    return result
                }
            }
        }
    }

    private static func compare(_ a: [UInt32], _ b: [UInt32]) -> Int {
        for index in stride(from: a.count - 1, through: 0, by: -1) {
            if a[index] != b[index] { return a[index] < b[index] ? -1 : 1 }
        }
        return 0
    }

    private static func subtract(_ a: [UInt32], _ b: [UInt32]) -> [UInt32] {
        var result = [UInt32](repeating: 0, count: a.count)
        var borrow: Int64 = 0
        for index in 0..<a.count {
            var diff = Int64(a[index]) - Int64(b[index]) - borrow
            if diff < 0 {
                diff += Int64(1) << 32
                borrow = 1
            } else {
                borrow = 0
            }
            result[index] = UInt32(truncatingIfNeeded: diff)
        }
        return result
    }

    private func toMontgomery(_ value: BigUInt) -> [UInt32] {
        let reduced = value < modulus ? value : value.mod(modulus)
        let padded = MontgomeryContext.pad(reduced.limbs, to: n.count)
        return montMul(padded, r2)
    }

    private func fromMontgomery(_ value: [UInt32]) -> BigUInt {
        BigUInt(limbs: montMul(value, one))
    }

    public func mulMod(_ a: BigUInt, _ b: BigUInt) -> BigUInt {
        fromMontgomery(montMul(toMontgomery(a), toMontgomery(b)))
    }

    public func modPow(_ base: BigUInt, _ exponent: BigUInt) -> BigUInt {
        if modulus == BigUInt(1) { return BigUInt() }
        if exponent.isZero { return BigUInt(1).mod(modulus) }
        var result = toMontgomery(BigUInt(1))
        let baseMont = toMontgomery(base)
        for index in stride(from: exponent.bitLength - 1, through: 0, by: -1) {
            result = montMul(result, result)
            if exponent.bit(at: index) {
                result = montMul(result, baseMont)
            }
        }
        return fromMontgomery(result)
    }
}
