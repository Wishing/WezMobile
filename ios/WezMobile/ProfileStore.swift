import Foundation

struct ConnectionProfile: Identifiable, Codable, Equatable {
    var id: String
    var name: String
    var host: String
    var user: String
    var port: Int = 22
    var remoteWeztermPath: String = "wezterm"
    var identityKeyName: String = ""
    var useMux: Bool = true
    var proxyId: String = ""
    var jumpProfileIds: [String] = []

    var displayName: String {
        let trimmed = name.trimmingCharacters(in: .whitespacesAndNewlines)
        if !trimmed.isEmpty { return trimmed }
        return "\(user)@\(host):\(port)"
    }

    var shortEndpoint: String {
        "\(user)@\(host):\(port)"
    }

    func validate() -> String? {
        if host.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            return L10n.trSync("profile_error_host_required")
        }
        if user.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            return L10n.trSync("profile_error_user_required")
        }
        if !(1...65535).contains(port) {
            return L10n.trSync("ssh_invalid_port")
        }
        return nil
    }
}

@MainActor
final class ProfileStore: ObservableObject {
    static let profilesKey = "connection_profiles_json"
    static let selectedProfileKey = "selected_profile_id"

    @Published private(set) var profiles: [ConnectionProfile] = []
    @Published var selectedProfileId: String = ""

    private let defaults: UserDefaults

    init(defaults: UserDefaults = .standard) {
        self.defaults = defaults
        load()
    }

    var selectedProfile: ConnectionProfile? {
        if let match = profiles.first(where: { $0.id == selectedProfileId }) {
            return match
        }
        return profiles.first
    }

    func load() {
        if let json = defaults.string(forKey: Self.profilesKey),
           let data = json.data(using: .utf8),
           let decoded = try? JSONDecoder().decode([ConnectionProfile].self, from: data) {
            profiles = decoded
        } else {
            profiles = []
        }
        selectedProfileId = defaults.string(forKey: Self.selectedProfileKey) ?? ""
        if !profiles.contains(where: { $0.id == selectedProfileId }) {
            selectedProfileId = profiles.first?.id ?? ""
        }
    }

    @discardableResult
    func upsert(_ profile: ConnectionProfile) -> ConnectionProfile {
        var clean = profile
        if clean.id.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            clean.id = UUID().uuidString
        }
        clean.name = clean.name.trimmingCharacters(in: .whitespacesAndNewlines)
        clean.host = clean.host.trimmingCharacters(in: .whitespacesAndNewlines)
        clean.user = clean.user.trimmingCharacters(in: .whitespacesAndNewlines)
        clean.remoteWeztermPath = clean.remoteWeztermPath.trimmingCharacters(in: .whitespacesAndNewlines)
        if clean.remoteWeztermPath.isEmpty && clean.useMux {
            clean.remoteWeztermPath = "wezterm"
        }

        if let index = profiles.firstIndex(where: { $0.id == clean.id }) {
            profiles[index] = clean
        } else {
            profiles.append(clean)
        }
        selectProfile(clean.id)
        save()
        return clean
    }

    func delete(id: String) {
        profiles.removeAll { $0.id == id }
        // Scrub dangling jump references in remaining profiles
        for idx in profiles.indices {
            profiles[idx].jumpProfileIds.removeAll { $0 == id }
        }
        if selectedProfileId == id {
            selectedProfileId = profiles.first?.id ?? ""
        }
        save()
    }

    func clearProxyReferences(proxyId: String) {
        var changed = false
        for idx in profiles.indices where profiles[idx].proxyId == proxyId {
            profiles[idx].proxyId = ""
            changed = true
        }
        if changed {
            save()
        }
    }

    func selectProfile(_ id: String) {
        selectedProfileId = id
        defaults.set(id, forKey: Self.selectedProfileKey)
    }

    private func save() {
        if let data = try? JSONEncoder().encode(profiles),
           let json = String(data: data, encoding: .utf8) {
            defaults.set(json, forKey: Self.profilesKey)
        }
        defaults.set(selectedProfileId, forKey: Self.selectedProfileKey)
    }
}
