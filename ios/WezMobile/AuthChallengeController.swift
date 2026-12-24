import SwiftUI

struct AuthPromptItem: Identifiable, Equatable {
    let id = UUID()
    let prompt: String
    let echo: Bool
}

enum AuthChallenge: Identifiable, Equatable {
    case hostVerify(id: UUID = UUID(), isMux: Bool, title: String, message: String)
    case authenticate(id: UUID = UUID(), isMux: Bool, username: String, instructions: String, prompts: [AuthPromptItem])
    case errorAlert(id: UUID = UUID(), title: String, message: String)

    var id: UUID {
        switch self {
        case .hostVerify(let id, _, _, _): return id
        case .authenticate(let id, _, _, _, _): return id
        case .errorAlert(let id, _, _): return id
        }
    }

    var isInteractive: Bool {
        switch self {
        case .hostVerify, .authenticate:
            return true
        case .errorAlert:
            return false
        }
    }
}

@MainActor
final class AuthChallengeController: ObservableObject {
    @Published private(set) var currentChallenge: AuthChallenge?
    private var queue: [AuthChallenge] = []

    var hasPendingInteractiveChallenge: Bool {
        (currentChallenge?.isInteractive == true) || queue.contains(where: { $0.isInteractive })
    }

    func enqueueHostVerify(isMux: Bool, title: String, message: String) {
        enqueue(.hostVerify(isMux: isMux, title: title, message: message))
    }

    func enqueueAuthenticate(
        isMux: Bool,
        username: String,
        instructions: String,
        prompts: [AuthPromptItem]
    ) {
        enqueue(.authenticate(isMux: isMux, username: username, instructions: instructions, prompts: prompts))
    }

    func enqueueError(title: String, message: String) {
        enqueue(.errorAlert(title: title, message: message))
    }

    func clearAll() {
        queue.removeAll()
        currentChallenge = nil
    }

    func answerHostVerification(trust: Bool) {
        guard case .hostVerify(_, let isMux, _, _) = currentChallenge else { return }
        if isMux {
            _ = RustBridge.muxAnswerHostVerification(trust: trust)
        } else {
            _ = RustBridge.sshAnswerHostVerification(trust: trust)
        }
        advance()
    }

    func answerAuthentication(answers: [String]) {
        guard case .authenticate(_, let isMux, _, _, _) = currentChallenge else { return }
        let json: String
        if let data = try? JSONSerialization.data(withJSONObject: answers),
           let encoded = String(data: data, encoding: .utf8) {
            json = encoded
        } else {
            json = "[]"
        }
        // NOTE: Never log secret answers.
        if isMux {
            _ = RustBridge.muxAnswerAuthentication(answersJson: json)
        } else {
            _ = RustBridge.sshAnswerAuthentication(answersJson: json)
        }
        advance()
    }

    func cancelAuthentication() {
        guard case .authenticate(_, let isMux, _, _, let prompts) = currentChallenge else { return }
        let empty = Array(repeating: "", count: prompts.count)
        let json = (try? String(data: JSONSerialization.data(withJSONObject: empty), encoding: .utf8)) ?? "[]"
        if isMux {
            _ = RustBridge.muxAnswerAuthentication(answersJson: json)
        } else {
            _ = RustBridge.sshAnswerAuthentication(answersJson: json)
        }
        advance()
    }

    func dismissError() {
        guard case .errorAlert = currentChallenge else { return }
        advance()
    }

    private func enqueue(_ challenge: AuthChallenge) {
        if currentChallenge == nil {
            currentChallenge = challenge
        } else {
            queue.append(challenge)
        }
    }

    private func advance() {
        if queue.isEmpty {
            currentChallenge = nil
        } else {
            currentChallenge = queue.removeFirst()
        }
    }
}

struct AuthChallengeSheet: View {
    @ObservedObject var controller: AuthChallengeController
    let username: String
    let instructions: String
    let prompts: [AuthPromptItem]

    @State private var answers: [String] = []
    @State private var revealedIndices: Set<Int> = []
    @FocusState private var focusedIndex: Int?

    var body: some View {
        NavigationStack {
            VStack(spacing: 0) {
                TerminalTheme.hairlineDivider
                ScrollView {
                    VStack(alignment: .leading, spacing: 14) {
                        if !username.isEmpty {
                            HStack(spacing: 6) {
                                Text(L10n.tr("ssh_user"))
                                    .font(.caption)
                                    .foregroundStyle(TerminalTheme.inkMuted)
                                Text(username)
                                    .font(.system(.subheadline, design: .monospaced).weight(.semibold))
                                    .foregroundStyle(TerminalTheme.cyan)
                            }
                        }

                        if !instructions.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                            Text(instructions)
                                .font(.subheadline)
                                .foregroundStyle(TerminalTheme.inkPrimary)
                        }

                        VStack(alignment: .leading, spacing: 12) {
                            ForEach(Array(prompts.enumerated()), id: \.element.id) { index, item in
                                VStack(alignment: .leading, spacing: 6) {
                                    Text(localizedPromptLabel(item.prompt))
                                        .font(.caption.weight(.semibold))
                                        .foregroundStyle(TerminalTheme.inkMuted)

                                    HStack(spacing: 8) {
                                        if item.echo || revealedIndices.contains(index) {
                                            TextField(L10n.tr("ssh_authentication_answer"), text: binding(for: index))
                                                .textInputAutocapitalization(.never)
                                                .autocorrectionDisabled()
                                                .font(.system(.body, design: .monospaced))
                                                .focused($focusedIndex, equals: index)
                                        } else {
                                            SecureField(L10n.tr("ssh_authentication_answer"), text: binding(for: index))
                                                .textInputAutocapitalization(.never)
                                                .autocorrectionDisabled()
                                                .font(.system(.body, design: .monospaced))
                                                .focused($focusedIndex, equals: index)
                                        }

                                        if !item.echo {
                                            Button {
                                                if revealedIndices.contains(index) {
                                                    revealedIndices.remove(index)
                                                } else {
                                                    revealedIndices.insert(index)
                                                }
                                            } label: {
                                                Image(systemName: revealedIndices.contains(index) ? "eye.slash" : "eye")
                                                    .font(.subheadline)
                                                    .foregroundStyle(TerminalTheme.inkMuted)
                                            }
                                            .buttonStyle(.plain)
                                        }
                                    }
                                    .padding(10)
                                    .background(RoundedRectangle(cornerRadius: 8, style: .continuous).fill(TerminalTheme.canvas))
                                    .overlay(
                                        RoundedRectangle(cornerRadius: 8, style: .continuous)
                                            .strokeBorder(focusedIndex == index ? TerminalTheme.cyan : TerminalTheme.border, lineWidth: 1)
                                    )
                                }
                            }
                        }
                        .padding(14)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .obsidianCard(background: TerminalTheme.surface, cornerRadius: 12, borderColor: TerminalTheme.border)
                    }
                    .padding(16)
                }
            }
            .background(TerminalTheme.canvas)
            .toolbarBackground(TerminalTheme.barSecondary, for: .navigationBar)
            .toolbarBackground(.visible, for: .navigationBar)
            .navigationTitle(L10n.tr("ssh_authentication_title"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(L10n.tr("selection_cancel")) {
                        controller.cancelAuthentication()
                    }
                    .foregroundStyle(TerminalTheme.inkMuted)
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button(L10n.tr("ssh_authentication_submit")) {
                        let padded = (0..<prompts.count).map { idx in
                            idx < answers.count ? answers[idx] : ""
                        }
                        controller.answerAuthentication(answers: padded)
                    }
                    .fontWeight(.semibold)
                    .foregroundStyle(TerminalTheme.cyan)
                }
            }
        }
        .preferredColorScheme(.dark)
        .onAppear {
            answers = Array(repeating: "", count: prompts.count)
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.15) {
                if !prompts.isEmpty {
                    focusedIndex = 0
                }
            }
        }
    }

    private func localizedPromptLabel(_ raw: String) -> String {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        if trimmed.isEmpty || trimmed.caseInsensitiveCompare("password:") == .orderedSame || trimmed.caseInsensitiveCompare("password") == .orderedSame {
            return L10n.tr("ssh_authentication_answer")
        }
        return raw
    }

    private func binding(for index: Int) -> Binding<String> {
        Binding(
            get: { index < answers.count ? answers[index] : "" },
            set: { newValue in
                while answers.count <= index {
                    answers.append("")
                }
                answers[index] = newValue
            }
        )
    }
}
