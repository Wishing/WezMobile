import SwiftUI
import UIKit

struct TerminalModifiers {
    var ctrl: Bool
    var alt: Bool
    var shift: Bool

    var metaState: Int32 {
        var meta: Int32 = 0
        if ctrl { meta |= TerminalKeyCodes.META_CTRL_ON }
        if alt { meta |= TerminalKeyCodes.META_ALT_ON }
        if shift { meta |= TerminalKeyCodes.META_SHIFT_ON }
        return meta
    }
}

final class TerminalComposerDrafts {
    private var drafts: [String: String] = [:]
    private(set) var activeKey: String = "default"

    func switchContext(to key: String) {
        activeKey = key
    }

    var activeDraft: String {
        drafts[activeKey] ?? ""
    }

    func updateActive(_ text: String) {
        if text.isEmpty {
            drafts.removeValue(forKey: activeKey)
        } else {
            drafts[activeKey] = text
        }
    }

    func clearActive() {
        drafts.removeValue(forKey: activeKey)
    }

    func snapshot() -> [String: String] {
        drafts
    }

    func restore(_ saved: [String: String]) {
        drafts = saved
    }

    func clear() {
        drafts.removeAll()
    }
}

@MainActor
final class TerminalKeyboardModel: ObservableObject {
    @Published var ctrlActive = false
    @Published var ctrlLocked = false
    @Published var altActive = false
    @Published var altLocked = false
    @Published var shiftActive = false
    @Published var shiftLocked = false
    @Published var terminalReady = false
    @Published var composerText = ""

    let composerDrafts = TerminalComposerDrafts()

    func toggleModifier(_ kind: ModifierKind) {
        switch kind {
        case .ctrl:
            if ctrlLocked {
                ctrlLocked = false
                ctrlActive = false
            } else {
                ctrlActive.toggle()
            }
        case .alt:
            if altLocked {
                altLocked = false
                altActive = false
            } else {
                altActive.toggle()
            }
        case .shift:
            if shiftLocked {
                shiftLocked = false
                shiftActive = false
            } else {
                shiftActive.toggle()
            }
        }
    }

    func toggleLock(_ kind: ModifierKind) {
        switch kind {
        case .ctrl:
            if ctrlLocked {
                ctrlLocked = false
                ctrlActive = false
            } else {
                ctrlLocked = true
                ctrlActive = true
            }
        case .alt:
            if altLocked {
                altLocked = false
                altActive = false
            } else {
                altLocked = true
                altActive = true
            }
        case .shift:
            if shiftLocked {
                shiftLocked = false
                shiftActive = false
            } else {
                shiftLocked = true
                shiftActive = true
            }
        }
    }

    func isActive(_ kind: ModifierKind) -> Bool {
        switch kind {
        case .ctrl: return ctrlActive || ctrlLocked
        case .alt: return altActive || altLocked
        case .shift: return shiftActive || shiftLocked
        }
    }

    func isLocked(_ kind: ModifierKind) -> Bool {
        switch kind {
        case .ctrl: return ctrlLocked
        case .alt: return altLocked
        case .shift: return shiftLocked
        }
    }

    func readAndConsumeModifiers() -> TerminalModifiers {
        let mods = TerminalModifiers(
            ctrl: ctrlActive || ctrlLocked,
            alt: altActive || altLocked,
            shift: shiftActive || shiftLocked
        )
        if !ctrlLocked { ctrlActive = false }
        if !altLocked { altActive = false }
        if !shiftLocked { shiftActive = false }
        return mods
    }

    func sendKey(keyCode: Int32 = 0, unicode: UInt32 = 0, useModifiers: Bool = true) {
        guard terminalReady else { return }
        let meta = useModifiers ? readAndConsumeModifiers().metaState : 0
        RustBridge.keyEvent(keyCode: keyCode, unicodeCodePoint: Int32(unicode), metaState: meta, isDown: true)
        RustBridge.keyEvent(keyCode: keyCode, unicodeCodePoint: Int32(unicode), metaState: meta, isDown: false)
    }

    func sendText(_ text: String) {
        guard terminalReady, !text.isEmpty else { return }
        _ = RustBridge.sshWriteText(text)
    }

    func sendComposerDraft() {
        let text = composerText
        guard !text.isEmpty else { return }
        sendText(text + "\r")
        composerText = ""
        composerDrafts.clearActive()
    }

    func pasteIntoTerminal() {
        guard terminalReady, let text = UIPasteboard.general.string, !text.isEmpty else { return }
        _ = RustBridge.sshWriteText(text)
    }

    func pasteIntoComposer() {
        guard let text = UIPasteboard.general.string, !text.isEmpty else { return }
        composerText.append(text)
        composerDrafts.updateActive(composerText)
    }

    func switchComposerContext(to key: String) {
        composerDrafts.updateActive(composerText)
        composerDrafts.switchContext(to: key)
        composerText = composerDrafts.activeDraft
    }

    enum ModifierKind {
        case ctrl, alt, shift
    }
}

private struct ToolbarKeySpec: Identifiable {
    let id: String
    let label: String
    let hint: String?
    let repeats: Bool
    let modifier: TerminalKeyboardModel.ModifierKind?
    let action: (TerminalKeyboardModel) -> Void
    let swipeAction: ((TerminalKeyboardModel) -> Void)?

    init(
        id: String,
        label: String,
        hint: String? = nil,
        repeats: Bool = false,
        modifier: TerminalKeyboardModel.ModifierKind? = nil,
        action: @escaping (TerminalKeyboardModel) -> Void,
        swipeAction: ((TerminalKeyboardModel) -> Void)? = nil
    ) {
        self.id = id
        self.label = label
        self.hint = hint
        self.repeats = repeats
        self.modifier = modifier
        self.action = action
        self.swipeAction = swipeAction
    }
}

struct TerminalKeyboardView: View {
    @ObservedObject var model: TerminalKeyboardModel
    var onShowKeyboard: () -> Void = {}
    var onHideKeyboard: () -> Void = {}
    @State private var currentPage: Int = 0
    @State private var previewPopupText: String?

    private static let row0: [ToolbarKeySpec] = [
        ToolbarKeySpec(
            id: "esc",
            label: "ESC",
            hint: "~",
            action: { $0.sendKey(keyCode: TerminalKeyCodes.KEYCODE_ESCAPE) },
            swipeAction: { $0.sendKey(unicode: UInt32(UnicodeScalar("~").value)) }
        ),
        ToolbarKeySpec(
            id: "shift",
            label: "SHIFT",
            modifier: .shift,
            action: { $0.toggleModifier(.shift) }
        ),
        ToolbarKeySpec(
            id: "alt",
            label: "ALT",
            modifier: .alt,
            action: { $0.toggleModifier(.alt) }
        ),
        ToolbarKeySpec(
            id: "dash",
            label: "—",
            hint: "|",
            action: { $0.sendKey(unicode: UInt32(UnicodeScalar("-").value)) },
            swipeAction: { $0.sendKey(unicode: UInt32(UnicodeScalar("|").value)) }
        ),
        ToolbarKeySpec(
            id: "home",
            label: "HOME",
            hint: "\\",
            action: { $0.sendKey(keyCode: TerminalKeyCodes.KEYCODE_MOVE_HOME) },
            swipeAction: { $0.sendKey(unicode: UInt32(UnicodeScalar("\\").value)) }
        ),
        ToolbarKeySpec(
            id: "up",
            label: "↑",
            repeats: true,
            action: { $0.sendKey(keyCode: TerminalKeyCodes.KEYCODE_DPAD_UP) }
        ),
        ToolbarKeySpec(
            id: "end",
            label: "END",
            action: { $0.sendKey(keyCode: TerminalKeyCodes.KEYCODE_MOVE_END) }
        ),
        ToolbarKeySpec(
            id: "pgup",
            label: "PGUP",
            repeats: true,
            action: { $0.sendKey(keyCode: TerminalKeyCodes.KEYCODE_PAGE_UP) }
        ),
    ]

    private static let row1: [ToolbarKeySpec] = [
        ToolbarKeySpec(
            id: "tab",
            label: "TAB",
            hint: ":",
            action: { $0.sendKey(keyCode: TerminalKeyCodes.KEYCODE_TAB) },
            swipeAction: { $0.sendKey(unicode: UInt32(UnicodeScalar(":").value)) }
        ),
        ToolbarKeySpec(
            id: "ctrl",
            label: "CTRL",
            modifier: .ctrl,
            action: { $0.toggleModifier(.ctrl) }
        ),
        ToolbarKeySpec(
            id: "del",
            label: "DEL",
            hint: "PASTE",
            repeats: true,
            action: { $0.sendKey(keyCode: TerminalKeyCodes.KEYCODE_DEL) },
            swipeAction: { $0.pasteIntoTerminal() }
        ),
        ToolbarKeySpec(
            id: "slash",
            label: "/",
            hint: "?",
            action: { $0.sendKey(unicode: UInt32(UnicodeScalar("/").value)) },
            swipeAction: { $0.sendKey(unicode: UInt32(UnicodeScalar("?").value)) }
        ),
        ToolbarKeySpec(
            id: "left",
            label: "←",
            repeats: true,
            action: { $0.sendKey(keyCode: TerminalKeyCodes.KEYCODE_DPAD_LEFT) }
        ),
        ToolbarKeySpec(
            id: "down",
            label: "↓",
            repeats: true,
            action: { $0.sendKey(keyCode: TerminalKeyCodes.KEYCODE_DPAD_DOWN) }
        ),
        ToolbarKeySpec(
            id: "right",
            label: "→",
            repeats: true,
            action: { $0.sendKey(keyCode: TerminalKeyCodes.KEYCODE_DPAD_RIGHT) }
        ),
        ToolbarKeySpec(
            id: "pgdn",
            label: "PGDN",
            repeats: true,
            action: { $0.sendKey(keyCode: TerminalKeyCodes.KEYCODE_PAGE_DOWN) }
        ),
    ]

    var body: some View {
        VStack(spacing: 0) {
            TerminalTheme.hairlineDivider

            ZStack(alignment: .top) {
                TabView(selection: $currentPage) {
                    extraKeysPage
                        .tag(0)
                    composerPage
                        .tag(1)
                }
                .tabViewStyle(.page(indexDisplayMode: .never))
                .frame(height: SharedThemeTokens.extraKeysHeightDp)
                .background(TerminalTheme.oledBlack)

                if let popup = previewPopupText {
                    Text(popup)
                        .font(.system(size: 13, weight: .bold, design: .monospaced))
                        .foregroundStyle(TerminalTheme.inkOnAccent)
                        .padding(.horizontal, 12)
                        .padding(.vertical, 6)
                        .background(
                            RoundedRectangle(cornerRadius: 8, style: .continuous)
                                .fill(TerminalTheme.cyan)
                        )
                        .offset(y: -38)
                        .transition(.opacity.combined(with: .scale(scale: 0.9)))
                        .allowsHitTesting(false)
                }
            }
        }
        .background(TerminalTheme.oledBlack)
    }

    private var extraKeysPage: some View {
        VStack(spacing: 0) {
            keyRow(Self.row0)
            keyRow(Self.row1)
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(TerminalTheme.oledBlack)
    }

    private func keyRow(_ keys: [ToolbarKeySpec]) -> some View {
        HStack(spacing: 0) {
            ForEach(Array(keys.enumerated()), id: \.element.id) { colIndex, spec in
                ToolbarKeyButton(
                    spec: spec,
                    model: model,
                    isImeZone: colIndex >= SharedThemeTokens.extraKeysImeZoneStartColumn,
                    showLeftDivider: colIndex == SharedThemeTokens.extraKeysImeZoneStartColumn,
                    onSwipePreview: { text in
                        withAnimation(.easeOut(duration: 0.1)) {
                            previewPopupText = text
                        }
                    },
                    onShowKeyboard: onShowKeyboard,
                    onHideKeyboard: onHideKeyboard
                )
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
    }

    private var composerPage: some View {
        HStack(spacing: 8) {
            TextField(L10n.tr("keyboard_composer_hint"), text: Binding(
                get: { model.composerText },
                set: { newValue in
                    model.composerText = newValue
                    model.composerDrafts.updateActive(newValue)
                }
            ))
            .font(.system(size: 13, design: .monospaced))
            .foregroundStyle(TerminalTheme.inkPrimary)
            .textInputAutocapitalization(.never)
            .autocorrectionDisabled()
            .padding(.horizontal, 10)
            .padding(.vertical, 8)
            .background(
                RoundedRectangle(cornerRadius: 8, style: .continuous)
                    .fill(TerminalTheme.surface)
            )
            .overlay(
                RoundedRectangle(cornerRadius: 8, style: .continuous)
                    .strokeBorder(TerminalTheme.border, lineWidth: 1)
            )
            .submitLabel(.send)
            .onSubmit {
                model.sendComposerDraft()
            }

            Button {
                UIImpactFeedbackGenerator(style: .light).impactOccurred()
                model.pasteIntoComposer()
            } label: {
                Text(L10n.tr("selection_paste"))
                    .font(.system(size: 12, weight: .semibold))
                    .foregroundStyle(TerminalTheme.inkPrimary)
                    .padding(.horizontal, 10)
                    .padding(.vertical, 8)
                    .background(
                        RoundedRectangle(cornerRadius: 8, style: .continuous)
                            .fill(TerminalTheme.activeFill)
                    )
            }
            .buttonStyle(.plain)

            Button {
                UIImpactFeedbackGenerator(style: .light).impactOccurred()
                model.sendComposerDraft()
            } label: {
                Text(L10n.tr("keyboard_composer_send"))
                    .font(.system(size: 12, weight: .semibold))
                    .foregroundStyle(TerminalTheme.inkOnAccent)
                    .padding(.horizontal, 12)
                    .padding(.vertical, 8)
                    .background(
                        RoundedRectangle(cornerRadius: 8, style: .continuous)
                            .fill(TerminalTheme.cyan)
                    )
            }
            .buttonStyle(.plain)
        }
        .padding(.horizontal, 10)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(TerminalTheme.oledBlack)
    }
}

private struct ToolbarKeyButton: View {
    let spec: ToolbarKeySpec
    @ObservedObject var model: TerminalKeyboardModel
    let isImeZone: Bool
    let showLeftDivider: Bool
    let onSwipePreview: (String?) -> Void
    let onShowKeyboard: () -> Void
    let onHideKeyboard: () -> Void

    @State private var isPressed = false
    @State private var didTriggerSwipe = false
    @State private var didTriggerImeSwipe = false
    @State private var didRepeatTriggered = false
    @State private var repeatStartWorkItem: DispatchWorkItem?
    @State private var repeatTimer: Timer?
    @State private var lockWorkItem: DispatchWorkItem?

    private let haptic = UIImpactFeedbackGenerator(style: .light)

    var body: some View {
        let active = spec.modifier.map { model.isActive($0) } ?? false
        let locked = spec.modifier.map { model.isLocked($0) } ?? false

        ZStack(alignment: .topTrailing) {
            Rectangle()
                .fill(isImeZone ? TerminalTheme.canvas : TerminalTheme.oledBlack)

            if isPressed || locked || active {
                RoundedRectangle(cornerRadius: 4, style: .continuous)
                    .fill(backgroundColor(active: active, locked: locked))
                    .overlay(
                        RoundedRectangle(cornerRadius: 4, style: .continuous)
                            .strokeBorder(locked ? TerminalTheme.cyan : .clear, lineWidth: locked ? 1.5 : 0)
                    )
                    .padding(1)
            }

            if showLeftDivider {
                HStack {
                    Rectangle()
                        .fill(TerminalTheme.border.opacity(0.55))
                        .frame(width: 1)
                    Spacer(minLength: 0)
                }
            }

            if let hint = spec.hint {
                Text(hint == "PASTE" ? "⌘V" : hint)
                    .font(.system(size: 7.5, weight: .medium, design: .monospaced))
                    .foregroundStyle(TerminalTheme.inkMuted.opacity(0.85))
                    .padding(.top, 2.5)
                    .padding(.trailing, 3.5)
            }

            Text(spec.label)
                .font(.system(size: 10.5, weight: .semibold, design: .monospaced))
                .foregroundStyle(active || locked ? TerminalTheme.cyan : TerminalTheme.inkPrimary)
                .lineLimit(1)
                .minimumScaleFactor(0.65)
                .frame(maxWidth: .infinity, maxHeight: .infinity)
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .contentShape(Rectangle())
        .gesture(
            DragGesture(minimumDistance: 0)
                .onChanged { value in
                    if !isPressed {
                        isPressed = true
                        didTriggerSwipe = false
                        didTriggerImeSwipe = false
                        didRepeatTriggered = false
                        haptic.impactOccurred()
                        beginPress()
                    }
                    let dx = value.translation.width
                    let dy = value.translation.height
                    if !didTriggerImeSwipe && isImeZone && dy < -24 && abs(dy) > abs(dx) * 1.2 {
                        didTriggerImeSwipe = true
                        didTriggerSwipe = false
                        onSwipePreview(nil)
                        endPress()
                        haptic.impactOccurred()
                        onShowKeyboard()
                    } else if !didTriggerImeSwipe && dy > 24 && abs(dy) > abs(dx) * 1.2 {
                        didTriggerImeSwipe = true
                        didTriggerSwipe = false
                        onSwipePreview(nil)
                        endPress()
                        haptic.impactOccurred()
                        onHideKeyboard()
                    } else if !didTriggerImeSwipe, spec.swipeAction != nil, dy < -18 {
                        if !didTriggerSwipe {
                            didTriggerSwipe = true
                            endPress()
                            onSwipePreview(spec.hint)
                        }
                    } else if didTriggerSwipe && dy >= -10 {
                        didTriggerSwipe = false
                        onSwipePreview(nil)
                    }
                }
                .onEnded { _ in
                    endPress()
                    if didTriggerImeSwipe {
                        // Handled as IME show/hide swipe.
                    } else if didTriggerSwipe, let swipe = spec.swipeAction {
                        haptic.impactOccurred()
                        swipe(model)
                    } else if !didRepeatTriggered && !didLockTriggered {
                        spec.action(model)
                    }
                    isPressed = false
                    didTriggerSwipe = false
                    didTriggerImeSwipe = false
                    didRepeatTriggered = false
                    onSwipePreview(nil)
                }
        )
    }

    @State private var didLockTriggered = false

    private func backgroundColor(active: Bool, locked: Bool) -> Color {
        if isPressed {
            return TerminalTheme.activeFill
        }
        if locked || active {
            return TerminalTheme.cyanTint
        }
        return isImeZone ? TerminalTheme.canvas : TerminalTheme.oledBlack
    }

    private func beginPress() {
        didLockTriggered = false
        didRepeatTriggered = false
        if spec.repeats {
            let startWork = DispatchWorkItem {
                Task { @MainActor in
                    didRepeatTriggered = true
                    spec.action(model)
                    let timer = Timer.scheduledTimer(withTimeInterval: 0.08, repeats: true) { _ in
                        Task { @MainActor in
                            spec.action(model)
                        }
                    }
                    repeatTimer = timer
                }
            }
            repeatStartWorkItem = startWork
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.35, execute: startWork)
        } else if let modifier = spec.modifier {
            let work = DispatchWorkItem {
                Task { @MainActor in
                    didLockTriggered = true
                    haptic.impactOccurred()
                    model.toggleLock(modifier)
                }
            }
            lockWorkItem = work
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.45, execute: work)
        }
    }

    private func endPress() {
        repeatStartWorkItem?.cancel()
        repeatStartWorkItem = nil
        repeatTimer?.invalidate()
        repeatTimer = nil
        lockWorkItem?.cancel()
        lockWorkItem = nil
    }
}
