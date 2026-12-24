import SwiftUI

@MainActor
final class TerminalSessionViewModel: ObservableObject {
    @Published var statusText: String = SharedAppConfig.appName
    @Published var isConnected: Bool = false
    @Published var isMuxMode: Bool = false
    @Published var muxTabCount: Int = 0
    @Published var muxTabIndex: Int = 0
    @Published var historyOffset: Int32 = 0
    @Published var zoomPercent: Int = TerminalZoom.load()
    @Published var activeProfile: ConnectionProfile?
    @Published var preferredRemoteTabId: Int64 = -1
    @Published var toastMessage: String?

    @Published var showConnectionSheet: Bool = false
    @Published var showSettingsSheet: Bool = false
    @Published var showGestureHint: Bool = GestureHintOverlay.shouldShow()
    @Published var showCloseTabConfirm: Bool = false
    @Published var terminalReady: Bool = true
    @Published var isInBackground: Bool = false

    let profileStore = ProfileStore()
    let proxyStore = ProxyStore()
    let authController = AuthChallengeController()

    private let reconnectController = MuxReconnectController()
    private var networkMonitor: NetworkChangeMonitor?
    @Published private(set) var hasActiveSession: Bool = false
    @Published var lastError: Bool = false
    @Published var isKeyboardVisible: Bool = false
    @Published var markedText: String = ""
    private var isManualDisconnect: Bool = false
    private var hadAttachedInCurrentSession: Bool = false
    private var isProbingMux: Bool = false
    private var toastClearWorkItem: DispatchWorkItem?

    private func preferredTabDefaultsKey(for profileId: String) -> String {
        "wezmobile.preferred_remote_tab.\(profileId)"
    }

    private func loadPreferredRemoteTabId(for profileId: String) -> Int64 {
        let key = preferredTabDefaultsKey(for: profileId)
        guard UserDefaults.standard.object(forKey: key) != nil else { return -1 }
        return Int64(UserDefaults.standard.integer(forKey: key))
    }

    private func savePreferredRemoteTabId(_ tabId: Int64, for profileId: String) {
        UserDefaults.standard.set(tabId, forKey: preferredTabDefaultsKey(for: profileId))
    }

    func showToast(_ message: String) {
        toastClearWorkItem?.cancel()
        withAnimation(.easeOut(duration: 0.16)) {
            toastMessage = message
        }
        let work = DispatchWorkItem { [weak self] in
            withAnimation(.easeIn(duration: 0.18)) {
                self?.toastMessage = nil
            }
        }
        toastClearWorkItem = work
        DispatchQueue.main.asyncAfter(deadline: .now() + 2.0, execute: work)
    }

    init() {
        networkMonitor = NetworkChangeMonitor(debounceInterval: 0.6) { [weak self] in
            Task { @MainActor [weak self] in
                self?.handleNetworkTransition()
            }
        }
        networkMonitor?.start()
    }

    var statusDotColor: Color {
        if isConnected {
            return TerminalTheme.emerald
        }
        if hasActiveSession {
            return TerminalTheme.amber
        }
        if lastError {
            return TerminalTheme.crimson
        }
        return TerminalTheme.inkMuted
    }

    func connect(profile: ConnectionProfile, isAutoReconnect: Bool = false) {
        if hasActiveSession || isConnected {
            disconnect(isAutoReconnect: isAutoReconnect)
        } else {
            // Ensure stale Rust session slots are always cleared before re-attaching.
            _ = RustBridge.muxDetach()
            _ = RustBridge.sshDisconnect()
        }
        if !isAutoReconnect {
            reconnectController.reset()
            hadAttachedInCurrentSession = false
        }
        isManualDisconnect = false

        let resolved = TransportResolver.resolve(
            target: profile,
            profiles: profileStore.profiles,
            proxies: proxyStore.proxies,
            resolveIdentityPath: { keyName in
                keyName.isEmpty ? "" : SshKeyStore.keyFilePath(name: keyName)
            }
        )

        let transportJson: String
        switch resolved {
        case .ok(let json, _, _):
            transportJson = json
        case .error(let err):
            statusText = L10n.tr("status_route_error")
            authController.enqueueError(title: L10n.tr("status_route_error"), message: err.localizedDescription)
            return
        }

        let identityFile = profile.identityKeyName.isEmpty
            ? ""
            : SshKeyStore.keyFilePath(name: profile.identityKeyName)
        let appFilesDir = SshKeyStore.appFilesDirPath

        activeProfile = profile
        preferredRemoteTabId = loadPreferredRemoteTabId(for: profile.id)
        isMuxMode = profile.useMux
        isConnected = false
        hasActiveSession = true
        statusText = isAutoReconnect
            ? L10n.tr("mux_reconnecting", profile.user, profile.host, profile.port)
            : L10n.tr("ssh_connecting_short")
        lastError = false

        if profile.useMux {
            reconnectController.markStarting()
            let err = RustBridge.muxStart(
                host: profile.host,
                user: profile.user,
                port: Int32(profile.port),
                appFilesDir: appFilesDir,
                identityFile: identityFile,
                remoteWeztermPath: profile.remoteWeztermPath,
                preferredRemoteTabId: preferredRemoteTabId,
                transportJson: transportJson
            )
            reconnectController.markStartFinished()
            if let err {
                hasActiveSession = false
                isMuxMode = false
                statusText = L10n.tr("ssh_disconnected")
                if isAutoReconnect {
                    scheduleMuxReconnect()
                } else {
                    authController.enqueueError(title: L10n.tr("mux_error_title"), message: err)
                }
            }
        } else {
            let err = RustBridge.sshStart(
                host: profile.host,
                user: profile.user,
                port: Int32(profile.port),
                appFilesDir: appFilesDir,
                identityFile: identityFile,
                transportJson: transportJson
            )
            if let err {
                hasActiveSession = false
                statusText = L10n.tr("ssh_disconnected")
                authController.enqueueError(title: L10n.tr("ssh_error_title"), message: err)
            }
        }
    }

    func pumpFrame() {
        guard !isInBackground else { return }
        drainEvents()
        if isMuxMode {
            if RustBridge.muxPumpTerminal() {
                refreshMuxState()
            }
        } else if isConnected {
            _ = RustBridge.sshPumpTerminal()
        }
    }

    func handleScenePhaseChange(_ phase: ScenePhase) {
        switch phase {
        case .active:
            isInBackground = false
            RustBridge.surfaceRedrawNeeded()
            replayPendingChallenges()
            if isMuxMode && (isConnected || hasActiveSession) {
                restorePreferredMuxTabIfNeeded()
                probeMuxHealthAndReconnectIfNeeded()
                _ = RustBridge.syncRemotePtySize()
            }
        case .background:
            isInBackground = true
        case .inactive:
            break
        @unknown default:
            break
        }
    }

    private func handleNetworkTransition() {
        guard isMuxMode, activeProfile != nil, !isManualDisconnect else { return }
        probeMuxHealthAndReconnectIfNeeded()
    }

    private func probeMuxHealthAndReconnectIfNeeded() {
        guard !isProbingMux else { return }
        isProbingMux = true
        Task.detached(priority: .utility) { [weak self] in
            let alive = RustBridge.muxPing()
            await MainActor.run { [weak self] in
                guard let self else { return }
                self.isProbingMux = false
                if !alive && self.isMuxMode && !self.isManualDisconnect {
                    self.scheduleMuxReconnect()
                }
            }
        }
    }

    private func scheduleMuxReconnect() {
        guard let profile = activeProfile, profile.useMux, !isManualDisconnect else { return }
        if let delay = reconnectController.schedule(onTrigger: { [weak self] in
            Task { @MainActor [weak self] in
                guard let self, let target = self.activeProfile, !self.isManualDisconnect else { return }
                self.connect(profile: target, isAutoReconnect: true)
            }
        }) {
            statusText = L10n.tr("mux_reconnect_scheduled", L10n.tr("mux_connection_lost"), Int(delay.rounded()))
        }
    }

    private func drainEvents() {
        if isMuxMode {
            while !authController.hasPendingInteractiveChallenge,
                  let raw = RustBridge.muxPollEvent() {
                handleMuxEvent(raw)
            }
        } else {
            while !authController.hasPendingInteractiveChallenge,
                  let raw = RustBridge.sshPollEvent() {
                handleSshEvent(raw)
            }
        }
    }

    func replayPendingChallenges() {
        guard authController.currentChallenge == nil else { return }
        if let raw = RustBridge.muxPendingEvent() {
            handleMuxEvent(raw)
        } else if let raw = RustBridge.sshPendingEvent() {
            handleSshEvent(raw)
        }
    }

    private func restorePreferredMuxTabIfNeeded() {
        guard RustBridge.muxReady(), preferredRemoteTabId >= 0 else { return }
        guard let json = RustBridge.muxCurrentTabs(),
              let data = json.data(using: .utf8),
              let tabs = try? JSONSerialization.jsonObject(with: data) as? [[String: Any]] else {
            return
        }
        let activeTabId = tabs.first(where: { ($0["active"] as? Bool) == true })
            .flatMap { ($0["tab_id"] as? NSNumber)?.int64Value }
        if activeTabId != preferredRemoteTabId {
            _ = RustBridge.muxActivateTab(remoteTabId: preferredRemoteTabId)
            refreshMuxState()
        }
    }

    private func handleMuxEvent(_ raw: String) {
        guard let json = parseJsonObject(raw),
              let type = json["type"] as? String else { return }

        switch type {
        case "connecting":
            let message = json["message"] as? String ?? L10n.tr("ssh_connecting_short")
            statusText = message
        case "verify_host":
            let title = json["title"] as? String ?? L10n.tr("ssh_verify_host_title")
            let message = json["message"] as? String ?? L10n.tr("ssh_verify_host_title")
            authController.enqueueHostVerify(isMux: true, title: title, message: message)
        case "authenticate":
            enqueueAuth(isMux: true, json: json)
        case "attached":
            reconnectController.reset()
            hadAttachedInCurrentSession = true
            isConnected = true
            hasActiveSession = true
            statusText = activeProfile?.displayName ?? L10n.tr("ssh_pty_ready")
            restorePreferredMuxTabIfNeeded()
            refreshMuxState()
        case "tabs_changed":
            refreshMuxState()
        case "detached":
            let reason = json["reason"] as? String
            _ = RustBridge.muxDetach()
            isConnected = false
            hasActiveSession = false
            muxTabCount = 0
            muxTabIndex = 0
            historyOffset = 0
            statusText = L10n.tr("ssh_disconnected")
            if !isManualDisconnect, hadAttachedInCurrentSession, activeProfile?.useMux == true {
                scheduleMuxReconnect()
            } else if let reason, !reason.isEmpty {
                authController.enqueueError(title: L10n.tr("mux_detached"), message: reason)
            }
        case "error":
            let message = json["message"] as? String ?? L10n.tr("ssh_unknown_error")
            _ = RustBridge.muxDetach()
            isConnected = false
            hasActiveSession = false
            statusText = L10n.tr("ssh_unknown_error")
            lastError = true
            if !isManualDisconnect, hadAttachedInCurrentSession, activeProfile?.useMux == true {
                scheduleMuxReconnect()
            } else {
                authController.enqueueError(title: L10n.tr("mux_error_title"), message: message)
            }
        default:
            break
        }
    }

    private func handleSshEvent(_ raw: String) {
        guard let json = parseJsonObject(raw),
              let type = json["type"] as? String else { return }

        switch type {
        case "banner":
            if let message = json["message"] as? String, !message.isEmpty {
                statusText = message
            }
        case "verify_host":
            let title = json["title"] as? String ?? L10n.tr("ssh_verify_host_title")
            let message = json["message"] as? String ?? L10n.tr("ssh_verify_host_title")
            authController.enqueueHostVerify(isMux: false, title: title, message: message)
        case "host_verification_failed":
            _ = RustBridge.sshDisconnect()
            isConnected = false
            hasActiveSession = false
            statusText = L10n.tr("ssh_unknown_error")
            lastError = true
            let address = json["remote_address"] as? String ?? ""
            let fingerprint = json["fingerprint"] as? String ?? ""
            let message = address.isEmpty && fingerprint.isEmpty
                ? L10n.tr("ssh_verify_host_title")
                : "\(address)\n\(fingerprint)"
            authController.enqueueError(title: L10n.tr("ssh_verify_host_title"), message: message)
        case "authenticate":
            enqueueAuth(isMux: false, json: json)
        case "authenticated":
            statusText = L10n.tr("ssh_opening_pty")
            if let err = RustBridge.sshOpenPty() {
                statusText = L10n.tr("ssh_unknown_error")
            lastError = true
                authController.enqueueError(title: L10n.tr("ssh_unknown_error"), message: err)
            }
        case "pty_ready":
            isConnected = true
            hasActiveSession = true
            statusText = activeProfile?.displayName ?? L10n.tr("ssh_pty_ready")
        case "pty_exited":
            _ = RustBridge.sshDisconnect()
            isConnected = false
            hasActiveSession = false
            statusText = L10n.tr("ssh_disconnected")
        case "pty_error":
            _ = RustBridge.sshDisconnect()
            let message = json["message"] as? String ?? L10n.tr("ssh_unknown_error")
            isConnected = false
            hasActiveSession = false
            statusText = L10n.tr("ssh_unknown_error")
            lastError = true
            authController.enqueueError(title: L10n.tr("ssh_unknown_error"), message: message)
        case "error", "control_error":
            _ = RustBridge.sshDisconnect()
            let message = json["message"] as? String ?? L10n.tr("ssh_error_title")
            isConnected = false
            hasActiveSession = false
            statusText = L10n.tr("ssh_unknown_error")
            lastError = true
            authController.enqueueError(title: L10n.tr("ssh_error_title"), message: message)
        default:
            break
        }
    }

    private func enqueueAuth(isMux: Bool, json: [String: Any]) {
        let username = json["username"] as? String ?? activeProfile?.user ?? ""
        let instructions = json["instructions"] as? String ?? ""
        let rawPrompts = json["prompts"] as? [[String: Any]] ?? []
        let prompts: [AuthPromptItem]
        if rawPrompts.isEmpty {
            prompts = [AuthPromptItem(prompt: L10n.tr("ssh_authentication_answer"), echo: false)]
        } else {
            prompts = rawPrompts.map { item in
                let text = (item["prompt"] as? String)
                    ?? (item["text"] as? String)
                    ?? L10n.tr("ssh_authentication_answer")
                let echo = item["echo"] as? Bool ?? false
                return AuthPromptItem(prompt: text, echo: echo)
            }
        }
        authController.enqueueAuthenticate(
            isMux: isMux,
            username: username,
            instructions: instructions,
            prompts: prompts
        )
    }

    private func parseJsonObject(_ raw: String) -> [String: Any]? {
        guard let data = raw.data(using: .utf8) else { return nil }
        return try? JSONSerialization.jsonObject(with: data) as? [String: Any]
    }

    func refreshMuxState() {
        guard let json = RustBridge.muxCurrentTabs(),
              let data = json.data(using: .utf8),
              let tabs = try? JSONSerialization.jsonObject(with: data) as? [[String: Any]] else {
            muxTabCount = 0
            muxTabIndex = 0
            isMuxMode = RustBridge.muxReady()
            return
        }
        muxTabCount = tabs.count
        if let activeIdx = tabs.firstIndex(where: { ($0["active"] as? Bool) == true }) {
            muxTabIndex = activeIdx
            if let tabId = (tabs[activeIdx]["tab_id"] as? NSNumber)?.int64Value {
                preferredRemoteTabId = tabId
                if let profileId = activeProfile?.id {
                    savePreferredRemoteTabId(tabId, for: profileId)
                }
            }
        } else {
            muxTabIndex = 0
        }
        isMuxMode = !tabs.isEmpty
    }

    func switchMuxTab(delta: Int) {
        if RustBridge.muxActivateRelative(delta: Int32(delta)) == nil {
            historyOffset = 0
            refreshMuxState()
        }
    }

    func createMuxTab() {
        if RustBridge.muxSpawnTab() == nil {
            historyOffset = 0
            refreshMuxState()
        }
    }

    func closeActiveMuxTab() {
        if RustBridge.muxCloseActiveTab() == nil {
            refreshMuxState()
        }
    }

    func cancelInteractiveConnect() {
        isManualDisconnect = true
        hadAttachedInCurrentSession = false
        reconnectController.reset()
    }

    func disconnect(isAutoReconnect: Bool = false) {
        if !isAutoReconnect {
            isManualDisconnect = true
            hadAttachedInCurrentSession = false
            reconnectController.reset()
        }
        if isMuxMode {
            _ = RustBridge.muxDetach()
        } else {
            _ = RustBridge.sshDisconnect()
        }
        authController.clearAll()
        isConnected = false
        hasActiveSession = false
        if !isAutoReconnect {
            isMuxMode = false
        }
        muxTabCount = 0
        muxTabIndex = 0
        statusText = L10n.tr("ssh_disconnected")
    }
}

struct MainTerminalView: View {
    @Environment(\.scenePhase) private var scenePhase
    @ObservedObject private var localization = LocalizationManager.shared
    @StateObject private var session = TerminalSessionViewModel()
    @StateObject private var keyboard = TerminalKeyboardModel()
    @StateObject private var selection = TerminalSelectionController()
    @ObservedObject private var updater = AppUpdater.shared
    @State private var scrollToBottomTrigger: (() -> Void)?
    @State private var showKeyboardTrigger: (() -> Void)?

    var body: some View {
        ZStack {
            VStack(spacing: 0) {
                topBar
                ZStack(alignment: .bottom) {
                    terminalViewport
                        .padding(.bottom, session.terminalReady ? SharedThemeTokens.extraKeysHeightDp : 0)
                        .ignoresSafeArea(.keyboard, edges: .bottom)
                    if session.historyOffset > 0 {
                        HStack {
                            Spacer()
                            Button {
                                if let trigger = scrollToBottomTrigger {
                                    trigger()
                                } else {
                                    let offset = RustBridge.scrollToBottom()
                                    session.historyOffset = offset
                                }
                            } label: {
                                HStack(spacing: 5) {
                                    Image(systemName: "arrow.down")
                                        .font(.system(size: 12, weight: .bold))
                                    Text(L10n.tr("history_live_button"))
                                        .font(.system(size: 12, weight: .semibold))
                                }
                                .foregroundStyle(TerminalTheme.inkOnAccent)
                                .padding(.horizontal, 14)
                                .frame(minHeight: 34)
                                .background(Capsule().fill(TerminalTheme.cyan.opacity(0.94)))
                                .shadow(color: .black.opacity(0.45), radius: 8, y: 3)
                                .padding(.top, 12)
                                .padding(.leading, 14)
                                .padding(.trailing, 10)
                                .padding(.bottom, 8)
                                .contentShape(Rectangle())
                            }
                            .buttonStyle(.plain)
                        }
                        .padding(.bottom, session.terminalReady ? SharedThemeTokens.extraKeysHeightDp : 0)
                    }
                    if session.terminalReady {
                        TerminalKeyboardView(
                            model: keyboard,
                            onShowKeyboard: {
                                showKeyboardTrigger?()
                            },
                            onHideKeyboard: {
                                UIApplication.shared.sendAction(
                                    #selector(UIResponder.resignFirstResponder),
                                    to: nil,
                                    from: nil,
                                    for: nil
                                )
                            }
                        )
                    }
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity)
            }
            .background(TerminalTheme.oledBlack)

            if session.showGestureHint {
                GestureHintOverlay {
                    session.showGestureHint = false
                }
                .transition(.opacity)
                .zIndex(10)
            }
        }
        .preferredColorScheme(.dark)
        .tint(TerminalTheme.cyan)
        .onAppear {
            keyboard.terminalReady = session.terminalReady
            session.replayPendingChallenges()
        }
        .onChange(of: session.terminalReady) { ready in
            keyboard.terminalReady = ready
        }
        .onChange(of: scenePhase) { newPhase in
            session.handleScenePhaseChange(newPhase)
        }
        .alert(L10n.tr("mux_close_tab_title"), isPresented: $session.showCloseTabConfirm) {
            Button(L10n.tr("selection_cancel"), role: .cancel) {}
            Button(L10n.tr("mux_close_tab"), role: .destructive) {
                session.closeActiveMuxTab()
            }
        } message: {
            Text(L10n.tr("mux_close_tab_message"))
        }
        .alert(
            hostVerifyTitle,
            isPresented: isHostVerifyPresented
        ) {
            Button(L10n.tr("ssh_reject_host"), role: .destructive) {
                session.cancelInteractiveConnect()
                session.authController.answerHostVerification(trust: false)
            }
            Button(L10n.tr("ssh_trust_host")) {
                session.authController.answerHostVerification(trust: true)
            }
        } message: {
            Text(hostVerifyMessage)
        }
        .alert(
            errorAlertTitle,
            isPresented: isErrorAlertPresented
        ) {
            Button(L10n.tr("gesture_guide_dismiss")) {
                session.authController.dismissError()
            }
        } message: {
            Text(errorAlertMessage)
        }
        .sheet(isPresented: isAuthSheetPresented) {
            if case .authenticate(_, _, let username, let instructions, let prompts) = session.authController.currentChallenge {
                AuthChallengeSheet(
                    controller: session.authController,
                    username: username,
                    instructions: instructions,
                    prompts: prompts
                )
            }
        }
        .sheet(
            isPresented: Binding(
                get: { selection.exportShareText != nil },
                set: { if !$0 { selection.exportShareText = nil } }
            )
        ) {
            if let text = selection.exportShareText {
                ShareSheet(items: [text])
            }
        }
        .onAppear {
            AppUpdater.shared.cleanupCachedIpas()
            AppUpdater.shared.checkForUpdates(manual: false)
        }
        .sheet(isPresented: $updater.showUpdateSheet) {
            UpdatePromptSheet(updater: updater)
        }
        .sheet(isPresented: $session.showConnectionSheet) {
            ConnectionSheet(
                profileStore: session.profileStore,
                proxyStore: session.proxyStore
            ) { profile in
                session.connect(profile: profile)
            }
        }
        .sheet(isPresented: $session.showSettingsSheet) {
            SettingsView(
                profileStore: session.profileStore,
                proxyStore: session.proxyStore,
                zoomPercent: $session.zoomPercent,
                onShowGestureGuide: {
                    session.showGestureHint = true
                }
            )
        }
    }

    private var isHostVerifyPresented: Binding<Bool> {
        Binding(
            get: {
                if case .hostVerify = session.authController.currentChallenge { return true }
                return false
            },
            set: { presented in
                if !presented, case .hostVerify = session.authController.currentChallenge {
                    session.authController.answerHostVerification(trust: false)
                }
            }
        )
    }

    private var hostVerifyTitle: String {
        if case .hostVerify(_, _, let title, _) = session.authController.currentChallenge { return title }
        return L10n.tr("ssh_verify_host_title")
    }

    private var hostVerifyMessage: String {
        if case .hostVerify(_, _, _, let message) = session.authController.currentChallenge { return message }
        return ""
    }

    private var isErrorAlertPresented: Binding<Bool> {
        Binding(
            get: {
                if case .errorAlert = session.authController.currentChallenge { return true }
                return false
            },
            set: { presented in
                if !presented, case .errorAlert = session.authController.currentChallenge {
                    session.authController.dismissError()
                }
            }
        )
    }

    private var errorAlertTitle: String {
        if case .errorAlert(_, let title, _) = session.authController.currentChallenge { return title }
        return L10n.tr("ssh_unknown_error")
    }

    private var errorAlertMessage: String {
        if case .errorAlert(_, _, let message) = session.authController.currentChallenge { return message }
        return ""
    }

    private var isAuthSheetPresented: Binding<Bool> {
        Binding(
            get: {
                if case .authenticate = session.authController.currentChallenge { return true }
                return false
            },
            set: { presented in
                if !presented, case .authenticate = session.authController.currentChallenge {
                    session.authController.cancelAuthentication()
                }
            }
        )
    }

    private var topBar: some View {
        VStack(spacing: 0) {
            HStack(spacing: 6) {
                Circle()
                    .fill(session.statusDotColor)
                    .frame(width: 8, height: 8)

                if session.isMuxMode && session.muxTabCount > 0 {
                    muxIconButton("chevron.left", disabled: session.muxTabIndex <= 0) {
                        session.switchMuxTab(delta: -1)
                    }

                    Text("\(session.muxTabIndex + 1)/\(max(session.muxTabCount, 1))")
                        .font(.system(size: 11, weight: .semibold, design: .monospaced))
                        .foregroundStyle(TerminalTheme.inkPrimary)
                        .padding(.horizontal, 4)

                    muxIconButton("chevron.right", disabled: session.muxTabIndex >= session.muxTabCount - 1) {
                        session.switchMuxTab(delta: 1)
                    }

                    muxIconButton("plus") {
                        session.createMuxTab()
                    }

                    muxIconButton("xmark", tint: TerminalTheme.crimson) {
                        session.showCloseTabConfirm = true
                    }
                } else {
                    Text(session.statusText)
                        .font(.system(size: 12, weight: .medium, design: .monospaced))
                        .foregroundStyle(TerminalTheme.inkPrimary)
                        .lineLimit(1)
                }

                Spacer()

                Button {
                    session.showSettingsSheet = true
                } label: {
                    Image(systemName: "gearshape")
                        .font(.system(size: 13, weight: .medium))
                        .foregroundStyle(TerminalTheme.inkPrimary)
                        .frame(width: 28, height: 26)
                        .background(
                            RoundedRectangle(cornerRadius: 7, style: .continuous)
                                .fill(TerminalTheme.surface)
                        )
                        .overlay(
                            RoundedRectangle(cornerRadius: 7, style: .continuous)
                                .strokeBorder(TerminalTheme.border, lineWidth: 1)
                        )
                }
                .buttonStyle(.plain)

                Button {
                    if session.isConnected || session.hasActiveSession {
                        session.disconnect()
                    } else {
                        session.showConnectionSheet = true
                    }
                } label: {
                    let active = session.isConnected || session.hasActiveSession
                    if active {
                        Text(L10n.tr("ssh_disconnect"))
                            .font(.system(size: 11, weight: .semibold))
                            .foregroundStyle(TerminalTheme.crimson)
                            .padding(.horizontal, 10)
                            .frame(height: 26)
                            .background(
                                RoundedRectangle(cornerRadius: 7, style: .continuous)
                                    .fill(TerminalTheme.surface)
                            )
                            .overlay(
                                RoundedRectangle(cornerRadius: 7, style: .continuous)
                                    .strokeBorder(TerminalTheme.crimson, lineWidth: 1)
                            )
                    } else {
                        Image(systemName: "plus")
                            .font(.system(size: 13, weight: .bold))
                            .foregroundStyle(TerminalTheme.cyan)
                            .frame(width: 28, height: 26)
                            .background(
                                RoundedRectangle(cornerRadius: 7, style: .continuous)
                                    .fill(TerminalTheme.cyanTint)
                            )
                            .overlay(
                                RoundedRectangle(cornerRadius: 7, style: .continuous)
                                    .strokeBorder(TerminalTheme.cyan, lineWidth: 1)
                            )
                            .accessibilityLabel(L10n.tr("ssh_connect"))
                    }
                }
                .buttonStyle(.plain)
            }
            .padding(.horizontal, 10)
            .frame(height: SharedThemeTokens.topBarHeightDp)
            .background(TerminalTheme.barSecondary)

            TerminalTheme.hairlineDivider
        }
    }

    private func muxIconButton(
        _ systemImage: String,
        tint: Color = TerminalTheme.inkPrimary,
        disabled: Bool = false,
        action: @escaping () -> Void
    ) -> some View {
        Button(action: action) {
            Image(systemName: systemImage)
                .font(.system(size: 11, weight: .semibold))
                .foregroundStyle(disabled ? TerminalTheme.inkMuted.opacity(0.4) : tint)
                .frame(width: SharedThemeTokens.topBarButtonWidthDp, height: SharedThemeTokens.topBarButtonHeightDp)
                .background(
                    RoundedRectangle(cornerRadius: SharedThemeTokens.topBarButtonCornerRadiusDp, style: .continuous)
                        .fill(TerminalTheme.surface)
                )
                .overlay(
                    RoundedRectangle(cornerRadius: SharedThemeTokens.topBarButtonCornerRadiusDp, style: .continuous)
                        .strokeBorder(TerminalTheme.border, lineWidth: SharedThemeTokens.borderWidthDp)
                )
        }
        .buttonStyle(.plain)
        .disabled(disabled)
    }

    private var terminalViewport: some View {
        GeometryReader { geo in
            ZStack {
                TerminalSurfaceRepresentable(
                    selectionController: selection,
                    isTerminalReady: session.terminalReady,
                    isPumpPaused: scenePhase == .background,
                    modifierProvider: { keyboard.readAndConsumeModifiers().metaState },
                    onFrameTick: { session.pumpFrame() },
                    onZoomChanged: { session.zoomPercent = $0 },
                    onHistoryOffsetChanged: { session.historyOffset = $0 },
                    onKeyboardVisibilityChanged: { session.isKeyboardVisible = $0 },
                    onShowKeyboardReady: { trigger in
                        DispatchQueue.main.async {
                            showKeyboardTrigger = trigger
                        }
                    },
                    onScrollToBottomReady: { trigger in
                        DispatchQueue.main.async {
                            scrollToBottomTrigger = trigger
                        }
                    },
                    onMarkedTextChanged: { text in
                        DispatchQueue.main.async {
                            session.markedText = text
                        }
                    }
                )
                .frame(maxWidth: .infinity, maxHeight: .infinity)

                if !session.markedText.isEmpty {
                    VStack {
                        Spacer()
                        HStack {
                            Text(session.markedText)
                                .font(.system(size: 13, design: .monospaced))
                                .foregroundStyle(TerminalTheme.inkPrimary)
                                .padding(.horizontal, 10)
                                .padding(.vertical, 5)
                                .obsidianCard(
                                    background: TerminalTheme.modal.opacity(0.95),
                                    cornerRadius: 8,
                                    borderColor: TerminalTheme.cyan
                                )
                            Spacer()
                        }
                        .padding(.horizontal, 10)
                        .padding(.bottom, 8)
                    }
                    .allowsHitTesting(false)
                }

                if selection.isSelectionActive || selection.isPasteOnlyActive {
                    let anchor = selection.menuAnchorRect ?? CGRect(x: geo.size.width * 0.5, y: 80, width: 0, height: 0)
                    let targetY: CGFloat = anchor.minY > 56
                        ? anchor.minY - 28
                        : min(geo.size.height - 28, anchor.maxY + 28)
                    let clampedX = min(max(anchor.midX, 96), max(96, geo.size.width - 96))
                    SelectionActionBarView(controller: selection)
                        .position(x: clampedX, y: max(28, targetY))
                }

                if let toast = session.toastMessage {
                    VStack {
                        Spacer()
                        Text(toast)
                            .font(.system(size: 12, weight: .medium))
                            .foregroundStyle(TerminalTheme.inkPrimary)
                            .padding(.horizontal, 14)
                            .padding(.vertical, 8)
                            .obsidianCard(
                                background: TerminalTheme.modal.opacity(0.95),
                                cornerRadius: 16,
                                borderColor: TerminalTheme.border
                            )
                            .shadow(color: .black.opacity(0.45), radius: 8, y: 3)
                            .padding(.bottom, 18)
                    }
                    .allowsHitTesting(false)
                    .transition(.opacity)
                }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
        }
    }

    private func placeholderSheet(title: String, subtitle: String) -> some View {
        VStack(spacing: 12) {
            Text(title)
                .font(.headline)
                .foregroundStyle(TerminalTheme.inkPrimary)
            Text(subtitle)
                .font(.subheadline)
                .foregroundStyle(TerminalTheme.inkMuted)
                .multilineTextAlignment(.center)
                .padding(.horizontal, 24)
            Button(L10n.tr("update_later")) {
                session.showConnectionSheet = false
                session.showSettingsSheet = false
            }
            .foregroundStyle(TerminalTheme.cyan)
            .padding(.top, 8)
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(TerminalTheme.canvas)
    }
}
