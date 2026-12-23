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
}

@MainActor
final class AuthChallengeController: ObservableObject {
    @Published private(set) var currentChallenge: AuthChallenge?
    private var queue: [AuthChallenge] = []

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

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 16) {
                    if !username.isEmpty {
                        HStack(spacing: 6) {
                            Text(L10n.tr("auth.user"))
                                .font(.caption)
                                .foregroundStyle(TerminalTheme.inkMuted)
                            Text(username)
                                .font(.system(.subheadline, design: .monospaced))
                                .foregroundStyle(TerminalTheme.cyan)
                        }
                    }

                    if !instructions.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                        Text(instructions)
                            .font(.subheadline)
                            .foregroundStyle(TerminalTheme.inkPrimary)
                    }

                    ForEach(Array(prompts.enumerated()), id: \.element.id) { index, item in
                        VStack(alignment: .leading, spacing: 6) {
                            Text(item.prompt.isEmpty ? L10n.tr("common.password") : item.prompt)
                                .font(.caption.weight(.semibold))
                                .foregroundStyle(TerminalTheme.inkMuted)

                            if item.echo {
                                TextField("", text: binding(for: index))
                                    .textInputAutocapitalization(.never)
                                    .autocorrectionDisabled()
                                    .font(.system(.body, design: .monospaced))
                                    .padding(10)
                                    .background(RoundedRectangle(cornerRadius: 8).fill(TerminalTheme.barSecondary))
                                    .overlay(RoundedRectangle(cornerRadius: 8).stroke(TerminalTheme.border, lineWidth: 1))
                            } else {
                                SecureField("", text: binding(for: index))
                                    .textInputAutocapitalization(.never)
                                    .autocorrectionDisabled()
                                    .font(.system(.body, design: .monospaced))
                                    .padding(10)
                                    .background(RoundedRectangle(cornerRadius: 8).fill(TerminalTheme.barSecondary))
                                    .overlay(RoundedRectangle(cornerRadius: 8).stroke(TerminalTheme.border, lineWidth: 1))
                            }
                        }
                    }
                }
                .padding(18)
            }
            .background(TerminalTheme.canvas)
            .navigationTitle(L10n.tr("auth.title"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(L10n.tr("common.cancel")) {
                        controller.cancelAuthentication()
                    }
                    .foregroundStyle(TerminalTheme.inkMuted)
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button(L10n.tr("auth.submit")) {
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
        }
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
