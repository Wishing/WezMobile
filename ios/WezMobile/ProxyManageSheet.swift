import SwiftUI

struct ProxyManageSheet: View {
    @ObservedObject var proxyStore: ProxyStore
    @ObservedObject var profileStore: ProfileStore
    @Environment(\.dismiss) private var dismiss

    @State private var editingProxy: ProxyProfile?
    @State private var name: String = ""
    @State private var kind: ProxyKind = .socks5
    @State private var host: String = ""
    @State private var portText: String = "1080"
    @State private var username: String = ""
    @State private var password: String = ""
    @State private var errorText: String?

    var body: some View {
        NavigationStack {
            List {
                Section(L10n.tr("proxy_manage_title")) {
                    if proxyStore.proxies.isEmpty {
                        Text(L10n.tr("proxy_empty_list"))
                            .font(.subheadline)
                            .foregroundStyle(TerminalTheme.inkMuted)
                    } else {
                        ForEach(proxyStore.proxies) { proxy in
                            HStack {
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(proxy.displayName)
                                        .font(.subheadline.weight(.semibold))
                                        .foregroundStyle(TerminalTheme.inkPrimary)
                                    Text(proxy.shortEndpoint)
                                        .font(.caption.monospaced())
                                        .foregroundStyle(TerminalTheme.inkMuted)
                                }
                                Spacer()
                                Button(L10n.tr("proxy_edit_action")) {
                                    loadIntoEditor(proxy)
                                }
                                .font(.caption.weight(.semibold))
                                .foregroundStyle(TerminalTheme.cyan)
                                .buttonStyle(.plain)
                            }
                            .swipeActions(edge: .trailing) {
                                Button(role: .destructive) {
                                    proxyStore.delete(id: proxy.id)
                                    profileStore.clearProxyReferences(proxyId: proxy.id)
                                    if editingProxy?.id == proxy.id {
                                        resetEditor()
                                    }
                                } label: {
                                    Label(L10n.tr("ssh_key_delete_action"), systemImage: "trash")
                                }
                            }
                        }
                    }
                }

                Section(editingProxy == nil ? L10n.tr("proxy_new_title") : L10n.tr("proxy_edit_title")) {
                    TextField(L10n.tr("proxy_name_label"), text: $name)
                        .autocorrectionDisabled()
                    Picker(L10n.tr("proxy_protocol_label"), selection: $kind) {
                        ForEach(ProxyKind.allCases) { item in
                            Text(item.displayName).tag(item)
                        }
                    }
                    TextField(L10n.tr("proxy_host_label"), text: $host)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                        .font(.system(.body, design: .monospaced))
                    TextField(L10n.tr("proxy_port_label"), text: $portText)
                        .keyboardType(.numberPad)
                        .font(.system(.body, design: .monospaced))
                    TextField(L10n.tr("proxy_username_label"), text: $username)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                    SecureField(L10n.tr("proxy_password_label"), text: $password)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()

                    if let errorText {
                        Text(errorText)
                            .font(.caption)
                            .foregroundStyle(TerminalTheme.crimson)
                    }

                    HStack {
                        Button(editingProxy == nil ? L10n.tr("proxy_add_action") : L10n.tr("selection_save")) {
                            saveProxy()
                        }
                        .fontWeight(.semibold)
                        .foregroundStyle(TerminalTheme.cyan)

                        if editingProxy != nil {
                            Spacer()
                            Button(L10n.tr("selection_cancel")) {
                                resetEditor()
                            }
                            .foregroundStyle(TerminalTheme.inkMuted)
                        }
                    }
                }
            }
            .scrollContentBackground(.hidden)
            .background(TerminalTheme.canvas)
            .navigationTitle(L10n.tr("proxy_manage_title"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button(L10n.tr("selection_save")) { dismiss() }
                        .foregroundStyle(TerminalTheme.cyan)
                }
            }
        }
        .preferredColorScheme(.dark)
    }

    private func loadIntoEditor(_ proxy: ProxyProfile) {
        editingProxy = proxy
        name = proxy.name
        kind = proxy.kind
        host = proxy.host
        portText = String(proxy.port)
        username = proxy.username
        password = proxy.password
        errorText = nil
    }

    private func resetEditor() {
        editingProxy = nil
        name = ""
        kind = .socks5
        host = ""
        portText = kind == .socks5 ? "1080" : "8080"
        username = ""
        password = ""
        errorText = nil
    }

    private func saveProxy() {
        let port = Int(portText.trimmingCharacters(in: .whitespaces)) ?? 0
        let candidate = ProxyProfile(
            id: editingProxy?.id ?? UUID().uuidString,
            name: name,
            kind: kind,
            host: host,
            port: port,
            username: username,
            password: password
        )
        if let validationError = candidate.validate() {
            errorText = validationError
            return
        }
        proxyStore.upsert(candidate)
        resetEditor()
    }
}
