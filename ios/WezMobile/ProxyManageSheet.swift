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
                Section(L10n.tr("proxy.saved_section")) {
                    if proxyStore.proxies.isEmpty {
                        Text(L10n.tr("proxy.empty"))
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
                                Button(L10n.tr("proxy.edit")) {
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
                                    Label(L10n.tr("common.delete"), systemImage: "trash")
                                }
                            }
                        }
                    }
                }

                Section(editingProxy == nil ? L10n.tr("proxy.new_section") : L10n.tr("proxy.edit_section")) {
                    TextField(L10n.tr("proxy.name_placeholder"), text: $name)
                        .autocorrectionDisabled()
                    Picker(L10n.tr("proxy.protocol"), selection: $kind) {
                        ForEach(ProxyKind.allCases) { item in
                            Text(item.displayName).tag(item)
                        }
                    }
                    TextField(L10n.tr("proxy.host_placeholder"), text: $host)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                        .font(.system(.body, design: .monospaced))
                    TextField(L10n.tr("proxy.port_placeholder"), text: $portText)
                        .keyboardType(.numberPad)
                        .font(.system(.body, design: .monospaced))
                    TextField(L10n.tr("proxy.username_placeholder"), text: $username)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                    SecureField(L10n.tr("proxy.password_placeholder"), text: $password)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()

                    if let errorText {
                        Text(errorText)
                            .font(.caption)
                            .foregroundStyle(TerminalTheme.crimson)
                    }

                    HStack {
                        Button(editingProxy == nil ? L10n.tr("proxy.add") : L10n.tr("proxy.save")) {
                            saveProxy()
                        }
                        .fontWeight(.semibold)
                        .foregroundStyle(TerminalTheme.cyan)

                        if editingProxy != nil {
                            Spacer()
                            Button(L10n.tr("proxy.cancel_edit")) {
                                resetEditor()
                            }
                            .foregroundStyle(TerminalTheme.inkMuted)
                        }
                    }
                }
            }
            .scrollContentBackground(.hidden)
            .background(TerminalTheme.canvas)
            .navigationTitle(L10n.tr("proxy.title"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button(L10n.tr("common.done")) { dismiss() }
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
