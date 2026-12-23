import Combine
import Foundation
import UIKit

@MainActor
final class TerminalSelectionController: ObservableObject {
    enum MenuMode {
        case normal
        case pasteOnly
        case inputBox
    }

    @Published var isSelectionActive = false
    @Published var isPasteOnlyActive = false
    @Published var menuMode: MenuMode = .normal
    @Published var detectedLink: String?
    @Published var menuAnchorRect: CGRect?
    @Published var exportShareText: String?

    var onSelectionOverlayRefresh: (() -> Void)?

    func showSelection(mode: MenuMode, anchorRect: CGRect?) {
        menuMode = mode
        menuAnchorRect = anchorRect
        switch mode {
        case .pasteOnly:
            isSelectionActive = false
            isPasteOnlyActive = true
            detectedLink = nil
        case .normal, .inputBox:
            isSelectionActive = true
            isPasteOnlyActive = false
            detectedLink = RustBridge.selectionDetectLink()
        }
        onSelectionOverlayRefresh?()
    }

    func refreshBounds() {
        guard isSelectionActive else { return }
        detectedLink = RustBridge.selectionDetectLink()
        if let bounds = RustBridge.selectionBounds(), bounds.count >= 6 {
            let scale = max(UIScreen.main.scale, 1.0)
            let minX = min(CGFloat(bounds[0]), CGFloat(bounds[3])) / scale
            let maxX = max(CGFloat(bounds[0]), CGFloat(bounds[3])) / scale
            let minY = min(CGFloat(bounds[1]), CGFloat(bounds[4])) / scale
            let maxY = max(
                CGFloat(bounds[1]) + CGFloat(bounds[2]),
                CGFloat(bounds[4]) + CGFloat(bounds[5])
            ) / scale
            menuAnchorRect = CGRect(
                x: minX,
                y: minY,
                width: max(1, maxX - minX),
                height: max(1, maxY - minY)
            )
        }
        onSelectionOverlayRefresh?()
    }

    func copySmart() {
        if let text = RustBridge.selectionText(), !text.isEmpty {
            UIPasteboard.general.string = text
        }
        clear()
    }

    func copyRaw() {
        if let text = RustBridge.selectionRawText(), !text.isEmpty {
            UIPasteboard.general.string = text
        }
        clear()
    }

    func openOrCopyLink() {
        if let link = detectedLink, !link.isEmpty {
            UIPasteboard.general.string = link
            if let url = URL(string: link), UIApplication.shared.canOpenURL(url) {
                UIApplication.shared.open(url)
            }
        }
        clear()
    }

    func selectAll() {
        if RustBridge.selectionSelectAll() {
            isSelectionActive = true
            isPasteOnlyActive = false
            menuMode = .normal
            refreshBounds()
        }
    }

    func paste() {
        if let text = UIPasteboard.general.string, !text.isEmpty {
            _ = RustBridge.sshWriteText(text)
        }
        clear()
    }

    func beginViewportExport() {
        let initialJson = RustBridge.beginViewportExport()
        if let payload = Self.parseExportPayload(initialJson) {
            if payload.pending {
                Task.detached(priority: .userInitiated) { [weak self] in
                    let waitedJson = RustBridge.viewportExportWait()
                    await MainActor.run { [weak self] in
                        guard let self else { return }
                        if let waited = Self.parseExportPayload(waitedJson), waited.ok, let text = waited.text {
                            self.exportShareText = text
                        }
                    }
                }
                return
            }
            if payload.ok, let text = payload.text {
                exportShareText = text
            }
        }
    }

    func clear() {
        RustBridge.selectionClear()
        isSelectionActive = false
        isPasteOnlyActive = false
        menuMode = .normal
        detectedLink = nil
        menuAnchorRect = nil
        onSelectionOverlayRefresh?()
    }

    private struct ExportPayload {
        let ok: Bool
        let pending: Bool
        let text: String?
    }

    private static func parseExportPayload(_ json: String) -> ExportPayload? {
        guard let data = json.data(using: .utf8),
              let dict = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            return nil
        }
        let ok = dict["ok"] as? Bool ?? false
        let pending = dict["pending"] as? Bool ?? false
        let text = (dict["text"] as? String) ?? (dict["content"] as? String)
        return ExportPayload(ok: ok, pending: pending, text: text)
    }
}
