import SwiftUI

enum Theme {
    static let bg = Color(hex: 0x080C11)
    static let card = Color(hex: 0x0F1621)
    static let surface = Color(hex: 0x161F2C)
    static let textMain = Color(hex: 0xF3F7FC)
    static let textMuted = Color(hex: 0x91A1B4)
    static let textFaint = Color(hex: 0x6E7F93)
    static let accent = Color(hex: 0x38BDF8)
    static let green = Color(hex: 0x22C55E)
    static let amber = Color(hex: 0xF59E0B)
    static let red = Color(hex: 0xEF4444)
    static let accentDark = Color(hex: 0x0B2C42)
    static let amberDark = Color(hex: 0x3B2A09)
    static let greenDark = Color(hex: 0x123B27)
    static let redDark = Color(hex: 0x3B1518)
    static let warningText = Color(hex: 0xF2D39A)
    static let border = Color(hex: 0x1E2A3A)
}

extension Color {
    init(hex: UInt32) {
        self.init(.sRGB,
                  red: Double((hex >> 16) & 0xFF) / 255.0,
                  green: Double((hex >> 8) & 0xFF) / 255.0,
                  blue: Double(hex & 0xFF) / 255.0,
                  opacity: 1.0)
    }
}

extension StatusTone {
    var background: Color {
        switch self {
        case .neutral: return Theme.surface
        case .accent: return Theme.accentDark
        case .green: return Theme.greenDark
        case .amber: return Theme.amberDark
        case .red: return Theme.redDark
        }
    }

    var foreground: Color {
        switch self {
        case .neutral: return Theme.textMuted
        case .accent: return Theme.accent
        case .green: return Theme.green
        case .amber: return Theme.amber
        case .red: return Theme.red
        }
    }
}

enum ButtonTone {
    case primary
    case danger
    case secondary

    var background: Color {
        switch self {
        case .primary: return Theme.accentDark
        case .danger: return Theme.redDark
        case .secondary: return Theme.surface
        }
    }

    var foreground: Color {
        switch self {
        case .primary: return Theme.accent
        case .danger: return Theme.red
        case .secondary: return Theme.textMain
        }
    }

    var border: Color {
        switch self {
        case .primary: return Theme.accent.opacity(0.45)
        case .danger: return Theme.red.opacity(0.45)
        case .secondary: return Theme.border
        }
    }
}
