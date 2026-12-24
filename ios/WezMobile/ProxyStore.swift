import Foundation

enum ProxyKind: String, Codable, CaseIterable, Identifiable {
    case socks5 = "socks5"
    case httpConnect = "http_connect"

    var id: String { rawValue }

    var displayName: String {
        switch self {
        case .socks5: return "SOCKS5"
        case .httpConnect: return "HTTP CONNECT"
        }
    }
}

struct ProxyProfile: Identifiable, Codable, Equatable {
    var id: String
    var name: String
    var kind: ProxyKind = .socks5
    var host: String
    var port: Int = 1080
    var username: String = ""
    var password: String = ""

    var displayName: String {
        let trimmed = name.trimmingCharacters(in: .whitespacesAndNewlines)
        if !trimmed.isEmpty { return trimmed }
        return "\(kind.displayName) \(host):\(port)"
    }

    var shortEndpoint: String {
        "\(kind.displayName) · \(host):\(port)"
    }

    func validate() -> String? {
        if host.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            return L10n.trSync("proxy_error_host_required")
        }
        if !(1...65535).contains(port) {
            return L10n.trSync("ssh_invalid_port")
        }
        return nil
    }
}

@MainActor
final class ProxyStore: ObservableObject {
    static let proxiesKey = "proxy_profiles_json"

    @Published private(set) var proxies: [ProxyProfile] = []

    private let defaults: UserDefaults

    init(defaults: UserDefaults = .standard) {
        self.defaults = defaults
        load()
    }

    func load() {
        if let json = defaults.string(forKey: Self.proxiesKey),
           let data = json.data(using: .utf8),
           let decoded = try? JSONDecoder().decode([ProxyProfile].self, from: data) {
            proxies = decoded
        } else {
            proxies = []
        }
    }

    @discardableResult
    func upsert(_ proxy: ProxyProfile) -> ProxyProfile {
        var clean = proxy
        if clean.id.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            clean.id = UUID().uuidString
        }
        clean.name = clean.name.trimmingCharacters(in: .whitespacesAndNewlines)
        clean.host = clean.host.trimmingCharacters(in: .whitespacesAndNewlines)
        clean.username = clean.username.trimmingCharacters(in: .whitespacesAndNewlines)

        if let index = proxies.firstIndex(where: { $0.id == clean.id }) {
            proxies[index] = clean
        } else {
            proxies.append(clean)
        }
        save()
        return clean
    }

    func delete(id: String) {
        proxies.removeAll { $0.id == id }
        save()
    }

    private func save() {
        if let data = try? JSONEncoder().encode(proxies),
           let json = String(data: data, encoding: .utf8) {
            defaults.set(json, forKey: Self.proxiesKey)
        }
    }
}
