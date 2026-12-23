import CoreGraphics
import Foundation

enum TerminalZoom {
    static let minPercent = 50
    static let maxPercent = 200
    static let stepPercent = 5
    static let defaultPercent = 100

    private static let userDefaultsKey = "terminal_zoom_percent"

    static func clamp(_ percent: Int) -> Int {
        min(max(percent, minPercent), maxPercent)
    }

    static func scalePercent(startPercent: Int, cumulativeScaleFactor: CGFloat) -> Int {
        guard cumulativeScaleFactor.isFinite, cumulativeScaleFactor > 0 else {
            return clamp(startPercent)
        }
        let raw = Double(clamp(startPercent)) * Double(cumulativeScaleFactor)
        let snapped = Int((raw / Double(stepPercent)).rounded()) * stepPercent
        return clamp(snapped)
    }

    static func load() -> Int {
        guard UserDefaults.standard.object(forKey: userDefaultsKey) != nil else {
            return defaultPercent
        }
        return clamp(UserDefaults.standard.integer(forKey: userDefaultsKey))
    }

    static func save(_ percent: Int) {
        UserDefaults.standard.set(clamp(percent), forKey: userDefaultsKey)
    }

    static func cellSizePx(densityDpi: Int32, percent: Int) -> (width: Int, height: Int) {
        let densityScale = max(Float(densityDpi), 120.0) / 160.0
        let zoom = Float(clamp(percent)) / 100.0
        let cellWidth = max(1, Int((11.0 * densityScale * zoom).rounded()))
        let cellHeight = max(1, Int((21.0 * densityScale * zoom).rounded()))
        return (width: cellWidth, height: cellHeight)
    }

    static func gridDimensions(widthPx: Int, heightPx: Int, cellWidth: Int, cellHeight: Int) -> (cols: Int, rows: Int) {
        let cols = max(1, widthPx / max(1, cellWidth))
        let rows = max(1, heightPx / max(1, cellHeight))
        return (cols: cols, rows: rows)
    }
}
