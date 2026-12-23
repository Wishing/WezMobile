import SwiftUI
import UIKit

enum TerminalTheme {
    // MARK: - SwiftUI Colors
    static let oledBlack = Color(hex: 0x000000)
    static let canvas = Color(hex: 0x0B0E14)
    static let barSecondary = Color(hex: 0x0D1117)
    static let surface = Color(hex: 0x11161F)
    static let modal = Color(hex: 0x151B26)
    static let activeFill = Color(hex: 0x1B2432)
    static let border = Color(hex: 0x232B38)

    static let inkPrimary = Color(hex: 0xE6EDF3)
    static let inkMuted = Color(hex: 0x7D8590)
    static let inkOnAccent = Color(hex: 0x061014)

    static let cyan = Color(hex: 0x39C5CF)
    static let cyanDim = Color(hex: 0x1E4C52)
    static let cyanTint = Color(hex: 0x39C5CF, alpha: Double(0x1F) / 255.0)
    static let emerald = Color(hex: 0x3FB950)
    static let amber = Color(hex: 0xD29922)
    static let crimson = Color(hex: 0xF85149)
    static let crimsonTint = Color(hex: 0xF85149, alpha: Double(0x1F) / 255.0)

    // MARK: - UIColors
    static let uiOledBlack = UIColor(hex: 0x000000)
    static let uiCanvas = UIColor(hex: 0x0B0E14)
    static let uiBarSecondary = UIColor(hex: 0x0D1117)
    static let uiSurface = UIColor(hex: 0x11161F)
    static let uiModal = UIColor(hex: 0x151B26)
    static let uiActiveFill = UIColor(hex: 0x1B2432)
    static let uiBorder = UIColor(hex: 0x232B38)

    static let uiInkPrimary = UIColor(hex: 0xE6EDF3)
    static let uiInkMuted = UIColor(hex: 0x7D8590)
    static let uiInkOnAccent = UIColor(hex: 0x061014)

    static let uiCyan = UIColor(hex: 0x39C5CF)
    static let uiCyanDim = UIColor(hex: 0x1E4C52)
    static let uiCyanTint = UIColor(hex: 0x39C5CF, alpha: CGFloat(0x1F) / 255.0)
    static let uiEmerald = UIColor(hex: 0x3FB950)
    static let uiAmber = UIColor(hex: 0xD29922)
    static let uiCrimson = UIColor(hex: 0xF85149)
    static let uiCrimsonTint = UIColor(hex: 0xF85149, alpha: CGFloat(0x1F) / 255.0)

    // MARK: - Layout Helpers
    static var hairlineDivider: some View {
        Rectangle()
            .fill(border)
            .frame(height: 1)
    }
}

extension View {
    func obsidianCard(
        background: Color = TerminalTheme.surface,
        cornerRadius: CGFloat = 12,
        borderColor: Color = TerminalTheme.border,
        lineWidth: CGFloat = 1
    ) -> some View {
        self
            .background(
                RoundedRectangle(cornerRadius: cornerRadius, style: .continuous)
                    .fill(background)
            )
            .overlay(
                RoundedRectangle(cornerRadius: cornerRadius, style: .continuous)
                    .strokeBorder(borderColor, lineWidth: lineWidth)
            )
    }
}

private extension Color {
    init(hex: UInt32, alpha: Double = 1.0) {
        let r = Double((hex >> 16) & 0xFF) / 255.0
        let g = Double((hex >> 8) & 0xFF) / 255.0
        let b = Double(hex & 0xFF) / 255.0
        self.init(.sRGB, red: r, green: g, blue: b, opacity: alpha)
    }
}

private extension UIColor {
    convenience init(hex: UInt32, alpha: CGFloat = 1.0) {
        let r = CGFloat((hex >> 16) & 0xFF) / 255.0
        let g = CGFloat((hex >> 8) & 0xFF) / 255.0
        let b = CGFloat(hex & 0xFF) / 255.0
        self.init(red: r, green: g, blue: b, alpha: alpha)
    }
}
