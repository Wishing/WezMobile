import SwiftUI

struct GestureHintOverlay: View {
    static let userDefaultsKey = "gesture_hint_shown"

    let onDismiss: () -> Void
    @State private var opacity: Double = 0

    static func shouldShow() -> Bool {
        !UserDefaults.standard.bool(forKey: userDefaultsKey)
    }

    static func markShown() {
        UserDefaults.standard.set(true, forKey: userDefaultsKey)
    }

    var body: some View {
        ZStack {
            Color.black.opacity(0.72)
                .ignoresSafeArea()
                .onTapGesture {
                    dismiss()
                }

            VStack(spacing: 16) {
                VStack(spacing: 4) {
                    Text(L10n.tr("gesture_guide_title"))
                        .font(.system(size: 16, weight: .semibold))
                        .foregroundStyle(TerminalTheme.inkPrimary)
                    Text(L10n.tr("gesture_hint_subtitle"))
                        .font(.system(size: 12))
                        .foregroundStyle(TerminalTheme.inkMuted)
                }

                HStack(spacing: 12) {
                    GestureHintTile(
                        title: L10n.tr("gesture_guide_one_finger_title"),
                        subtitle: L10n.tr("gesture_guide_one_finger_desc"),
                        fingerCount: 1
                    )
                    GestureHintTile(
                        title: L10n.tr("gesture_guide_two_finger_title"),
                        subtitle: L10n.tr("gesture_guide_two_finger_desc"),
                        fingerCount: 2
                    )
                }

                HStack(spacing: 10) {
                    Image(systemName: "arrow.up.and.down")
                        .font(.system(size: 13, weight: .bold))
                        .foregroundStyle(TerminalTheme.cyan)
                        .frame(width: 28, height: 28)
                        .background(
                            RoundedRectangle(cornerRadius: 6, style: .continuous)
                                .fill(TerminalTheme.cyanTint)
                        )
                        .overlay(
                            RoundedRectangle(cornerRadius: 6, style: .continuous)
                                .strokeBorder(TerminalTheme.cyanDim, lineWidth: 1)
                        )

                    VStack(alignment: .leading, spacing: 2) {
                        Text(L10n.tr("gesture_guide_ime_title"))
                            .font(.system(size: 12, weight: .semibold))
                            .foregroundStyle(TerminalTheme.inkPrimary)
                        Text(L10n.tr("gesture_guide_ime_desc"))
                            .font(.system(size: 11))
                            .foregroundStyle(TerminalTheme.inkMuted)
                    }
                    Spacer(minLength: 0)
                }
                .padding(.horizontal, 12)
                .padding(.vertical, 10)
                .background(
                    RoundedRectangle(cornerRadius: 10, style: .continuous)
                        .fill(TerminalTheme.canvas)
                )
                .overlay(
                    RoundedRectangle(cornerRadius: 10, style: .continuous)
                        .strokeBorder(TerminalTheme.border, lineWidth: 1)
                )

                Button(action: dismiss) {
                    Text(L10n.tr("gesture_guide_dismiss"))
                        .font(.system(size: 13, weight: .semibold))
                        .foregroundStyle(TerminalTheme.inkOnAccent)
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 10)
                        .background(
                            RoundedRectangle(cornerRadius: 8, style: .continuous)
                                .fill(TerminalTheme.cyan)
                        )
                }
                .buttonStyle(.plain)
            }
            .padding(20)
            .frame(maxWidth: 340)
            .obsidianCard(background: TerminalTheme.modal, cornerRadius: 16)
            .padding(.horizontal, 24)
        }
        .opacity(opacity)
        .onAppear {
            withAnimation(.easeOut(duration: 0.22)) {
                opacity = 1
            }
        }
    }

    private func dismiss() {
        Self.markShown()
        withAnimation(.easeIn(duration: 0.18)) {
            opacity = 0
        }
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.18) {
            onDismiss()
        }
    }
}

private struct GestureHintTile: View {
    let title: String
    let subtitle: String
    let fingerCount: Int

    var body: some View {
        VStack(spacing: 10) {
            TimelineView(.animation(minimumInterval: 1.0 / 30.0)) { timeline in
                let t = timeline.date.timeIntervalSinceReferenceDate
                let cycle = t.truncatingRemainder(dividingBy: 2.0) / 2.0
                let offset = CGFloat(sin(cycle * .pi * 2.0)) * 16.0

                ZStack {
                    RoundedRectangle(cornerRadius: 10, style: .continuous)
                        .fill(TerminalTheme.canvas)
                        .overlay(
                            RoundedRectangle(cornerRadius: 10, style: .continuous)
                                .strokeBorder(TerminalTheme.border, lineWidth: 1)
                        )

                    VStack(spacing: 28) {
                        Image(systemName: "chevron.up")
                            .font(.system(size: 10, weight: .bold))
                            .foregroundStyle(TerminalTheme.inkMuted.opacity(0.6))
                        Image(systemName: "chevron.down")
                            .font(.system(size: 10, weight: .bold))
                            .foregroundStyle(TerminalTheme.inkMuted.opacity(0.6))
                    }

                    // Track line(s)
                    HStack(spacing: fingerCount == 2 ? 14 : 0) {
                        ForEach(0..<fingerCount, id: \.self) { _ in
                            ZStack {
                                Capsule()
                                    .fill(TerminalTheme.cyanDim.opacity(0.55))
                                    .frame(width: 4, height: 42)
                                Circle()
                                    .fill(TerminalTheme.cyan)
                                    .frame(width: 12, height: 12)
                                    .shadow(color: TerminalTheme.cyan.opacity(0.65), radius: 5)
                                    .offset(y: offset)
                            }
                        }
                    }
                }
                .frame(height: 84)
            }

            VStack(spacing: 2) {
                Text(title)
                    .font(.system(size: 12, weight: .semibold))
                    .foregroundStyle(TerminalTheme.inkPrimary)
                Text(subtitle)
                    .font(.system(size: 10))
                    .foregroundStyle(TerminalTheme.inkMuted)
                    .multilineTextAlignment(.center)
                    .lineSpacing(1.5)
            }
        }
        .padding(10)
        .frame(maxWidth: .infinity)
        .obsidianCard(background: TerminalTheme.surface, cornerRadius: 12)
    }
}
