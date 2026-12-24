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
            ScrollView {
                VStack(alignment: .leading, spacing: 14) {
                    languageSection
                    displaySection
                    sshKeysSection
                    proxiesSection
                    updatesSection
                    developerSection
                }
                .padding(.horizontal, 14)
                .padding(.vertical, 12)
            }
            .background(TerminalTheme.canvas)
            .toolbarBackground(TerminalTheme.barSecondary, for: .navigationBar)
            .toolbarBackground(.visible, for: .navigationBar)
            .navigationTitle(L10n.tr("settings_title"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button(L10n.tr("update_later")) {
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
            .alert(L10n.tr("ssh_key_delete_title"), isPresented: deleteKeyAlertPresented) {
                Button(L10n.tr("selection_cancel"), role: .cancel) {
                    keyToDelete = nil
                }
                Button(L10n.tr("ssh_key_delete_action"), role: .destructive) {
                    if let key = keyToDelete {
                        SshKeyStore.deleteKey(name: key.name)
                        keyToDelete = nil
                        refreshKeyState()
                    }
                }
            } message: {
                Text(L10n.tr("ssh_key_delete_message", keyToDelete?.name ?? ""))
            }
            .alert(L10n.tr("ssh_known_hosts_clear_title"), isPresented: $showClearKnownHostsConfirm) {
                Button(L10n.tr("selection_cancel"), role: .cancel) {}
                Button(L10n.tr("ssh_known_hosts_clear"), role: .destructive) {
                    SshKeyStore.clearKnownHosts()
                    refreshKeyState()
                }
            } message: {
                Text(L10n.tr("ssh_known_hosts_clear_message"))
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
        VStack(alignment: .leading, spacing: 10) {
            TerminalTheme.obsidianSectionHeader(L10n.tr("settings_zoom_title"))

            HStack {
                Text(L10n.tr("settings_zoom_label"))
                    .font(.subheadline)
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

            TerminalTheme.hairlineDivider

            Button {
                dismiss()
                onShowGestureGuide()
            } label: {
                HStack {
                    Label(L10n.tr("gesture_guide_title"), systemImage: "hand.tap")
                        .font(.subheadline)
                        .foregroundStyle(TerminalTheme.inkPrimary)
                    Spacer()
                    Image(systemName: "chevron.right")
                        .font(.caption)
                        .foregroundStyle(TerminalTheme.inkMuted)
                }
                .padding(.vertical, 2)
            }
            .buttonStyle(.plain)
        }
        .padding(14)
        .frame(maxWidth: .infinity, alignment: .leading)
        .obsidianCard(background: TerminalTheme.surface, cornerRadius: 12, borderColor: TerminalTheme.border)
    }

    private var languageSection: some View {
        VStack(alignment: .leading, spacing: 10) {
            TerminalTheme.obsidianSectionHeader(L10n.tr("settings_language_title"))
            HStack {
                Text(L10n.tr("settings_language_title"))
                    .font(.subheadline)
                    .foregroundStyle(TerminalTheme.inkPrimary)
                Spacer()
                Picker(L10n.tr("settings_language_title"), selection: $localization.language) {
                    ForEach(AppLanguage.allCases) { lang in
                        Text(lang.displayName).tag(lang)
                    }
                }
                .pickerStyle(.menu)
                .tint(TerminalTheme.cyan)
            }
        }
        .padding(14)
        .frame(maxWidth: .infinity, alignment: .leading)
        .obsidianCard(background: TerminalTheme.surface, cornerRadius: 12, borderColor: TerminalTheme.border)
    }

    private var sshKeysSection: some View {
        VStack(alignment: .leading, spacing: 10) {
            TerminalTheme.obsidianSectionHeader(L10n.tr("settings_keys_title"))
            if keyInfos.isEmpty {
                Text(L10n.tr("ssh_keys_empty"))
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
                                    Text(L10n.tr("ssh_key_pub_badge"))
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
                    .padding(10)
                    .background(RoundedRectangle(cornerRadius: 8, style: .continuous).fill(TerminalTheme.canvas))
                    .overlay(RoundedRectangle(cornerRadius: 8, style: .continuous).strokeBorder(TerminalTheme.border, lineWidth: 1))
                }
            }

            HStack(spacing: 10) {
                Button {
                    showDocumentPicker = true
                } label: {
                    Label(L10n.tr("ssh_key_import_file"), systemImage: "square.and.arrow.down")
                        .font(.caption.weight(.semibold))
                        .foregroundStyle(TerminalTheme.cyan)
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 8)
                        .background(RoundedRectangle(cornerRadius: 8, style: .continuous).fill(TerminalTheme.canvas))
                        .overlay(RoundedRectangle(cornerRadius: 8, style: .continuous).strokeBorder(TerminalTheme.border, lineWidth: 1))
                }
                .buttonStyle(.plain)

                Button {
                    editingKeyName = ""
                    editingKeyContent = ""
                    showPasteKeySheet = true
                } label: {
                    Label(L10n.tr("ssh_key_paste"), systemImage: "doc.on.clipboard")
                        .font(.caption.weight(.semibold))
                        .foregroundStyle(TerminalTheme.cyan)
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 8)
                        .background(RoundedRectangle(cornerRadius: 8, style: .continuous).fill(TerminalTheme.canvas))
                        .overlay(RoundedRectangle(cornerRadius: 8, style: .continuous).strokeBorder(TerminalTheme.border, lineWidth: 1))
                }
                .buttonStyle(.plain)
            }

            if let keyErrorText {
                Text(keyErrorText)
                    .font(.caption)
                    .foregroundStyle(TerminalTheme.crimson)
            }

            TerminalTheme.hairlineDivider

            HStack {
                Text(L10n.tr("ssh_known_hosts_label"))
                    .font(.subheadline)
                    .foregroundStyle(TerminalTheme.inkPrimary)
                Spacer()
                Text(L10n.tr("ssh_known_hosts_count", knownHostsCount))
                    .font(.caption.monospaced())
                    .foregroundStyle(TerminalTheme.inkMuted)
                Button(L10n.tr("ssh_known_hosts_clear")) {
                    showClearKnownHostsConfirm = true
                }
                .font(.caption.weight(.semibold))
                .foregroundStyle(knownHostsCount > 0 ? TerminalTheme.crimson : TerminalTheme.inkMuted)
                .disabled(knownHostsCount == 0)
                .buttonStyle(.plain)
                .padding(.leading, 8)
            }
        }
        .padding(14)
        .frame(maxWidth: .infinity, alignment: .leading)
        .obsidianCard(background: TerminalTheme.surface, cornerRadius: 12, borderColor: TerminalTheme.border)
    }

    private var proxiesSection: some View {
        VStack(alignment: .leading, spacing: 10) {
            TerminalTheme.obsidianSectionHeader(L10n.tr("settings_proxies_section"))
            HStack {
                VStack(alignment: .leading, spacing: 2) {
                    Text(L10n.tr("proxy_manage_title"))
                        .font(.subheadline)
                        .foregroundStyle(TerminalTheme.inkPrimary)
                    Text(
                        proxyStore.proxies.isEmpty
                            ? L10n.tr("settings_proxies_summary_empty")
                            : L10n.tr("settings_proxies_summary_count", proxyStore.proxies.count)
                    )
                    .font(.caption)
                    .foregroundStyle(TerminalTheme.inkMuted)
                }
                Spacer()
                Button(L10n.tr("proxy_manage_action")) {
                    showProxyManageSheet = true
                }
                .font(.caption.weight(.semibold))
                .foregroundStyle(TerminalTheme.cyan)
                .padding(.horizontal, 12)
                .padding(.vertical, 6)
                .background(RoundedRectangle(cornerRadius: 8, style: .continuous).fill(TerminalTheme.canvas))
                .overlay(RoundedRectangle(cornerRadius: 8, style: .continuous).strokeBorder(TerminalTheme.border, lineWidth: 1))
                .buttonStyle(.plain)
            }
        }
        .padding(14)
        .frame(maxWidth: .infinity, alignment: .leading)
        .obsidianCard(background: TerminalTheme.surface, cornerRadius: 12, borderColor: TerminalTheme.border)
    }

    private var updatesSection: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack {
                TerminalTheme.obsidianSectionHeader(L10n.tr("settings_updates_title"))
                Spacer()
                Text("v\(appVersion)")
                    .font(.caption.monospaced())
                    .foregroundStyle(TerminalTheme.inkMuted)
            }

            if !updater.statusText.isEmpty {
                Text(updater.statusText)
                    .font(.caption)
                    .foregroundStyle(TerminalTheme.inkMuted)
            }

            if let plan = updater.updatePlan {
                Text(plan.latestRelease.tagName)
                    .font(.caption2.monospaced().weight(.bold))
                    .foregroundStyle(TerminalTheme.inkOnAccent)
                    .padding(.horizontal, 8)
                    .padding(.vertical, 3)
                    .background(Capsule().fill(TerminalTheme.cyan))
            }

            Button {
                updater.checkForUpdates(manual: true)
            } label: {
                HStack(spacing: 8) {
                    if updater.isChecking {
                        ProgressView().tint(TerminalTheme.cyan)
                    } else {
                        Image(systemName: "arrow.triangle.2.circlepath")
                    }
                    Text(L10n.tr("update_checking"))
                        .font(.subheadline.weight(.semibold))
                }
                .foregroundStyle(TerminalTheme.cyan)
                .frame(maxWidth: .infinity)
                .padding(.vertical, 9)
                .background(RoundedRectangle(cornerRadius: 8, style: .continuous).fill(TerminalTheme.canvas))
                .overlay(RoundedRectangle(cornerRadius: 8, style: .continuous).strokeBorder(TerminalTheme.cyan.opacity(0.6), lineWidth: 1))
            }
            .buttonStyle(.plain)

            if updater.verifiedLocalIpaURL != nil {
                Button {
                    updater.showUpdateSheet = true
                } label: {
                    Label(L10n.tr("updater_share_ipa"), systemImage: "square.and.arrow.up")
                        .font(.subheadline.weight(.medium))
                        .foregroundStyle(TerminalTheme.emerald)
                }
                .buttonStyle(.plain)
            }

            if updater.canOpenSideStore || updater.canOpenAltStore {
                Button {
                    updater.addSource(scheme: updater.canOpenSideStore ? "sidestore" : "altstore")
                } label: {
                    Label(L10n.tr("updater_add_source"), systemImage: "plus.app")
                        .font(.subheadline.weight(.medium))
                        .foregroundStyle(TerminalTheme.cyan)
                }
                .buttonStyle(.plain)
            }
        }
        .padding(14)
        .frame(maxWidth: .infinity, alignment: .leading)
        .obsidianCard(background: TerminalTheme.surface, cornerRadius: 12, borderColor: TerminalTheme.border)
    }

    private var developerSection: some View {
        VStack(alignment: .leading, spacing: 8) {
            TerminalTheme.obsidianSectionHeader(L10n.tr("settings_developer_title"))
            Text(SharedAppConfig.developer)
                .font(.subheadline.weight(.bold))
                .foregroundStyle(TerminalTheme.inkPrimary)
            Text(verbatim: SharedAppConfig.githubRepoURL)
                .font(.caption.monospaced())
                .foregroundStyle(TerminalTheme.inkMuted)
            Text(L10n.tr("settings_developer_description"))
                .font(.caption.weight(.semibold))
                .foregroundStyle(TerminalTheme.inkPrimary)
                .padding(.top, 2)
            Text(L10n.tr("settings_developer_description"))
                .font(.caption2)
                .foregroundStyle(TerminalTheme.inkMuted)

            if let repoURL = URL(string: SharedAppConfig.githubRepoURL) {
                Link(destination: repoURL) {
                    HStack {
                        Spacer()
                        Text(L10n.tr("settings_project_url"))
                            .font(.subheadline.weight(.bold))
                            .foregroundStyle(TerminalTheme.inkOnAccent)
                        Image(systemName: "arrow.up.right.square")
                            .font(.caption.weight(.bold))
                            .foregroundStyle(TerminalTheme.inkOnAccent)
                        Spacer()
                    }
                    .padding(.vertical, 10)
                    .background(RoundedRectangle(cornerRadius: 8, style: .continuous).fill(TerminalTheme.cyan))
                }
                .padding(.top, 4)
            }
        }
        .padding(14)
        .frame(maxWidth: .infinity, alignment: .leading)
        .obsidianCard(background: TerminalTheme.surface, cornerRadius: 12, borderColor: TerminalTheme.border)
    }

    private func refreshKeyState() {
        keyInfos = SshKeyStore.listKeyInfos()
        knownHostsCount = SshKeyStore.knownHostsCount()
    }
}
