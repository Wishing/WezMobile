import SwiftUI
import UIKit
import UniformTypeIdentifiers

struct PasteKeySheet: View {
    let initialName: String
    let initialContent: String
    let onSaved: (String) -> Void
    @Environment(\.dismiss) private var dismiss

    @State private var keyName: String
    @State private var keyContent: String
    @State private var errorText: String?

    init(
        initialName: String = "",
        initialContent: String = "",
        onSaved: @escaping (String) -> Void
    ) {
        self.initialName = initialName
        self.initialContent = initialContent
        self.onSaved = onSaved
        _keyName = State(initialValue: initialName)
        _keyContent = State(initialValue: initialContent)
    }

    var body: some View {
        NavigationStack {
            VStack(alignment: .leading, spacing: 14) {
                VStack(alignment: .leading, spacing: 6) {
                    Text(L10n.tr("ssh_key_name_hint"))
                        .font(.caption.weight(.semibold))
                        .foregroundStyle(TerminalTheme.inkMuted)
                    TextField("id_ed25519", text: $keyName)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                        .font(.system(.body, design: .monospaced))
                        .padding(10)
                        .background(RoundedRectangle(cornerRadius: 8).fill(TerminalTheme.barSecondary))
                        .overlay(RoundedRectangle(cornerRadius: 8).stroke(TerminalTheme.border, lineWidth: 1))
                }

                VStack(alignment: .leading, spacing: 6) {
                    Text(L10n.tr("ssh_key_content_label"))
                        .font(.caption.weight(.semibold))
                        .foregroundStyle(TerminalTheme.inkMuted)
                    TextEditor(text: $keyContent)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                        .font(.system(size: 12, design: .monospaced))
                        .scrollContentBackground(.hidden)
                        .padding(8)
                        .frame(maxHeight: .infinity)
                        .background(RoundedRectangle(cornerRadius: 8).fill(TerminalTheme.barSecondary))
                        .overlay(RoundedRectangle(cornerRadius: 8).stroke(TerminalTheme.border, lineWidth: 1))
                }

                if let errorText {
                    Text(errorText)
                        .font(.caption)
                        .foregroundStyle(TerminalTheme.crimson)
                }
            }
            .padding(16)
            .background(TerminalTheme.canvas)
            .navigationTitle(initialName.isEmpty ? L10n.tr("ssh_key_paste_title") : L10n.tr("ssh_key_edit_title"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(L10n.tr("selection_cancel")) { dismiss() }
                        .foregroundStyle(TerminalTheme.inkMuted)
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button(L10n.tr("selection_save")) {
                        save()
                    }
                    .fontWeight(.semibold)
                    .foregroundStyle(TerminalTheme.cyan)
                }
            }
        }
        .preferredColorScheme(.dark)
    }

    private func save() {
        let trimmedName = keyName.trimmingCharacters(in: .whitespacesAndNewlines)
        let trimmedContent = keyContent.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmedName.isEmpty else {
            errorText = L10n.tr("ssh_key_name_required")
            return
        }
        guard !trimmedContent.isEmpty else {
            errorText = L10n.tr("ssh_key_content_required")
            return
        }
        do {
            let savedName = try SshKeyStore.saveKey(name: trimmedName, content: trimmedContent)
            onSaved(savedName)
            dismiss()
        } catch {
            errorText = error.localizedDescription
        }
    }
}

struct DocumentPickerView: UIViewControllerRepresentable {
    let onPick: (URL) -> Void
    @Environment(\.dismiss) private var dismiss

    func makeCoordinator() -> Coordinator {
        Coordinator(onPick: onPick, dismiss: dismiss)
    }

    func makeUIViewController(context: Context) -> UIDocumentPickerViewController {
        let picker = UIDocumentPickerViewController(forOpeningContentTypes: [.data, .plainText, .item], asCopy: true)
        picker.allowsMultipleSelection = false
        picker.delegate = context.coordinator
        return picker
    }

    func updateUIViewController(_ uiViewController: UIDocumentPickerViewController, context: Context) {}

    final class Coordinator: NSObject, UIDocumentPickerDelegate {
        let onPick: (URL) -> Void
        let dismiss: DismissAction

        init(onPick: @escaping (URL) -> Void, dismiss: DismissAction) {
            self.onPick = onPick
            self.dismiss = dismiss
        }

        func documentPicker(_ controller: UIDocumentPickerViewController, didPickDocumentsAt urls: [URL]) {
            if let first = urls.first {
                onPick(first)
            }
            dismiss()
        }

        func documentPickerWasCancelled(_ controller: UIDocumentPickerViewController) {
            dismiss()
        }
    }
}
