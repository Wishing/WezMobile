import SwiftUI

struct ConnectionSheet: View {
    @ObservedObject var profileStore: ProfileStore
    @ObservedObject var proxyStore: ProxyStore
    let onConnect: (ConnectionProfile) -> Void
    @Environment(\.dismiss) private var dismiss

    @State private var editingId: String = ""
    @State private var name: String = ""
    @State private var host: String = ""
    @State private var user: String = ""
    @State private var portText: String = "22"
    @State private var useMux: Bool = true
    @State private var remoteWeztermPath: String = "wezterm"
    @State private var identityKeyName: String = ""
    @State private var proxyId: String = ""
    @State private var jumpProfileIds: [String] = []

    @State private var keyNames: [String] = []
    @State private var errorText: String?
    @State private var showProxySheet: Bool = false
    @State private var showPasteKeySheet: Bool = false
    @State private var showDocumentPicker: Bool = false
    @State private var hudMessage: String?
    @State private var hudVisible: Bool = false
    @State private var hudTask: Task<Void, Never>?

    var body: some View {
        ZStack {
        NavigationStack {
            ScrollViewReader { scrollProxy in
            Form {
                savedProfilesSection
                endpointSection
                muxSection
                identitySection
                routeSection(scrollProxy: scrollProxy)

                if let errorText {
                    Section {
                        Text(errorText)
                            .font(.caption)
                            .foregroundStyle(TerminalTheme.crimson)
                    }
                }

                Section {
                    Button {
                        saveAndConnect()
                    } label: {
                        HStack {
                            Spacer()
                            Label(L10n.tr("connection.save_connect"), systemImage: "bolt.horizontal.fill")
                                .font(.subheadline.weight(.semibold))
                                .foregroundStyle(TerminalTheme.inkOnAccent)
                            Spacer()
                        }
                        .padding(.vertical, 6)
                        .background(RoundedRectangle(cornerRadius: 8).fill(TerminalTheme.cyan))
                    }
                    .listRowBackground(Color.clear)

                    HStack {
                        Button(L10n.tr("connection.save_profile")) {
                            if let saved = saveCurrentProfile() {
                                showHud(L10n.tr("connection.profile_saved", saved.displayName))
                            }
                        }
                        .foregroundStyle(TerminalTheme.cyan)
                        .buttonStyle(.borderless)

                        Spacer()

                        if !editingId.isEmpty && profileStore.profiles.contains(where: { $0.id == editingId }) {
                            Button(L10n.tr("connection.delete_profile"), role: .destructive) {
                                let deletedName = profileStore.profiles.first(where: { $0.id == editingId })?.displayName ?? name
                                profileStore.delete(id: editingId)
                                if let next = profileStore.selectedProfile {
                                    load(next)
                                } else {
                                    startNewProfile()
                                }
                                showHud(L10n.tr("connection.profile_deleted", deletedName))
                            }
                            .buttonStyle(.borderless)
                        }
                    }
                }
            }
            }
            .scrollContentBackground(.hidden)
            .background(TerminalTheme.canvas)
            .navigationTitle(L10n.tr("connection.sheet_title"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(L10n.tr("common.close")) { dismiss() }
                        .foregroundStyle(TerminalTheme.inkMuted)
                }
            }
            .onAppear {
                refreshKeys()
                if let selected = profileStore.selectedProfile {
                    load(selected)
                } else {
                    startNewProfile()
                }
            }
            .sheet(isPresented: $showProxySheet) {
                ProxyManageSheet(proxyStore: proxyStore, profileStore: profileStore)
            }
            .sheet(isPresented: $showPasteKeySheet) {
                PasteKeySheet { savedName in
                    refreshKeys()
                    identityKeyName = savedName
                }
            }
            .sheet(isPresented: $showDocumentPicker) {
                DocumentPickerView { url in
                    do {
                        let savedName = try SshKeyStore.importKey(from: url)
                        refreshKeys()
                        identityKeyName = savedName
                        errorText = nil
                    } catch {
                        errorText = L10n.tr("connection.import_failed", error.localizedDescription)
                    }
                }
            }
        }
        if let hudMessage {
            HStack(spacing: 8) {
                Image(systemName: "checkmark")
                    .font(.subheadline.weight(.bold))
                    .foregroundStyle(TerminalTheme.emerald)
                Text(hudMessage)
                    .font(.subheadline.weight(.semibold))
                    .foregroundStyle(TerminalTheme.inkPrimary)
                    .lineLimit(2)
            }
            .padding(.horizontal, 16)
            .padding(.vertical, 10)
            .background(
                RoundedRectangle(cornerRadius: 12)
                    .fill(TerminalTheme.barPrimary.opacity(0.95))
            )
            .overlay(
                RoundedRectangle(cornerRadius: 12)
                    .stroke(TerminalTheme.emerald, lineWidth: 1)
            )
            .shadow(color: .black.opacity(0.45), radius: 10, y: 4)
            .padding(.horizontal, 24)
            .allowsHitTesting(false)
            .opacity(hudVisible ? 1 : 0)
            .scaleEffect(hudVisible ? 1 : 0.92)
        }
        }
        .preferredColorScheme(.dark)
    }

    private var savedProfilesSection: some View {
        Section(L10n.tr("connection.section.profiles")) {
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 8) {
                    ForEach(profileStore.profiles) { profile in
                        let isSelected = profile.id == editingId
                        Button {
                            profileStore.selectProfile(profile.id)
                            load(profile)
                        } label: {
                            Text(profile.displayName)
                                .font(.caption.weight(.semibold))
                                .foregroundStyle(isSelected ? TerminalTheme.inkOnAccent : TerminalTheme.inkPrimary)
                                .padding(.horizontal, 10)
                                .padding(.vertical, 6)
                                .background(
                                    Capsule().fill(isSelected ? TerminalTheme.cyan : TerminalTheme.barSecondary)
                                )
                        }
                        .buttonStyle(.plain)
                    }

                    Button {
                        startNewProfile()
                    } label: {
                        Label(L10n.tr("connection.new"), systemImage: "plus")
                            .font(.caption.weight(.semibold))
                            .foregroundStyle(TerminalTheme.cyan)
                            .padding(.horizontal, 10)
                            .padding(.vertical, 6)
                            .background(Capsule().stroke(TerminalTheme.cyan, lineWidth: 1))
                    }
                    .buttonStyle(.plain)
                }
                .padding(.vertical, 2)
            }
        }
    }

    private var endpointSection: some View {
        Section(L10n.tr("connection.section.server")) {
            TextField(L10n.tr("connection.profile_name"), text: $name)
                .autocorrectionDisabled()
            TextField(L10n.tr("connection.host"), text: $host)
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
                .font(.system(.body, design: .monospaced))
            TextField(L10n.tr("connection.username"), text: $user)
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
                .font(.system(.body, design: .monospaced))
            TextField(L10n.tr("connection.port"), text: $portText)
                .keyboardType(.numberPad)
                .font(.system(.body, design: .monospaced))
        }
    }

    private var muxSection: some View {
        Section {
            Toggle(L10n.tr("connection.use_mux"), isOn: $useMux)
                .tint(TerminalTheme.cyan)
            if useMux {
                TextField(L10n.tr("connection.remote_wezterm_path"), text: $remoteWeztermPath)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                    .font(.system(.body, design: .monospaced))
            }
        } header: {
            Text(L10n.tr("connection.section.session_mode"))
        } footer: {
            if useMux {
                Text(L10n.tr("connection.remote_path_hint"))
            }
        }
    }

    private var identitySection: some View {
        Section(L10n.tr("connection.section.identity")) {
            Picker(L10n.tr("connection.private_key"), selection: $identityKeyName) {
                Text(L10n.tr("connection.key_none")).tag("")
                ForEach(keyNames, id: \.self) { key in
                    Text(key).tag(key)
                }
            }
            .pickerStyle(.navigationLink)

            HStack(spacing: 12) {
                Button {
                    showDocumentPicker = true
                } label: {
                    Label(L10n.tr("connection.import_short"), systemImage: "doc.badge.plus")
                        .font(.caption.weight(.semibold))
                        .foregroundStyle(TerminalTheme.cyan)
                }
                .buttonStyle(.plain)

                Spacer()

                Button {
                    showPasteKeySheet = true
                } label: {
                    Label(L10n.tr("connection.paste_short"), systemImage: "doc.on.clipboard")
                        .font(.caption.weight(.semibold))
                        .foregroundStyle(TerminalTheme.cyan)
                }
                .buttonStyle(.plain)
            }
        }
    }

    private func routeSection(scrollProxy: ScrollViewProxy) -> some View {
        Section {
            Picker(L10n.tr("connection.proxy"), selection: $proxyId) {
                Text(L10n.tr("connection.proxy_direct")).tag("")
                ForEach(proxyStore.proxies) { proxy in
                    Text(proxy.displayName).tag(proxy.id)
                }
            }
            .pickerStyle(.navigationLink)

            if !jumpProfileIds.isEmpty {
                ForEach(Array(jumpProfileIds.enumerated()), id: \.offset) { index, jumpId in
                    HStack {
                        Text("\(index + 1).")
                            .font(.caption.monospaced())
                            .foregroundStyle(TerminalTheme.inkMuted)
                        Text(profileStore.profiles.first(where: { $0.id == jumpId })?.displayName ?? jumpId)
                            .font(.subheadline)
                            .foregroundStyle(TerminalTheme.inkPrimary)
                        Spacer()
                        Button {
                            jumpProfileIds.remove(at: index)
                        } label: {
                            Image(systemName: "minus.circle.fill")
                                .foregroundStyle(TerminalTheme.crimson)
                        }
                        .buttonStyle(.plain)
                    }
                }
            }

            let candidates = profileStore.profiles.filter { candidate in
                candidate.id != editingId &&
                !jumpProfileIds.contains(candidate.id) &&
                TransportResolver.canAddAsJump(
                    targetId: editingId.isEmpty ? "__new__" : editingId,
                    candidateJumpId: candidate.id,
                    currentJumpIds: jumpProfileIds,
                    profiles: profileStore.profiles
                )
            }

            if !candidates.isEmpty && jumpProfileIds.count < TransportResolver.maxJumpHops {
                Menu {
                    ForEach(candidates) { candidate in
                        Button(candidate.displayName) {
                            withAnimation {
                                jumpProfileIds.append(candidate.id)
                            }
                            DispatchQueue.main.asyncAfter(deadline: .now() + 0.05) {
                                withAnimation {
                                    scrollProxy.scrollTo("route_section_bottom", anchor: .bottom)
                                }
                            }
                        }
                    }
                } label: {
                    Label(L10n.tr("connection.add_jump_host"), systemImage: "plus.circle")
                        .font(.subheadline)
                        .foregroundStyle(TerminalTheme.cyan)
                }
                .id("route_section_bottom")
            }
        } header: {
            HStack {
                Text(L10n.tr("connection.section.route"))
                Spacer()
                Button(L10n.tr("connection.manage")) {
                    showProxySheet = true
                }
                .font(.caption.weight(.semibold))
                .foregroundStyle(TerminalTheme.cyan)
                .textCase(nil)
            }
        }
    }

    private func refreshKeys() {
        keyNames = SshKeyStore.listKeyNames()
        if !identityKeyName.isEmpty && !keyNames.contains(identityKeyName) {
            identityKeyName = ""
        }
    }

    private func startNewProfile() {
        editingId = UUID().uuidString
        name = ""
        host = ""
        user = ""
        portText = "22"
        useMux = true
        remoteWeztermPath = "wezterm"
        identityKeyName = ""
        proxyId = ""
        jumpProfileIds = []
        errorText = nil
    }

    private func load(_ profile: ConnectionProfile) {
        editingId = profile.id
        name = profile.name
        host = profile.host
        user = profile.user
        portText = String(profile.port)
        useMux = profile.useMux
        remoteWeztermPath = profile.remoteWeztermPath.isEmpty ? "wezterm" : profile.remoteWeztermPath
        identityKeyName = profile.identityKeyName
        proxyId = profile.proxyId
        jumpProfileIds = profile.jumpProfileIds
        errorText = nil
    }

    private func buildCandidate() -> ConnectionProfile? {
        let port = Int(portText.trimmingCharacters(in: .whitespaces)) ?? 0
        let candidate = ConnectionProfile(
            id: editingId.isEmpty ? UUID().uuidString : editingId,
            name: name,
            host: host,
            user: user,
            port: port,
            remoteWeztermPath: remoteWeztermPath,
            identityKeyName: identityKeyName,
            useMux: useMux,
            proxyId: proxyId,
            jumpProfileIds: jumpProfileIds
        )
        if let validationError = candidate.validate() {
            errorText = validationError
            return nil
        }
        errorText = nil
        return candidate
    }

    private func saveCurrentProfile() -> ConnectionProfile? {
        guard let candidate = buildCandidate() else { return nil }
        let saved = profileStore.upsert(candidate)
        editingId = saved.id
        return saved
    }

    private func showHud(_ message: String) {
        hudTask?.cancel()
        UINotificationFeedbackGenerator().notificationOccurred(.success)
        hudVisible = false
        hudMessage = message
        hudTask = Task { @MainActor in
            await Task.yield()
            withAnimation(.spring(response: 0.22, dampingFraction: 0.85)) {
                hudVisible = true
            }
            try? await Task.sleep(nanoseconds: 1_250_000_000)
            guard !Task.isCancelled else { return }
            withAnimation(.easeOut(duration: 0.28)) {
                hudVisible = false
            }
            try? await Task.sleep(nanoseconds: 300_000_000)
            guard !Task.isCancelled else { return }
            hudMessage = nil
        }
    }

    private func saveAndConnect() {
        guard let saved = saveCurrentProfile() else { return }
        dismiss()
        onConnect(saved)
    }
}
