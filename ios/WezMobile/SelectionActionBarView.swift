import SwiftUI
import UIKit

struct SelectionActionBarView: View {
    @ObservedObject var controller: TerminalSelectionController

    var body: some View {
        if controller.isSelectionActive || controller.isPasteOnlyActive {
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 4) {
                    switch controller.menuMode {
                    case .normal:
                        actionButton(L10n.tr("selection_copy"), systemImage: "doc.on.doc") {
                            controller.copySmart()
                        }
                        actionButton(L10n.tr("selection_copy_raw"), systemImage: "text.alignleft") {
                            controller.copyRaw()
                        }
                        if controller.detectedLink != nil {
                            actionButton(L10n.tr("selection_expand_link"), systemImage: "link", tint: TerminalTheme.cyan) {
                                controller.openOrCopyLink()
                            }
                        }
                        actionButton(L10n.tr("selection_select_all"), systemImage: "selection.pin.in.out") {
                            controller.selectAll()
                        }
                        if UIPasteboard.general.hasStrings {
                            actionButton(L10n.tr("selection_paste"), systemImage: "doc.on.clipboard") {
                                controller.paste()
                            }
                        }
                        actionButton(L10n.tr("selection_save"), systemImage: "square.and.arrow.up") {
                            controller.beginViewportExport()
                        }

                    case .pasteOnly:
                        actionButton(L10n.tr("selection_paste"), systemImage: "doc.on.clipboard") {
                            controller.paste()
                        }

                    case .inputBox:
                        actionButton(L10n.tr("selection_copy"), systemImage: "doc.on.doc") {
                            controller.copySmart()
                        }
                        actionButton(L10n.tr("selection_paste"), systemImage: "doc.on.clipboard") {
                            controller.paste()
                        }
                        actionButton(L10n.tr("selection_select_all"), systemImage: "selection.pin.in.out") {
                            controller.selectAll()
                        }
                    }
                }
                .padding(.horizontal, 6)
                .padding(.vertical, 5)
            }
            .fixedSize(horizontal: true, vertical: true)
            .obsidianCard(
                background: TerminalTheme.modal.opacity(0.96),
                cornerRadius: 20,
                borderColor: TerminalTheme.border
            )
            .shadow(color: .black.opacity(0.45), radius: 12, y: 4)
            .sheet(isPresented: Binding(
                get: { controller.exportShareText != nil },
                set: { if !$0 { controller.exportShareText = nil } }
            )) {
                if let text = controller.exportShareText {
                    ShareSheet(items: [text])
                }
            }
        }
    }

    private func actionButton(
        _ title: String,
        systemImage: String,
        tint: Color = TerminalTheme.inkPrimary,
        action: @escaping () -> Void
    ) -> some View {
        Button(action: action) {
            HStack(spacing: 4) {
                Image(systemName: systemImage)
                    .font(.system(size: 11, weight: .semibold))
                Text(title)
                    .font(.system(size: 12, weight: .medium))
            }
            .foregroundStyle(tint)
            .padding(.horizontal, 9)
            .padding(.vertical, 6)
            .background(
                Capsule()
                    .fill(TerminalTheme.activeFill.opacity(0.65))
            )
        }
        .buttonStyle(.plain)
    }
}

struct ShareSheet: UIViewControllerRepresentable {
    let items: [Any]

    func makeUIViewController(context: Context) -> UIActivityViewController {
        UIActivityViewController(activityItems: items, applicationActivities: nil)
    }

    func updateUIViewController(_ uiViewController: UIActivityViewController, context: Context) {}
}
