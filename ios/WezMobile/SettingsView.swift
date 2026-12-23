import SwiftUI

struct SettingsView: View {
    @ObservedObject var profileStore: ProfileStore
    @ObservedObject var proxyStore: ProxyStore
    @ObservedObject private var localization = LocalizationManager.shared
    @ObservedObject private var updater = AppUpdater.shared
    @Binding var zoomPercent: Int
    let onShowGestureGuide: () -> Void
    @Environment(\.dismiss) private var dismiss

    @State private var sliderValue: Double
    @State private var keyInfos: [SshKeyInfo] = []
    @State private var knownHostsCount: Int = 0
    @State private var showDocumentPicker = false
    @State private var showPasteKeySheet = false
    @State private var editingKeyName: String = ""
    @State private var editingKeyContent: String = ""
    @State private var keyToDelete: SshKeyInfo?
    @State private var showClearKnownHostsConfirm = false
    @State private var showProxyManageSheet = false
    @State private var keyErrorText: String?

    init(
        profileStore: ProfileStore,
        proxyStore: ProxyStore,
        zoomPercent: Binding<Int>,
        onShowGestureGuide: @escaping () -> Void
    ) {
        self.profileStore = profileStore
        self.proxyStore = proxyStore
        self._zoomPercent = zoomPercent
        self.onShowGestureGuide = onShowGestureGuide
        self._sliderValue = State(initialValue: Double(zoomPercent.wrappedValue))
    }

    private var appVersion: String {
        let short = Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? "0.0.0"
        let build = Bundle.main.infoDictionary?["CFBundleVersion"] as? String ?? "0"
        return "\(short) (\(build))"
    }

    var body: some View {
        NavigationStack {
            List {
                displaySection
                languageSection
                sshKeysSection
                proxiesSection
                helpSection
                updatesSection
                aboutSection
            }
            .listStyle(.insetGrouped)
            .scrollContentBackground(.hidden)
            .background(TerminalTheme.canvas)
            .navigationTitle(L10n.tr("settings.title"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button(L10n.tr("common.close")) {
                        dismiss()
                    }
                    .foregroundStyle(TerminalTheme.cyan)
                }
            }
            .onAppear {
                sliderValue = Double(zoomPercent)
                refreshKeyState()
            }
            .sheet(isPresented: $showDocumentPicker) {
                DocumentPickerView { url in
                    do {
                        _ = try SshKeyStore.importKey(from: url)
                        keyErrorText = nil
                        refreshKeyState()
                    } catch {
                        keyErrorText = error.localizedDescription
                    }
                }
            }
            .sheet(isPresented: $showPasteKeySheet) {
                PasteKeySheet(
                    initialName: editingKeyName,
                    initialContent: editingKeyContent
                ) { _ in
                    keyErrorText = nil
                    refreshKeyState()
                }
            }
            .sheet(isPresented: $showProxyManageSheet) {
                ProxyManageSheet(proxyStore: proxyStore, profileStore: profileStore)
            }
            .alert(L10n.tr("keys.delete_title"), isPresented: deleteKeyAlertPresented) {
                Button(L10n.tr("common.cancel"), role: .cancel) {
                    keyToDelete = nil
                }
                Button(L10n.tr("common.delete"), role: .destructive) {
                    if let key = keyToDelete {
                        SshKeyStore.deleteKey(name: key.name)
                        keyToDelete = nil
                        refreshKeyState()
                    }
                }
            } message: {
                Text(L10n.tr("keys.delete_message", keyToDelete?.name ?? ""))
            }
            .alert(L10n.tr("keys.clear_known_hosts_title"), isPresented: $showClearKnownHostsConfirm) {
                Button(L10n.tr("common.cancel"), role: .cancel) {}
                Button(L10n.tr("keys.clear_known_hosts"), role: .destructive) {
                    SshKeyStore.clearKnownHosts()
                    refreshKeyState()
                }
            } message: {
                Text(L10n.tr("keys.clear_known_hosts_message"))
            }
        }
        .preferredColorScheme(.dark)
    }

    private var deleteKeyAlertPresented: Binding<Bool> {
        Binding(
            get: { keyToDelete != nil },
            set: { if !$0 { keyToDelete = nil } }
        )
    }

    private var displaySection: some View {
        Section {
            VStack(alignment: .leading, spacing: 10) {
                HStack {
                    Text(L10n.tr("settings.zoom_label"))
                        .foregroundStyle(TerminalTheme.inkPrimary)
                    Spacer()
                    Text("\(Int(sliderValue.rounded()))%")
                        .font(.system(.subheadline, design: .monospaced).weight(.semibold))
                        .foregroundStyle(TerminalTheme.cyan)
                }

                Slider(
                    value: $sliderValue,
                    in: Double(TerminalZoom.minPercent)...Double(TerminalZoom.maxPercent),
                    step: Double(TerminalZoom.stepPercent)
                ) { editing in
                    if !editing {
                        let clamped = TerminalZoom.clamp(Int(sliderValue.rounded()))
                        zoomPercent = clamped
                        TerminalZoom.save(clamped)
                        _ = RustBridge.setTerminalZoom(Int32(clamped))
                        _ = RustBridge.syncRemotePtySize()
                    }
                }
                .tint(TerminalTheme.cyan)

                TerminalGridPreviewView(zoomPercent: Int(sliderValue.rounded()))
            }
            .padding(.vertical, 4)
        } header: {
            Text(L10n.tr("settings.section.display"))
        }
        .listRowBackground(TerminalTheme.barSecondary)
    }

    private var languageSection: some View {
        Section {
            Picker(L10n.tr("settings.section.language"), selection: $localization.language) {
                ForEach(AppLanguage.allCases) { lang in
                    Text(lang.displayName).tag(lang)
                }
            }
            .pickerStyle(.menu)
            .tint(TerminalTheme.cyan)
        } header: {
            Text(L10n.tr("settings.section.language"))
        }
        .listRowBackground(TerminalTheme.barSecondary)
    }

    private var sshKeysSection: some View {
        Section {
            if keyInfos.isEmpty {
                Text(L10n.tr("keys.empty"))
                    .font(.subheadline)
                    .foregroundStyle(TerminalTheme.inkMuted)
            } else {
                ForEach(keyInfos) { info in
                    HStack {
                        VStack(alignment: .leading, spacing: 2) {
                            Text(info.name)
                                .font(.system(.subheadline, design: .monospaced).weight(.semibold))
                                .foregroundStyle(TerminalTheme.inkPrimary)
                            HStack(spacing: 8) {
                                Text("\(info.sizeBytes) B")
                                    .font(.caption.monospaced())
                                    .foregroundStyle(TerminalTheme.inkMuted)
                                if info.hasCompanionPublicKey {
                                    Text(L10n.tr("keys.companion_pub"))
                                        .font(.caption2.weight(.semibold))
                                        .foregroundStyle(TerminalTheme.emerald)
                                        .padding(.horizontal, 5)
                                        .padding(.vertical, 1)
                                        .background(Capsule().fill(TerminalTheme.emerald.opacity(0.16)))
                                }
                            }
                        }
                        Spacer()
                        Button {
                            editingKeyName = info.name
                            editingKeyContent = SshKeyStore.readKeyContent(name: info.name) ?? ""
                            showPasteKeySheet = true
                        } label: {
                            Image(systemName: "pencil")
                                .font(.system(size: 13))
                                .foregroundStyle(TerminalTheme.cyan)
                        }
                        .buttonStyle(.plain)
                        .padding(.trailing, 8)

                        Button {
                            keyToDelete = info
                        } label: {
                            Image(systemName: "trash")
                                .font(.system(size: 13))
                                .foregroundStyle(TerminalTheme.crimson)
                        }
                        .buttonStyle(.plain)
                    }
                }
            }

            HStack(spacing: 12) {
                Button {
                    showDocumentPicker = true
                } label: {
                    Label(L10n.tr("keys.import"), systemImage: "square.and.arrow.down")
                        .font(.subheadline.weight(.medium))
                        .foregroundStyle(TerminalTheme.cyan)
                }
                .buttonStyle(.plain)

                Spacer()

                Button {
                    editingKeyName = ""
                    editingKeyContent = ""
                    showPasteKeySheet = true
                } label: {
                    Label(L10n.tr("keys.paste"), systemImage: "doc.on.clipboard")
                        .font(.subheadline.weight(.medium))
                        .foregroundStyle(TerminalTheme.cyan)
                }
                .buttonStyle(.plain)
            }

            if let keyErrorText {
                Text(keyErrorText)
                    .font(.caption)
                    .foregroundStyle(TerminalTheme.crimson)
            }

            HStack {
                Text(L10n.tr("keys.known_hosts"))
                    .foregroundStyle(TerminalTheme.inkPrimary)
                Spacer()
                Text(L10n.tr("keys.known_hosts_count", knownHostsCount))
                    .font(.caption.monospaced())
                    .foregroundStyle(TerminalTheme.inkMuted)
                Button(L10n.tr("keys.clear_known_hosts")) {
                    showClearKnownHostsConfirm = true
                }
                .font(.caption.weight(.semibold))
                .foregroundStyle(knownHostsCount > 0 ? TerminalTheme.crimson : TerminalTheme.inkMuted)
                .disabled(knownHostsCount == 0)
                .buttonStyle(.plain)
                .padding(.leading, 8)
            }
        } header: {
            Text(L10n.tr("settings.section.keys"))
        }
        .listRowBackground(TerminalTheme.barSecondary)
    }

    private var proxiesSection: some View {
        Section {
            HStack {
                VStack(alignment: .leading, spacing: 2) {
                    Text(L10n.tr("proxy.title"))
                        .foregroundStyle(TerminalTheme.inkPrimary)
                    Text(
                        proxyStore.proxies.isEmpty
                            ? L10n.tr("proxy.none")
                            : L10n.tr("proxy.count", proxyStore.proxies.count)
                    )
                    .font(.caption)
                    .foregroundStyle(TerminalTheme.inkMuted)
                }
                Spacer()
                Button(L10n.tr("proxy.manage")) {
                    showProxyManageSheet = true
                }
                .font(.subheadline.weight(.semibold))
                .foregroundStyle(TerminalTheme.cyan)
                .buttonStyle(.plain)
            }
        } header: {
            Text(L10n.tr("settings.section.proxies"))
        }
        .listRowBackground(TerminalTheme.barSecondary)
    }

    private var helpSection: some View {
        Section {
            Button {
                dismiss()
                onShowGestureGuide()
            } label: {
                HStack {
                    Label(L10n.tr("settings.gesture_guide"), systemImage: "hand.tap")
                        .foregroundStyle(TerminalTheme.inkPrimary)
                    Spacer()
                    Image(systemName: "chevron.right")
                        .font(.caption)
                        .foregroundStyle(TerminalTheme.inkMuted)
                }
            }
        } header: {
            Text(L10n.tr("settings.section.help"))
        }
        .listRowBackground(TerminalTheme.barSecondary)
    }

    private var updatesSection: some View {
        Section {
            HStack {
                Text(L10n.tr("updater.check"))
                    .foregroundStyle(TerminalTheme.inkPrimary)
                Spacer()
                if let plan = updater.updatePlan {
                    Text(plan.latestRelease.tagName)
                        .font(.caption2.monospaced().weight(.bold))
                        .foregroundStyle(TerminalTheme.inkOnAccent)
                        .padding(.horizontal, 6)
                        .padding(.vertical, 2)
                        .background(Capsule().fill(TerminalTheme.cyan))
                }
                Button {
                    updater.checkForUpdates(manual: true)
                } label: {
                    if updater.isChecking {
                        ProgressView().tint(TerminalTheme.cyan)
                    } else {
                        Image(systemName: "arrow.triangle.2.circlepath")
                            .foregroundStyle(TerminalTheme.cyan)
                    }
                }
                .buttonStyle(.plain)
            }

            if !updater.statusText.isEmpty {
                Text(updater.statusText)
                    .font(.caption)
                    .foregroundStyle(TerminalTheme.inkMuted)
            }

            if updater.verifiedLocalIpaURL != nil {
                Button {
                    updater.showUpdateSheet = true
                } label: {
                    Label(L10n.tr("updater.share_ipa"), systemImage: "square.and.arrow.up")
                        .font(.subheadline.weight(.medium))
                        .foregroundStyle(TerminalTheme.emerald)
                }
                .buttonStyle(.plain)
            }

            if updater.canOpenSideStore || updater.canOpenAltStore {
                Button {
                    updater.addSource(scheme: updater.canOpenSideStore ? "sidestore" : "altstore")
                } label: {
                    Label(L10n.tr("updater.add_source"), systemImage: "plus.app")
                        .font(.subheadline.weight(.medium))
                        .foregroundStyle(TerminalTheme.cyan)
                }
                .buttonStyle(.plain)
            }
        } header: {
            Text(L10n.tr("updater.section"))
        }
        .listRowBackground(TerminalTheme.barSecondary)
    }

    private var aboutSection: some View {
        Section {
            HStack {
                Text(L10n.tr("settings.about.app_version"))
                    .foregroundStyle(TerminalTheme.inkPrimary)
                Spacer()
                Text(appVersion)
                    .font(.caption.monospaced())
                    .foregroundStyle(TerminalTheme.inkMuted)
            }
            HStack {
                Text(L10n.tr("settings.about.core_version"))
                    .foregroundStyle(TerminalTheme.inkPrimary)
                Spacer()
                Text(RustBridge.coreVersion())
                    .font(.caption.monospaced())
                    .foregroundStyle(TerminalTheme.inkMuted)
            }
            VStack(alignment: .leading, spacing: 4) {
                Text(L10n.tr("settings.about.license"))
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(TerminalTheme.inkPrimary)
                Text(L10n.tr("settings.about.trademark"))
                    .font(.caption2)
                    .foregroundStyle(TerminalTheme.inkMuted)
            }
            .padding(.vertical, 2)
            if let releasesURL = URL(string: "https://github.com/Wishing/WezMobile/releases") {
                Link(destination: releasesURL) {
                    HStack {
                        Text(L10n.tr("settings.about.github_releases"))
                            .foregroundStyle(TerminalTheme.cyan)
                        Spacer()
                        Image(systemName: "arrow.up.right.square")
                            .font(.caption)
                            .foregroundStyle(TerminalTheme.cyan)
                    }
                }
            }
        } header: {
            Text(L10n.tr("settings.section.about"))
        }
        .listRowBackground(TerminalTheme.barSecondary)
    }

    private func refreshKeyState() {
        keyInfos = SshKeyStore.listKeyInfos()
        knownHostsCount = SshKeyStore.knownHostsCount()
    }
}
