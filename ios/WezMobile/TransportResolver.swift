import Foundation

/// Mirrors `TransportResolver.kt` 1:1.
/// Expands profile-referenced SSH jump chains, inherits the outermost hop's proxy
/// when the target has none, detects cycles, and serializes to Rust's
/// `TransportConfig` JSON schema.
enum TransportResolver {
    static let maxJumpHops = 5

    enum ResolveError: Equatable {
        case missingProxy(proxyId: String)
        case missingJumpProfile(profileId: String)
        case cycleDetected(profileName: String)
        case tooManyHops(max: Int, actual: Int)

        var localizedDescription: String {
            switch self {
            case .missingProxy(let id):
                return "Referenced proxy (\(id)) was not found."
            case .missingJumpProfile(let id):
                return "Referenced jump host (\(id)) was not found."
            case .cycleDetected(let name):
                return "Jump host cycle detected involving \"\(name)\"."
            case .tooManyHops(let max, let actual):
                return "Too many jump hops (\(actual)). Maximum allowed is \(max)."
            }
        }
    }

    enum ResolveResult {
        case ok(transportJson: String, resolvedProxy: ProxyProfile?, resolvedHops: [ConnectionProfile])
        case error(ResolveError)
    }

    static func resolve(
        target: ConnectionProfile,
        profiles: [ConnectionProfile],
        proxies: [ProxyProfile],
        resolveIdentityPath: (String) -> String
    ) -> ResolveResult {
        let profilesById = Dictionary(uniqueKeysWithValues: profiles.map { ($0.id, $0) })
        let proxiesById = Dictionary(uniqueKeysWithValues: proxies.map { ($0.id, $0) })
        var visited: Set<String> = [target.id]
        var resolvedHops: [ConnectionProfile] = []

        func expand(_ node: ConnectionProfile) -> ResolveError? {
            for jumpId in node.jumpProfileIds {
                let trimmedId = jumpId.trimmingCharacters(in: .whitespacesAndNewlines)
                if trimmedId.isEmpty { continue }
                if visited.contains(trimmedId) {
                    return .cycleDetected(profileName: profilesById[trimmedId]?.name ?? trimmedId)
                }
                guard let hop = profilesById[trimmedId] else {
                    return .missingJumpProfile(profileId: trimmedId)
                }
                visited.insert(trimmedId)
                if let nestedError = expand(hop) {
                    return nestedError
                }
                resolvedHops.append(hop)
                if resolvedHops.count > maxJumpHops {
                    return .tooManyHops(max: maxJumpHops, actual: resolvedHops.count)
                }
            }
            return nil
        }

        if let expandError = expand(target) {
            return .error(expandError)
        }

        let effectiveProxyId = target.proxyId.isEmpty
            ? (resolvedHops.first?.proxyId ?? "")
            : target.proxyId

        let resolvedProxy: ProxyProfile?
        if !effectiveProxyId.isEmpty {
            guard let found = proxiesById[effectiveProxyId] else {
                return .error(.missingProxy(proxyId: effectiveProxyId))
            }
            resolvedProxy = found
        } else {
            resolvedProxy = nil
        }

        if resolvedProxy == nil && resolvedHops.isEmpty {
            return .ok(transportJson: "", resolvedProxy: nil, resolvedHops: [])
        }

        let json = encodeTransportJson(
            proxy: resolvedProxy,
            hops: resolvedHops,
            resolveIdentityPath: resolveIdentityPath
        )
        return .ok(transportJson: json, resolvedProxy: resolvedProxy, resolvedHops: resolvedHops)
    }

    static func canAddAsJump(
        targetId: String,
        candidateJumpId: String,
        currentJumpIds: [String],
        profiles: [ConnectionProfile]
    ) -> Bool {
        let syntheticTarget = ConnectionProfile(
            id: targetId,
            name: targetId,
            host: "target",
            user: "user",
            port: 22,
            remoteWeztermPath: "",
            useMux: false,
            jumpProfileIds: currentJumpIds + [candidateJumpId]
        )
        if case .ok = resolve(
            target: syntheticTarget,
            profiles: profiles,
            proxies: [],
            resolveIdentityPath: { _ in "" }
        ) {
            return true
        }
        return false
    }

    private static func encodeTransportJson(
        proxy: ProxyProfile?,
        hops: [ConnectionProfile],
        resolveIdentityPath: (String) -> String
    ) -> String {
        var fields: [String] = []
        if let proxy {
            var proxyFields: [String] = [
                jsonField("kind", proxy.kind.rawValue),
                jsonField("host", proxy.host),
                "\"port\":\(proxy.port)",
            ]
            if !proxy.username.isEmpty {
                proxyFields.append(jsonField("username", proxy.username))
            }
            if !proxy.password.isEmpty {
                proxyFields.append(jsonField("password", proxy.password))
            }
            fields.append("\"proxy\":{\(proxyFields.joined(separator: ","))}")
        }
        if !hops.isEmpty {
            let encodedHops = hops.map { hop -> String in
                var hopFields: [String] = [
                    jsonField("label", hop.name),
                    jsonField("host", hop.host),
                    jsonField("user", hop.user),
                    "\"port\":\(hop.port)",
                ]
                let identityPath = resolveIdentityPath(hop.identityKeyName)
                if !identityPath.isEmpty {
                    hopFields.append(jsonField("identity_file", identityPath))
                }
                return "{\(hopFields.joined(separator: ","))}"
            }.joined(separator: ",")
            fields.append("\"jump_hosts\":[\(encodedHops)]")
        }
        return "{\(fields.joined(separator: ","))}"
    }

    private static func jsonField(_ key: String, _ value: String) -> String {
        "\(escapeJsonString(key)):\(escapeJsonString(value))"
    }

    private static func escapeJsonString(_ value: String) -> String {
        var result = "\""
        result.reserveCapacity(value.count + 2)
        for scalar in value.unicodeScalars {
            switch scalar.value {
            case 0x5C: result += "\\\\"
            case 0x22: result += "\\\""
            case 0x08: result += "\\b"
            case 0x0C: result += "\\f"
            case 0x0A: result += "\\n"
            case 0x0D: result += "\\r"
            case 0x09: result += "\\t"
            case 0x00..<0x20:
                result += String(format: "\\u%04x", scalar.value)
            default:
                result.unicodeScalars.append(scalar)
            }
        }
        result += "\""
        return result
    }
}
