import SwiftUI
import UIKit

enum TerminalTheme {
    // MARK: - SwiftUI Colors
    static let oledBlack = SharedThemeTokens.oledBlack
    static let canvas = SharedThemeTokens.canvas
    static let barSecondary = SharedThemeTokens.barSecondary
    static let surface = SharedThemeTokens.surface
    static let modal = SharedThemeTokens.modal
    static let activeFill = SharedThemeTokens.activeFill
    static let border = SharedThemeTokens.border

    static let inkPrimary = SharedThemeTokens.inkPrimary
    static let inkMuted = SharedThemeTokens.inkMuted
    static let inkOnAccent = SharedThemeTokens.inkOnAccent

    static let cyan = SharedThemeTokens.cyan
    static let cyanDim = SharedThemeTokens.cyanDim
    static let cyanTint = SharedThemeTokens.cyanTint
    static let emerald = SharedThemeTokens.emerald
    static let amber = SharedThemeTokens.amber
    static let crimson = SharedThemeTokens.crimson
    static let crimsonTint = SharedThemeTokens.crimsonTint

    // MARK: - UIColors
    static let uiOledBlack = SharedThemeTokens.uiOledBlack
    static let uiCanvas = SharedThemeTokens.uiCanvas
    static let uiBarSecondary = SharedThemeTokens.uiBarSecondary
    static let uiSurface = SharedThemeTokens.uiSurface
    static let uiModal = SharedThemeTokens.uiModal
    static let uiActiveFill = SharedThemeTokens.uiActiveFill
    static let uiBorder = SharedThemeTokens.uiBorder

    static let uiInkPrimary = SharedThemeTokens.uiInkPrimary
    static let uiInkMuted = SharedThemeTokens.uiInkMuted
    static let uiInkOnAccent = SharedThemeTokens.uiInkOnAccent

    static let uiCyan = SharedThemeTokens.uiCyan
    static let uiCyanDim = SharedThemeTokens.uiCyanDim
    static let uiCyanTint = SharedThemeTokens.uiCyanTint
    static let uiEmerald = SharedThemeTokens.uiEmerald
    static let uiAmber = SharedThemeTokens.uiAmber
    static let uiCrimson = SharedThemeTokens.uiCrimson
    static let uiCrimsonTint = SharedThemeTokens.uiCrimsonTint

    // MARK: - Layout Helpers
    static var hairlineDivider: some View {
        Rectangle()
            .fill(border)
            .frame(height: SharedThemeTokens.borderWidthDp)
    }

    static func obsidianSectionHeader(_ title: String) -> some View {
        Text(title)
            .font(.system(size: 11, weight: .bold))
            .tracking(0.8)
            .foregroundStyle(cyan)
            .textCase(.uppercase)
    }
}

extension View {
    func obsidianCard(
        background: Color = TerminalTheme.surface,
        cornerRadius: CGFloat = SharedThemeTokens.cardCornerRadiusDp,
        borderColor: Color = TerminalTheme.border,
        lineWidth: CGFloat = SharedThemeTokens.borderWidthDp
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
