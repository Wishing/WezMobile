import CoreGraphics
import Foundation

enum TerminalZoom {
    static let minPercent = SharedAppConfig.zoomMinPercent
    static let maxPercent = SharedAppConfig.zoomMaxPercent
    static let stepPercent = SharedAppConfig.zoomStepPercent
    static let defaultPercent = SharedAppConfig.zoomDefaultPercent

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
        let densityScale = max(Float(densityDpi), SharedAppConfig.zoomMinDensityDpi) / SharedAppConfig.zoomBaseDensityDpi
        let zoom = Float(clamp(percent)) / 100.0
        let cellWidth = max(1, Int((SharedAppConfig.zoomBaseCellWidth * densityScale * zoom).rounded()))
        let cellHeight = max(1, Int((SharedAppConfig.zoomBaseCellHeight * densityScale * zoom).rounded()))
        return (width: cellWidth, height: cellHeight)
    }

    static func gridDimensions(widthPx: Int, heightPx: Int, cellWidth: Int, cellHeight: Int) -> (cols: Int, rows: Int) {
        let cols = max(1, widthPx / max(1, cellWidth))
        let rows = max(1, heightPx / max(1, cellHeight))
        return (cols: cols, rows: rows)
    }
}
