import Foundation

/// Nearby Recovery advertisement filter, ported from MainActivity.
///
/// CoreBluetooth's manufacturer data for Apple includes the two-byte company
/// ID (0x4C 0x00); some stacks strip it. Both forms are accepted. Matches AD
/// type 0x0F with action/subtype 0x25 and the high-flag length rule.
public enum AdvertisementFilter {
    public static func isNearbyRecoveryAdvertisement(_ data: Data?) -> Bool {
        guard let data, data.count >= 2 else { return false }
        let bytes = [UInt8](data)
        var offset = 0
        if bytes.count >= 4 && bytes[0] == 0x4C && bytes[1] == 0x00 { offset = 2 }
        while offset + 1 < bytes.count {
            let type = Int(bytes[offset])
            offset += 1
            if type == 0 { break }
            if offset >= bytes.count { return false }
            let length = Int(bytes[offset])
            offset += 1
            if length > bytes.count - offset { return false }
            if type == 0x0F && length >= 3 && bytes[offset + 1] == 0x25 {
                let flags = bytes[offset]
                if (flags & 0x80) != 0 && length < 5 { return false }
                return true
            }
            offset += length
        }
        return false
    }
}
