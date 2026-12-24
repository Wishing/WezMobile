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
    @State private var showPathHelpAlert: Bool = false
    @State private var hudMessage: String?
    @State private var hudVisible: Bool = false
    @State private var hudTask: Task<Void, Never>?

    var body: some View {
        ZStack {
        NavigationStack {
            VStack(spacing: 0) {
                TerminalTheme.hairlineDivider
                ScrollViewReader { scrollProxy in
                    ScrollView {
                        VStack(alignment: .leading, spacing: 12) {
                            profileSelectorRow
                            modeSegmentedRow
                            endpointFields
                            muxPathField
                            identitySection
                            routeSection(scrollProxy: scrollProxy)

                            if let errorText {
                                Text(errorText)
                                    .font(.caption)
                                    .foregroundStyle(TerminalTheme.crimson)
                                    .padding(12)
                                    .frame(maxWidth: .infinity, alignment: .leading)
                                    .obsidianCard(
                                        background: TerminalTheme.crimsonTint,
                                        cornerRadius: 10,
                                        borderColor: TerminalTheme.crimson.opacity(0.6)
                                    )
                            }
                        }
                        .padding(.horizontal, 14)
                        .padding(.vertical, 12)
                    }
                }

                TerminalTheme.hairlineDivider

                HStack(spacing: 10) {
                    Button {
                        if let saved = saveCurrentProfile() {
                            showHud(L10n.tr("profile_saved_toast", saved.displayName))
                        }
                    } label: {
                        Text(L10n.tr("ssh_key_save_action"))
                            .font(.subheadline.weight(.semibold))
                            .foregroundStyle(TerminalTheme.cyan)
                            .padding(.horizontal, 14)
                            .padding(.vertical, 9)
                            .background(
                                RoundedRectangle(cornerRadius: 8, style: .continuous)
                                    .fill(TerminalTheme.surface)
                            )
                            .overlay(
                                RoundedRectangle(cornerRadius: 8, style: .continuous)
                                    .strokeBorder(TerminalTheme.border, lineWidth: 1)
                            )
                    }
                    .buttonStyle(.plain)

                    Spacer()

                    Button(L10n.tr("selection_cancel")) {
                        dismiss()
                    }
                    .font(.subheadline.weight(.medium))
                    .foregroundStyle(TerminalTheme.inkMuted)
                    .padding(.horizontal, 10)
                    .padding(.vertical, 9)
                    .buttonStyle(.plain)

                    Button {
                        saveAndConnect()
                    } label: {
                        Text(L10n.tr("ssh_connect"))
                            .font(.subheadline.weight(.bold))
                            .foregroundStyle(TerminalTheme.inkOnAccent)
                            .padding(.horizontal, 16)
                            .padding(.vertical, 9)
                            .background(
                                RoundedRectangle(cornerRadius: 8, style: .continuous)
                                    .fill(TerminalTheme.cyan)
                            )
                    }
                    .buttonStyle(.plain)
                }
                .padding(.horizontal, 14)
                .padding(.vertical, 10)
                .background(TerminalTheme.barSecondary)
            }
            .background(TerminalTheme.canvas)
            .toolbarBackground(TerminalTheme.barSecondary, for: .navigationBar)
            .toolbarBackground(.visible, for: .navigationBar)
            .navigationTitle(L10n.tr("ssh_connect_title"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button(L10n.tr("update_later")) { dismiss() }
                        .foregroundStyle(TerminalTheme.cyan)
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
                        errorText = L10n.tr("ssh_key_import_failed_status", error.localizedDescription)
                    }
                }
            }
            .alert(L10n.tr("mux_remote_wezterm_path"), isPresented: $showPathHelpAlert) {
                Button(L10n.tr("gesture_guide_dismiss"), role: .cancel) {}
            } message: {
                Text(L10n.tr("mux_remote_wezterm_help_body"))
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
                    .fill(TerminalTheme.modal.opacity(0.95))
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

    private var canDeleteCurrentProfile: Bool {
        !editingId.isEmpty && profileStore.profiles.contains(where: { $0.id == editingId })
    }

    private var profileSelectorRow: some View {
        VStack(alignment: .leading, spacing: 5) {
            Text(L10n.tr("profile_name_label"))
                .font(.system(size: 11, weight: .semibold))
                .foregroundStyle(TerminalTheme.inkMuted)

            HStack(spacing: 8) {
                HStack(spacing: 6) {
                    TextField(L10n.tr("profile_name_label"), text: $name)
                        .autocorrectionDisabled()
                        .font(.subheadline)
                        .foregroundStyle(TerminalTheme.inkPrimary)

                    if !profileStore.profiles.isEmpty {
                        Menu {
                            ForEach(profileStore.profiles) { profile in
                                Button {
                                    profileStore.selectProfile(profile.id)
                                    load(profile)
                                } label: {
                                    if profile.id == editingId {
                                        Label(profile.displayName, systemImage: "checkmark")
                                    } else {
                                        Text(profile.displayName)
                                    }
                                }
                            }
                        } label: {
                            Image(systemName: "arrowtriangle.down.fill")
                                .font(.system(size: 9))
                                .foregroundStyle(TerminalTheme.inkMuted)
                                .frame(width: 24, height: 24)
                        }
                    }
                }
                .padding(.horizontal, 10)
                .frame(height: 38)
                .background(
                    RoundedRectangle(cornerRadius: 8, style: .continuous)
                        .fill(TerminalTheme.surface)
                )
                .overlay(
                    RoundedRectangle(cornerRadius: 8, style: .continuous)
                        .strokeBorder(TerminalTheme.border, lineWidth: 1)
                )

                Button {
                    startNewProfile()
                } label: {
                    Image(systemName: "plus")
                        .font(.system(size: 14, weight: .semibold))
                        .foregroundStyle(TerminalTheme.inkPrimary)
                        .frame(width: 38, height: 38)
                        .background(
                            RoundedRectangle(cornerRadius: 8, style: .continuous)
                                .fill(TerminalTheme.surface)
                        )
                        .overlay(
                            RoundedRectangle(cornerRadius: 8, style: .continuous)
                                .strokeBorder(TerminalTheme.border, lineWidth: 1)
                        )
                }
                .buttonStyle(.plain)
                .accessibilityLabel(L10n.tr("ssh_profile_new"))

                Button {
                    guard canDeleteCurrentProfile else { return }
                    let deletedName = profileStore.profiles.first(where: { $0.id == editingId })?.displayName ?? name
                    profileStore.delete(id: editingId)
                    if let next = profileStore.selectedProfile {
                        load(next)
                    } else {
                        startNewProfile()
                    }
                    showHud(L10n.tr("profile_deleted_toast", deletedName))
                } label: {
                    Image(systemName: "trash")
                        .font(.system(size: 14, weight: .semibold))
                        .foregroundStyle(canDeleteCurrentProfile ? TerminalTheme.crimson : TerminalTheme.inkMuted.opacity(0.4))
                        .frame(width: 38, height: 38)
                        .background(
                            RoundedRectangle(cornerRadius: 8, style: .continuous)
                                .fill(TerminalTheme.surface)
                        )
                        .overlay(
                            RoundedRectangle(cornerRadius: 8, style: .continuous)
                                .strokeBorder(TerminalTheme.border, lineWidth: 1)
                        )
                }
                .buttonStyle(.plain)
                .disabled(!canDeleteCurrentProfile)
                .accessibilityLabel(L10n.tr("ssh_key_delete_action"))
            }
        }
    }

    private var modeSegmentedRow: some View {
        HStack(spacing: 6) {
            modeSegmentButton(title: "MUX", isSelected: useMux) {
                useMux = true
            }
            modeSegmentButton(title: "SSH", isSelected: !useMux) {
                useMux = false
            }
        }
        .padding(4)
        .background(
            RoundedRectangle(cornerRadius: 9, style: .continuous)
                .fill(TerminalTheme.surface)
        )
        .overlay(
            RoundedRectangle(cornerRadius: 9, style: .continuous)
                .strokeBorder(TerminalTheme.border, lineWidth: 1)
        )
    }

    private func labeledField<Content: View>(_ label: String, @ViewBuilder content: () -> Content) -> some View {
        VStack(alignment: .leading, spacing: 5) {
            Text(label)
                .font(.system(size: 11, weight: .semibold))
                .foregroundStyle(TerminalTheme.inkMuted)
            content()
                .padding(.horizontal, 10)
                .padding(.vertical, 9)
                .background(
                    RoundedRectangle(cornerRadius: 8, style: .continuous)
                        .fill(TerminalTheme.surface)
                )
                .overlay(
                    RoundedRectangle(cornerRadius: 8, style: .continuous)
                        .strokeBorder(TerminalTheme.border, lineWidth: 1)
                )
        }
    }

    private var endpointFields: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(alignment: .top, spacing: 10) {
                labeledField(L10n.tr("ssh_host")) {
                    TextField(L10n.tr("ssh_host"), text: $host)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                        .font(.system(.body, design: .monospaced))
                }
                labeledField(L10n.tr("ssh_port")) {
                    TextField("22", text: $portText)
                        .keyboardType(.numberPad)
                        .font(.system(.body, design: .monospaced))
                }
                .frame(width: 84)
            }
            labeledField(L10n.tr("ssh_user")) {
                TextField(L10n.tr("ssh_user"), text: $user)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                    .font(.system(.body, design: .monospaced))
            }
        }
    }

    @ViewBuilder
    private var muxPathField: some View {
        if useMux {
            VStack(alignment: .leading, spacing: 5) {
                HStack(spacing: 6) {
                    Text(L10n.tr("mux_remote_wezterm_path"))
                        .font(.system(size: 11, weight: .semibold))
                        .foregroundStyle(TerminalTheme.inkMuted)
                    Button {
                        showPathHelpAlert = true
                    } label: {
                        Image(systemName: "questionmark.circle")
                            .font(.system(size: 13))
                            .foregroundStyle(TerminalTheme.cyan)
                    }
                    .buttonStyle(.plain)
                    Spacer()
                }
                TextField(L10n.tr("mux_remote_wezterm_path"), text: $remoteWeztermPath)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                    .font(.system(.body, design: .monospaced))
                    .padding(.horizontal, 10)
                    .padding(.vertical, 9)
                    .background(
                        RoundedRectangle(cornerRadius: 8, style: .continuous)
                            .fill(TerminalTheme.surface)
                    )
                    .overlay(
                        RoundedRectangle(cornerRadius: 8, style: .continuous)
                            .strokeBorder(TerminalTheme.border, lineWidth: 1)
                    )
            }
        }
    }

    private func modeSegmentButton(title: String, isSelected: Bool, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Text(title)
                .font(.system(size: 12, weight: .bold, design: .monospaced))
                .foregroundStyle(isSelected ? TerminalTheme.cyan : TerminalTheme.inkMuted)
                .frame(maxWidth: .infinity)
                .padding(.vertical, 7)
                .background(
                    RoundedRectangle(cornerRadius: 6, style: .continuous)
                        .fill(isSelected ? TerminalTheme.cyanTint : Color.clear)
                )
                .overlay(
                    RoundedRectangle(cornerRadius: 6, style: .continuous)
                        .strokeBorder(isSelected ? TerminalTheme.cyan : Color.clear, lineWidth: 1)
                )
        }
        .buttonStyle(.plain)
    }

    private var identitySection: some View {
        VStack(alignment: .leading, spacing: 10) {
            TerminalTheme.obsidianSectionHeader(L10n.tr("ssh_key_field_label"))
            HStack(spacing: 8) {
                Text(L10n.tr("ssh_key_field_label"))
                    .font(.subheadline)
                    .foregroundStyle(TerminalTheme.inkPrimary)
                    .layoutPriority(1)
                Spacer(minLength: 8)
                Menu {
                    Button(L10n.tr("ssh_key_none_password")) {
                        identityKeyName = ""
                    }
                    ForEach(keyNames, id: \.self) { key in
                        Button(key) {
                            identityKeyName = key
                        }
                    }
                } label: {
                    HStack(spacing: 4) {
                        Text(identityKeyName.isEmpty ? L10n.tr("ssh_key_none_password") : identityKeyName)
                            .font(.subheadline)
                            .foregroundStyle(TerminalTheme.cyan)
                            .lineLimit(1)
                            .truncationMode(.tail)
                        Image(systemName: "chevron.up.chevron.down")
                            .font(.caption2)
                            .foregroundStyle(TerminalTheme.inkMuted)
                    }
                }
            }
            .padding(.horizontal, 10)
            .padding(.vertical, 9)
            .background(RoundedRectangle(cornerRadius: 8, style: .continuous).fill(TerminalTheme.canvas))
            .overlay(RoundedRectangle(cornerRadius: 8, style: .continuous).strokeBorder(TerminalTheme.border, lineWidth: 1))

            HStack(spacing: 10) {
                Button {
                    showDocumentPicker = true
                } label: {
                    Label(L10n.tr("ssh_key_import_action"), systemImage: "doc.badge.plus")
                        .font(.caption.weight(.semibold))
                        .foregroundStyle(TerminalTheme.cyan)
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 8)
                        .background(RoundedRectangle(cornerRadius: 8, style: .continuous).fill(TerminalTheme.canvas))
                        .overlay(RoundedRectangle(cornerRadius: 8, style: .continuous).strokeBorder(TerminalTheme.border, lineWidth: 1))
                }
                .buttonStyle(.plain)

                Button {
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
        }
        .padding(14)
        .frame(maxWidth: .infinity, alignment: .leading)
        .obsidianCard(background: TerminalTheme.surface, cornerRadius: 12, borderColor: TerminalTheme.border)
    }

    private func routeSection(scrollProxy: ScrollViewProxy) -> some View {
        let activeProxy = proxyStore.proxies.first(where: { $0.id == proxyId })
        let proxyKindTag: String? = activeProxy.map { $0.kind == .socks5 ? "SOCKS5" : "HTTP" }
        let isDirect = activeProxy == nil && jumpProfileIds.isEmpty

        var badgeParts: [String] = []
        if let proxyKindTag {
            badgeParts.append(proxyKindTag)
        }
        if !jumpProfileIds.isEmpty {
            badgeParts.append(L10n.tr("route_badge_jump", jumpProfileIds.count))
        }
        let badgeText = isDirect ? L10n.tr("route_summary_direct") : badgeParts.joined(separator: " · ")

        var chainParts: [String] = [L10n.tr("route_preview_local")]
        if let proxyKindTag {
            chainParts.append("[\(proxyKindTag)]")
        }
        for jumpId in jumpProfileIds {
            chainParts.append(profileStore.profiles.first(where: { $0.id == jumpId })?.displayName ?? jumpId)
        }
        chainParts.append(L10n.tr("route_preview_target"))
        let chainPreview = chainParts.joined(separator: " → ")

        return VStack(alignment: .leading, spacing: 10) {
            HStack(spacing: 8) {
                TerminalTheme.obsidianSectionHeader(L10n.tr("route_section_title"))
                Spacer()
                Text(badgeText)
                    .font(.system(size: 10.5, weight: .bold, design: .monospaced))
                    .foregroundStyle(isDirect ? TerminalTheme.inkPrimary.opacity(0.85) : TerminalTheme.cyan)
                    .padding(.horizontal, 7)
                    .padding(.vertical, 2)
                    .background(
                        RoundedRectangle(cornerRadius: 4, style: .continuous)
                            .fill(isDirect ? TerminalTheme.canvas : TerminalTheme.activeFill)
                    )
                    .overlay(
                        RoundedRectangle(cornerRadius: 4, style: .continuous)
                            .strokeBorder(isDirect ? TerminalTheme.border : TerminalTheme.cyan, lineWidth: 1)
                    )
            }

            if !isDirect {
                Text(chainPreview)
                    .font(.system(size: 11, weight: .medium, design: .monospaced))
                    .foregroundStyle(TerminalTheme.cyan)
                    .lineLimit(2)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding(.horizontal, 10)
                    .padding(.vertical, 7)
                    .background(
                        RoundedRectangle(cornerRadius: 6, style: .continuous)
                            .fill(TerminalTheme.activeFill)
                    )
                    .overlay(
                        RoundedRectangle(cornerRadius: 6, style: .continuous)
                            .strokeBorder(TerminalTheme.border, lineWidth: 1)
                    )
            }

            VStack(alignment: .leading, spacing: 5) {
                HStack {
                    Text(L10n.tr("route_proxy_label"))
                        .font(.system(size: 11, weight: .semibold))
                        .foregroundStyle(TerminalTheme.inkMuted)
                    Spacer()
                    Button(L10n.tr("proxy_manage_action")) {
                        showProxySheet = true
                    }
                    .font(.system(size: 11, weight: .semibold))
                    .foregroundStyle(TerminalTheme.cyan)
                    .buttonStyle(.plain)
                }

                Menu {
                    Button(L10n.tr("route_summary_direct")) {
                        proxyId = ""
                    }
                    ForEach(proxyStore.proxies) { proxy in
                        let kind = proxy.kind == .socks5 ? "SOCKS5" : "HTTP"
                        Button("\(proxy.displayName) [\(kind)]") {
                            proxyId = proxy.id
                        }
                    }
                } label: {
                    HStack(spacing: 6) {
                        Text(
                            activeProxy.map { "\($0.displayName) [\($0.kind == .socks5 ? "SOCKS5" : "HTTP")]" }
                                ?? L10n.tr("route_summary_direct")
                        )
                        .font(.subheadline)
                        .foregroundStyle(TerminalTheme.inkPrimary)
                        .lineLimit(1)
                        .truncationMode(.tail)
                        Spacer()
                        Image(systemName: "arrowtriangle.down.fill")
                            .font(.system(size: 8))
                            .foregroundStyle(TerminalTheme.inkMuted)
                    }
                    .padding(.horizontal, 10)
                    .padding(.vertical, 9)
                    .background(RoundedRectangle(cornerRadius: 8, style: .continuous).fill(TerminalTheme.canvas))
                    .overlay(RoundedRectangle(cornerRadius: 8, style: .continuous).strokeBorder(TerminalTheme.border, lineWidth: 1))
                }
            }

            VStack(alignment: .leading, spacing: 6) {
                Text(L10n.tr("route_jump_label"))
                    .font(.system(size: 11, weight: .semibold))
                    .foregroundStyle(TerminalTheme.inkMuted)

                if jumpProfileIds.isEmpty {
                    Text(L10n.tr("route_jump_empty_hint"))
                        .font(.caption)
                        .foregroundStyle(TerminalTheme.inkMuted)
                        .padding(.vertical, 2)
                } else {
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
                        .padding(.horizontal, 10)
                        .padding(.vertical, 7)
                        .background(RoundedRectangle(cornerRadius: 8, style: .continuous).fill(TerminalTheme.canvas))
                        .overlay(RoundedRectangle(cornerRadius: 8, style: .continuous).strokeBorder(TerminalTheme.border, lineWidth: 1))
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
                    Label(L10n.tr("route_jump_add"), systemImage: "plus")
                        .font(.caption.weight(.semibold))
                        .foregroundStyle(TerminalTheme.inkPrimary)
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 9)
                        .background(RoundedRectangle(cornerRadius: 8, style: .continuous).fill(TerminalTheme.canvas))
                        .overlay(RoundedRectangle(cornerRadius: 8, style: .continuous).strokeBorder(TerminalTheme.border, lineWidth: 1))
                }
                .id("route_section_bottom")
            }
        }
        .padding(14)
        .frame(maxWidth: .infinity, alignment: .leading)
        .obsidianCard(background: TerminalTheme.surface, cornerRadius: 12, borderColor: TerminalTheme.border)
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
