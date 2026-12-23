import SwiftUI
import UIKit

struct TerminalGridPreviewView: View {
    let zoomPercent: Int
    var viewportWidthPx: Int = Int((UIScreen.main.bounds.width * UIScreen.main.scale).rounded())
    var viewportHeightPx: Int = Int((UIScreen.main.bounds.height * 0.62 * UIScreen.main.scale).rounded())
    var densityDpi: Int32 = Int32((UIScreen.main.scale * 160.0).rounded())

    private var cellSize: (width: Int, height: Int) {
        TerminalZoom.cellSizePx(densityDpi: densityDpi, percent: zoomPercent)
    }

    private var grid: (cols: Int, rows: Int) {
        TerminalZoom.gridDimensions(
            widthPx: viewportWidthPx,
            heightPx: viewportHeightPx,
            cellWidth: cellSize.width,
            cellHeight: cellSize.height
        )
    }

    var body: some View {
        let previewCols = min(max(grid.cols, 12), 28)
        let previewRows = min(max(grid.rows, 6), 14)

        VStack(alignment: .leading, spacing: 8) {
            HStack {
                Text(L10n.tr("settings.grid_preview"))
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(TerminalTheme.inkMuted)
                Spacer()
                Text(L10n.tr("settings.grid_dimensions", grid.cols, grid.rows))
                    .font(.system(size: 12, weight: .semibold, design: .monospaced))
                    .foregroundStyle(TerminalTheme.cyan)
            }

            GeometryReader { geo in
                let w = geo.size.width
                let h = geo.size.height
                let stepX = w / CGFloat(previewCols)
                let stepY = h / CGFloat(previewRows)

                ZStack(alignment: .topLeading) {
                    Path { path in
                        for col in 0...previewCols {
                            let x = CGFloat(col) * stepX
                            path.move(to: CGPoint(x: x, y: 0))
                            path.addLine(to: CGPoint(x: x, y: h))
                        }
                        for row in 0...previewRows {
                            let y = CGFloat(row) * stepY
                            path.move(to: CGPoint(x: 0, y: y))
                            path.addLine(to: CGPoint(x: w, y: y))
                        }
                    }
                    .stroke(TerminalTheme.cyan.opacity(0.22), lineWidth: 0.75)

                    VStack(alignment: .leading, spacing: 2) {
                        Text("$ wezterm cli list")
                            .foregroundStyle(TerminalTheme.emerald)
                        Text("  \(grid.cols)x\(grid.rows) @ \(zoomPercent)%")
                            .foregroundStyle(TerminalTheme.inkPrimary)
                    }
                    .font(.system(size: max(8, min(14, 11 * CGFloat(zoomPercent) / 100.0)), design: .monospaced))
                    .padding(8)
                }
                .background(TerminalTheme.oledBlack)
                .clipShape(RoundedRectangle(cornerRadius: 8, style: .continuous))
                .overlay(
                    RoundedRectangle(cornerRadius: 8, style: .continuous)
                        .stroke(TerminalTheme.cyan.opacity(0.7), lineWidth: 1)
                )
            }
            .frame(height: 92)
        }
    }
}
