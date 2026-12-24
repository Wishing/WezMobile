import Foundation

struct SshKeyInfo: Identifiable, Equatable {
    var id: String { name }
    let name: String
    let sizeBytes: Int64
    let modifiedDate: Date
    let hasCompanionPublicKey: Bool
}

enum SshKeyStore {
    private static let fileManager = FileManager.default

    static var appFilesDirURL: URL {
        let base = fileManager.urls(for: .libraryDirectory, in: .userDomainMask).first
            ?? URL(fileURLWithPath: NSTemporaryDirectory(), isDirectory: true)
        let dir = base.appendingPathComponent("WezMobile", isDirectory: true)
        try? fileManager.createDirectory(at: dir, withIntermediateDirectories: true)
        excludeFromBackup(dir)
        migrateLegacyApplicationSupportIfNeeded(to: dir)
        return dir
    }

    private static let legacyMigrationKey = "ssh_legacy_app_support_migrated_v1"

    /// Migrates keys and `known_hosts` once from the legacy `Application Support` path
    /// (which contains a space and broke `wezterm-ssh`'s `split_whitespace()` parser).
    private static func migrateLegacyApplicationSupportIfNeeded(to newAppDir: URL) {
        guard !UserDefaults.standard.bool(forKey: legacyMigrationKey) else { return }
        defer { UserDefaults.standard.set(true, forKey: legacyMigrationKey) }

        guard let legacyBase = fileManager.urls(for: .applicationSupportDirectory, in: .userDomainMask).first else {
            return
        }
        let legacySshDir = legacyBase
            .appendingPathComponent("WezMobile", isDirectory: true)
            .appendingPathComponent("ssh", isDirectory: true)
        guard fileManager.fileExists(atPath: legacySshDir.path) else { return }

        let newSshDir = newAppDir.appendingPathComponent("ssh", isDirectory: true)
        let newIdentitiesDir = newSshDir.appendingPathComponent("identities", isDirectory: true)
        try? fileManager.createDirectory(at: newIdentitiesDir, withIntermediateDirectories: true)
        excludeFromBackup(newSshDir)

        let legacyIdentitiesDir = legacySshDir.appendingPathComponent("identities", isDirectory: true)
        if let items = try? fileManager.contentsOfDirectory(
            at: legacyIdentitiesDir,
            includingPropertiesForKeys: [.isRegularFileKey],
            options: [.skipsHiddenFiles]
        ) {
            for item in items {
                let dest = newIdentitiesDir.appendingPathComponent(item.lastPathComponent)
                if !fileManager.fileExists(atPath: dest.path) {
                    try? fileManager.copyItem(at: item, to: dest)
                    if isPrivateKeyFileName(item.lastPathComponent) {
                        try? fileManager.setAttributes([.posixPermissions: 0o600], ofItemAtPath: dest.path)
                    }
                    excludeFromBackup(dest)
                }
                try? fileManager.removeItem(at: item)
            }
        }

        let legacyKnownHosts = legacySshDir.appendingPathComponent("known_hosts")
        let newKnownHosts = newSshDir.appendingPathComponent("known_hosts")
        if fileManager.fileExists(atPath: legacyKnownHosts.path) {
            if !fileManager.fileExists(atPath: newKnownHosts.path) {
                try? fileManager.copyItem(at: legacyKnownHosts, to: newKnownHosts)
                excludeFromBackup(newKnownHosts)
            }
            try? fileManager.removeItem(at: legacyKnownHosts)
        }
    }

    static var appFilesDirPath: String {
        appFilesDirURL.path
    }

    static var sshDirURL: URL {
        let dir = appFilesDirURL.appendingPathComponent("ssh", isDirectory: true)
        if !fileManager.fileExists(atPath: dir.path) {
            try? fileManager.createDirectory(at: dir, withIntermediateDirectories: true)
        }
        excludeFromBackup(dir)
        return dir
    }

    static var identitiesDirURL: URL {
        let dir = sshDirURL.appendingPathComponent("identities", isDirectory: true)
        if !fileManager.fileExists(atPath: dir.path) {
            try? fileManager.createDirectory(at: dir, withIntermediateDirectories: true)
        }
        return dir
    }

    static var knownHostsURL: URL {
        sshDirURL.appendingPathComponent("known_hosts", isDirectory: false)
    }

    /// Excludes `*.pub` companion public keys and hidden dotfiles.
    static func isPrivateKeyFileName(_ fileName: String) -> Bool {
        let trimmed = fileName.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, !trimmed.hasPrefix(".") else { return false }
        if trimmed.lowercased().hasSuffix(".pub") { return false }
        return true
    }

    static func sanitizeKeyName(_ raw: String) -> String {
        let base = (raw as NSString).lastPathComponent
        let cleaned = base
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "\\", with: "_")
        if cleaned.lowercased().hasSuffix(".pub") {
            return String(cleaned.dropLast(4))
        }
        return cleaned
    }

    static func listKeyNames() -> [String] {
        guard let urls = try? fileManager.contentsOfDirectory(
            at: identitiesDirURL,
            includingPropertiesForKeys: [.isRegularFileKey],
            options: [.skipsHiddenFiles]
        ) else {
            return []
        }
        return urls
            .filter { (try? $0.resourceValues(forKeys: [.isRegularFileKey]).isRegularFile) == true }
            .map(\.lastPathComponent)
            .filter(isPrivateKeyFileName(_:))
            .sorted { $0.localizedCaseInsensitiveCompare($1) == .orderedAscending }
    }

    static func listKeyInfos() -> [SshKeyInfo] {
        listKeyNames().map { name in
            let url = identitiesDirURL.appendingPathComponent(name)
            let attrs = (try? fileManager.attributesOfItem(atPath: url.path)) ?? [:]
            let size = (attrs[.size] as? NSNumber)?.int64Value ?? 0
            let modified = (attrs[.modificationDate] as? Date) ?? Date.distantPast
            let pubURL = identitiesDirURL.appendingPathComponent("\(name).pub")
            let hasPub = fileManager.fileExists(atPath: pubURL.path)
            return SshKeyInfo(
                name: name,
                sizeBytes: size,
                modifiedDate: modified,
                hasCompanionPublicKey: hasPub
            )
        }
    }

    static func keyFilePath(name: String) -> String {
        let clean = sanitizeKeyName(name)
        guard isPrivateKeyFileName(clean) else { return "" }
        let url = identitiesDirURL.appendingPathComponent(clean)
        return fileManager.fileExists(atPath: url.path) ? url.path : ""
    }

    static func readKeyContent(name: String) -> String? {
        let path = keyFilePath(name: name)
        guard !path.isEmpty else { return nil }
        return try? String(contentsOfFile: path, encoding: .utf8)
    }

    @discardableResult
    static func saveKey(name: String, content: String) throws -> String {
        let clean = sanitizeKeyName(name)
        guard isPrivateKeyFileName(clean) else {
            throw NSError(
                domain: "WezMobile.SshKeyStore",
                code: 1,
                userInfo: [NSLocalizedDescriptionKey: L10n.trSync("ssh_key_invalid_name")]
            )
        }
        let trimmed = content.trimmingCharacters(in: .whitespacesAndNewlines) + "\n"
        guard let data = trimmed.data(using: .utf8) else {
            throw NSError(
                domain: "WezMobile.SshKeyStore",
                code: 2,
                userInfo: [NSLocalizedDescriptionKey: L10n.trSync("ssh_key_encode_failed")]
            )
        }
        let url = identitiesDirURL.appendingPathComponent(clean)
        try data.write(to: url, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
        try? fileManager.setAttributes([.posixPermissions: 0o600], ofItemAtPath: url.path)
        excludeFromBackup(url)
        return clean
    }

    @discardableResult
    static func importKey(from url: URL) throws -> String {
        let scoped = url.startAccessingSecurityScopedResource()
        defer {
            if scoped { url.stopAccessingSecurityScopedResource() }
        }
        let content = try String(contentsOf: url, encoding: .utf8)
        let name = sanitizeKeyName(url.lastPathComponent)
        return try saveKey(name: name, content: content)
    }

    static func deleteKey(name: String) {
        let clean = sanitizeKeyName(name)
        guard !clean.isEmpty else { return }
        let privURL = identitiesDirURL.appendingPathComponent(clean)
        let pubURL = identitiesDirURL.appendingPathComponent("\(clean).pub")
        try? fileManager.removeItem(at: privURL)
        try? fileManager.removeItem(at: pubURL)

        if let legacyBase = fileManager.urls(for: .applicationSupportDirectory, in: .userDomainMask).first {
            let legacyIdentities = legacyBase
                .appendingPathComponent("WezMobile", isDirectory: true)
                .appendingPathComponent("ssh", isDirectory: true)
                .appendingPathComponent("identities", isDirectory: true)
            try? fileManager.removeItem(at: legacyIdentities.appendingPathComponent(clean))
            try? fileManager.removeItem(at: legacyIdentities.appendingPathComponent("\(clean).pub"))
        }
    }

    static func renameKey(from oldName: String, to newName: String) throws -> String {
        let cleanOld = sanitizeKeyName(oldName)
        let cleanNew = sanitizeKeyName(newName)
        guard isPrivateKeyFileName(cleanOld), isPrivateKeyFileName(cleanNew) else {
            throw NSError(
                domain: "WezMobile.SshKeyStore",
                code: 3,
                userInfo: [NSLocalizedDescriptionKey: L10n.trSync("ssh_key_invalid_name")]
            )
        }
        let oldURL = identitiesDirURL.appendingPathComponent(cleanOld)
        let newURL = identitiesDirURL.appendingPathComponent(cleanNew)
        try fileManager.moveItem(at: oldURL, to: newURL)
        try? fileManager.setAttributes([.posixPermissions: 0o600], ofItemAtPath: newURL.path)

        let oldPubURL = identitiesDirURL.appendingPathComponent("\(cleanOld).pub")
        let newPubURL = identitiesDirURL.appendingPathComponent("\(cleanNew).pub")
        if fileManager.fileExists(atPath: oldPubURL.path) {
            try? fileManager.moveItem(at: oldPubURL, to: newPubURL)
        }
        return cleanNew
    }

    static func knownHostsCount() -> Int {
        guard let content = try? String(contentsOf: knownHostsURL, encoding: .utf8) else {
            return 0
        }
        return content
            .split(whereSeparator: \.isNewline)
            .filter { line in
                let trimmed = line.trimmingCharacters(in: .whitespaces)
                return !trimmed.isEmpty && !trimmed.hasPrefix("#")
            }
            .count
    }

    static func clearKnownHosts() {
        try? fileManager.removeItem(at: knownHostsURL)
    }

    private static func excludeFromBackup(_ url: URL) {
        var mutableURL = url
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try? mutableURL.setResourceValues(values)
    }
}
