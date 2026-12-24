import CryptoKit
import Foundation
import SwiftUI
import UIKit

struct DownloadedIpaUpdate: Equatable {
    let version: String
    let tagName: String
    let ipaURL: URL
    let sizeBytes: Int64
}

@MainActor
final class AppUpdater: ObservableObject {
    static let shared = AppUpdater()

    static let releasesListAPI = SharedAppConfig.releasesListAPI
    static let releasesPageURL = SharedAppConfig.releasesPageURL
    static let altStoreSourceURL = SharedAppConfig.altStoreSourceURL

    private let checkIntervalSeconds: TimeInterval = 24 * 60 * 60
    private let keyLastCheck = "updater_last_check_s"
    private let keyIgnoredVersion = "updater_ignored_version"
    private let keyVerifiedName = "updater_verified_ipa_name"
    private let keyVerifiedVersion = "updater_verified_version"

    @Published var isChecking = false
    @Published var isDownloading = false
    @Published var downloadProgress: Double = 0
    @Published var statusText: String = ""
    @Published var errorText: String?
    @Published var updatePlan: AppUpdatePlan?
    @Published var showUpdateSheet = false
    @Published var verifiedLocalIpaURL: URL?
    @Published var shareIpaURL: URL?

    private var updatesDirURL: URL {
        let caches = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask).first
            ?? URL(fileURLWithPath: NSTemporaryDirectory(), isDirectory: true)
        let dir = caches.appendingPathComponent("updates", isDirectory: true)
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        return dir
    }

    var currentAppVersion: String {
        (Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String) ?? "0.0.0"
    }

    var canOpenSideStore: Bool {
        guard let url = URL(string: "sidestore://") else { return false }
        return UIApplication.shared.canOpenURL(url)
    }

    var canOpenAltStore: Bool {
        guard let url = URL(string: "altstore://") else { return false }
        return UIApplication.shared.canOpenURL(url)
    }

    var canOpenTrollStore: Bool {
        guard let url = URL(string: "apple-magnifier://") else { return false }
        return UIApplication.shared.canOpenURL(url)
    }

    func downloadedUpdate() -> DownloadedIpaUpdate? {
        let defaults = UserDefaults.standard
        guard let name = defaults.string(forKey: keyVerifiedName),
              let version = defaults.string(forKey: keyVerifiedVersion),
              AppUpdateParser.isNewerVersion(remote: version, current: currentAppVersion) else {
            return nil
        }
        let url = updatesDirURL.appendingPathComponent(name)
        guard let attrs = try? FileManager.default.attributesOfItem(atPath: url.path),
              let size = (attrs[.size] as? NSNumber)?.int64Value,
              size > 0 else {
            return nil
        }
        return DownloadedIpaUpdate(version: version, tagName: "v\(version)", ipaURL: url, sizeBytes: size)
    }

    func cleanupCachedIpas() {
        let defaults = UserDefaults.standard
        let verifiedName = defaults.string(forKey: keyVerifiedName)
        let verifiedVersion = defaults.string(forKey: keyVerifiedVersion)
        let keepVerified = verifiedName != nil
            && verifiedVersion != nil
            && AppUpdateParser.isNewerVersion(remote: verifiedVersion!, current: currentAppVersion)
        if !keepVerified {
            defaults.removeObject(forKey: keyVerifiedName)
            defaults.removeObject(forKey: keyVerifiedVersion)
            verifiedLocalIpaURL = nil
        } else if let name = verifiedName {
            let url = updatesDirURL.appendingPathComponent(name)
            verifiedLocalIpaURL = FileManager.default.fileExists(atPath: url.path) ? url : nil
        }
        let dir = updatesDirURL
        Task.detached(priority: .utility) {
            let fm = FileManager.default
            guard let items = try? fm.contentsOfDirectory(at: dir, includingPropertiesForKeys: nil) else { return }
            for item in items {
                if !(keepVerified && item.lastPathComponent == verifiedName) {
                    try? fm.removeItem(at: item)
                }
            }
        }
    }

    func checkForUpdates(manual: Bool) {
        guard !isChecking else { return }
        let defaults = UserDefaults.standard
        let now = Date().timeIntervalSince1970
        if !manual {
            let last = defaults.double(forKey: keyLastCheck)
            if last > 0 && (now - last) < checkIntervalSeconds {
                return
            }
        }

        isChecking = true
        errorText = nil
        statusText = L10n.tr("update_checking")

        Task {
            defer { isChecking = false }
            guard let url = URL(string: Self.releasesListAPI) else { return }
            var request = URLRequest(url: url, timeoutInterval: 15)
            request.setValue(SharedAppConfig.userAgent, forHTTPHeaderField: "User-Agent")
            request.setValue("application/vnd.github+json", forHTTPHeaderField: "Accept")

            do {
                let (data, response) = try await URLSession.shared.data(for: request)
                guard let http = response as? HTTPURLResponse, (200...299).contains(http.statusCode) else {
                    if manual { statusText = L10n.tr("update_check_failed_title") }
                    return
                }
                defaults.set(now, forKey: keyLastCheck)
                let releases = AppUpdateParser.parseReleasesListJson(data)
                guard let plan = AppUpdateParser.buildUpdatePlan(releases: releases, currentVersion: currentAppVersion) else {
                    updatePlan = nil
                    statusText = L10n.tr("update_up_to_date_title")
                    return
                }
                updatePlan = plan
                statusText = L10n.tr("update_available_title", plan.latestRelease.tagName)
                let ignored = defaults.string(forKey: keyIgnoredVersion)
                if manual || ignored != plan.latestRelease.version {
                    showUpdateSheet = true
                }
            } catch {
                if manual {
                    statusText = L10n.tr("update_check_failed_title")
                    errorText = error.localizedDescription
                }
            }
        }
    }

    func ignoreLatestVersion() {
        guard let version = updatePlan?.latestRelease.version else { return }
        UserDefaults.standard.set(version, forKey: keyIgnoredVersion)
        showUpdateSheet = false
    }

    func downloadAndVerifyLatest() {
        guard !isDownloading, let release = updatePlan?.latestRelease else { return }
        guard let ipaURL = URL(string: release.ipaUrl) else { return }

        isDownloading = true
        downloadProgress = 0
        errorText = nil
        statusText = L10n.tr("update_downloading_title", release.tagName)

        let destURL = updatesDirURL.appendingPathComponent(release.ipaName)
        let tempURL = updatesDirURL.appendingPathComponent("\(release.ipaName).part")

        Task {
            defer { isDownloading = false }
            do {
                var request = URLRequest(url: ipaURL, timeoutInterval: 60)
                request.setValue(SharedAppConfig.userAgent, forHTTPHeaderField: "User-Agent")
                let (bytes, response) = try await URLSession.shared.bytes(for: request)
                guard let http = response as? HTTPURLResponse, (200...299).contains(http.statusCode) else {
                    throw URLError(.badServerResponse)
                }

                let expectedBytes = response.expectedContentLength
                try? FileManager.default.removeItem(at: tempURL)
                FileManager.default.createFile(atPath: tempURL.path, contents: nil)
                let handle = try FileHandle(forWritingTo: tempURL)
                defer { try? handle.close() }

                var hasher = SHA256()
                var buffer = Data()
                buffer.reserveCapacity(65_536)
                var received: Int64 = 0

                for try await byte in bytes {
                    buffer.append(byte)
                    if buffer.count >= 65_536 {
                        hasher.update(data: buffer)
                        try handle.write(contentsOf: buffer)
                        received += Int64(buffer.count)
                        buffer.removeAll(keepingCapacity: true)
                        if expectedBytes > 0 {
                            downloadProgress = min(Double(received) / Double(expectedBytes), 1.0)
                        }
                    }
                }
                if !buffer.isEmpty {
                    hasher.update(data: buffer)
                    try handle.write(contentsOf: buffer)
                    received += Int64(buffer.count)
                }
                downloadProgress = 1.0

                let actualSha = hasher.finalize().map { String(format: "%02x", $0) }.joined()
                if let shaUrlString = release.sha256Url, let shaURL = URL(string: shaUrlString) {
                    statusText = L10n.tr("update_verifying_sha256")
                    var shaReq = URLRequest(url: shaURL, timeoutInterval: 15)
                    shaReq.setValue(SharedAppConfig.userAgent, forHTTPHeaderField: "User-Agent")
                    let (shaData, _) = try await URLSession.shared.data(for: shaReq)
                    if let shaText = String(data: shaData, encoding: .utf8),
                       let expectedSha = AppUpdateParser.parseExpectedSha256(shaText),
                       expectedSha != actualSha {
                        try? FileManager.default.removeItem(at: tempURL)
                        throw NSError(
                            domain: "WezMobile.AppUpdater",
                            code: 1,
                            userInfo: [NSLocalizedDescriptionKey: L10n.tr("update_checksum_mismatch")]
                        )
                    }
                }

                try? FileManager.default.removeItem(at: destURL)
                try FileManager.default.moveItem(at: tempURL, to: destURL)
                UserDefaults.standard.set(release.ipaName, forKey: keyVerifiedName)
                UserDefaults.standard.set(release.version, forKey: keyVerifiedVersion)
                verifiedLocalIpaURL = destURL
                let sizeMB = Double(received) / (1024.0 * 1024.0)
                statusText = L10n.tr("settings_updates_downloaded_summary", release.tagName, sizeMB)
            } catch {
                try? FileManager.default.removeItem(at: tempURL)
                errorText = error.localizedDescription
                statusText = L10n.tr("update_download_failed_title")
            }
        }
    }

    func openInInstaller(schemePrefix: String, remoteIpaUrl: String) {
        let encoded = remoteIpaUrl.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) ?? remoteIpaUrl
        if let url = URL(string: "\(schemePrefix)\(encoded)") {
            UIApplication.shared.open(url)
        }
    }

    func addSource(scheme: String) {
        let encoded = Self.altStoreSourceURL.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) ?? Self.altStoreSourceURL
        if let url = URL(string: "\(scheme)://source?url=\(encoded)") {
            UIApplication.shared.open(url)
        }
    }
}

struct UpdatePromptSheet: View {
    @ObservedObject var updater: AppUpdater
    @ObservedObject private var localization = LocalizationManager.shared
    @Environment(\.dismiss) private var dismiss

    private var isChinese: Bool {
        if localization.language == .chineseSimplified { return true }
        if localization.language == .english { return false }
        return Locale.preferredLanguages.first?.hasPrefix("zh") == true
    }

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 14) {
                    if let plan = updater.updatePlan {
                        HStack {
                            Text("v\(updater.currentAppVersion)")
                                .font(.system(.subheadline, design: .monospaced))
                                .foregroundStyle(TerminalTheme.inkMuted)
                            Image(systemName: "arrow.right")
                                .font(.caption)
                                .foregroundStyle(TerminalTheme.cyan)
                            Text(plan.latestRelease.tagName)
                                .font(.system(.subheadline, design: .monospaced).weight(.bold))
                                .foregroundStyle(TerminalTheme.cyan)
                        }

                        VStack(alignment: .leading, spacing: 10) {
                            ForEach(plan.includedReleases) { rel in
                                VStack(alignment: .leading, spacing: 4) {
                                    Text(rel.tagName)
                                        .font(.system(.caption, design: .monospaced).weight(.bold))
                                        .foregroundStyle(TerminalTheme.emerald)
                                    let notes = AppUpdateParser.localizedNotes(raw: rel.notes, isChinese: isChinese)
                                        .trimmingCharacters(in: .whitespacesAndNewlines)
                                    if !notes.isEmpty {
                                        Text(notes)
                                            .font(.caption)
                                            .foregroundStyle(TerminalTheme.inkPrimary)
                                    }
                                }
                            }
                            if plan.hasMoreOlderReleases {
                                Text(L10n.tr("update_more_changes_on_github"))
                                    .font(.caption)
                                    .foregroundStyle(TerminalTheme.inkMuted)
                            }
                        }
                        .padding(12)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .background(RoundedRectangle(cornerRadius: 10).fill(TerminalTheme.barSecondary))
                        .overlay(RoundedRectangle(cornerRadius: 10).stroke(TerminalTheme.border, lineWidth: 1))

                        if updater.isDownloading {
                            ProgressView(value: updater.downloadProgress)
                                .tint(TerminalTheme.cyan)
                        }

                        if !updater.statusText.isEmpty {
                            Text(updater.statusText)
                                .font(.caption)
                                .foregroundStyle(TerminalTheme.inkMuted)
                        }

                        if let err = updater.errorText {
                            Text(err)
                                .font(.caption)
                                .foregroundStyle(TerminalTheme.crimson)
                        }

                        VStack(spacing: 8) {
                            if let localURL = updater.verifiedLocalIpaURL {
                                Button {
                                    updater.shareIpaURL = localURL
                                } label: {
                                    Label(L10n.tr("updater_share_ipa"), systemImage: "square.and.arrow.up")
                                        .frame(maxWidth: .infinity)
                                        .padding(.vertical, 10)
                                        .background(RoundedRectangle(cornerRadius: 8).fill(TerminalTheme.cyan))
                                        .foregroundStyle(TerminalTheme.inkOnAccent)
                                        .font(.subheadline.weight(.semibold))
                                }
                            } else {
                                Button {
                                    updater.downloadAndVerifyLatest()
                                } label: {
                                    Label(L10n.tr("updater_download_verify_ipa"), systemImage: "arrow.down.circle.fill")
                                        .frame(maxWidth: .infinity)
                                        .padding(.vertical, 10)
                                        .background(RoundedRectangle(cornerRadius: 8).fill(TerminalTheme.cyan))
                                        .foregroundStyle(TerminalTheme.inkOnAccent)
                                        .font(.subheadline.weight(.semibold))
                                }
                                .disabled(updater.isDownloading)
                            }

                            if updater.canOpenSideStore {
                                Button {
                                    updater.openInInstaller(schemePrefix: "sidestore://install?url=", remoteIpaUrl: plan.latestRelease.ipaUrl)
                                } label: {
                                    Text("SideStore")
                                        .frame(maxWidth: .infinity)
                                        .padding(.vertical, 8)
                                        .background(RoundedRectangle(cornerRadius: 8).fill(TerminalTheme.surface))
                                        .overlay(RoundedRectangle(cornerRadius: 8).stroke(TerminalTheme.border, lineWidth: 1))
                                        .foregroundStyle(TerminalTheme.cyan)
                                }
                            }

                            if updater.canOpenAltStore {
                                Button {
                                    updater.openInInstaller(schemePrefix: "altstore://install?url=", remoteIpaUrl: plan.latestRelease.ipaUrl)
                                } label: {
                                    Text("AltStore")
                                        .frame(maxWidth: .infinity)
                                        .padding(.vertical, 8)
                                        .background(RoundedRectangle(cornerRadius: 8).fill(TerminalTheme.surface))
                                        .overlay(RoundedRectangle(cornerRadius: 8).stroke(TerminalTheme.border, lineWidth: 1))
                                        .foregroundStyle(TerminalTheme.cyan)
                                }
                            }

                            if updater.canOpenTrollStore {
                                Button {
                                    updater.openInInstaller(schemePrefix: "apple-magnifier://install?url=", remoteIpaUrl: plan.latestRelease.ipaUrl)
                                } label: {
                                    Text("TrollStore")
                                        .frame(maxWidth: .infinity)
                                        .padding(.vertical, 8)
                                        .background(RoundedRectangle(cornerRadius: 8).fill(TerminalTheme.surface))
                                        .overlay(RoundedRectangle(cornerRadius: 8).stroke(TerminalTheme.border, lineWidth: 1))
                                        .foregroundStyle(TerminalTheme.cyan)
                                }
                            }

                            if let htmlURL = URL(string: plan.latestRelease.htmlUrl) {
                                Link(destination: htmlURL) {
                                    Text(L10n.tr("update_open_github"))
                                        .font(.caption.weight(.medium))
                                        .foregroundStyle(TerminalTheme.inkMuted)
                                        .padding(.top, 4)
                                }
                            }
                        }
                    }
                }
                .padding(16)
            }
            .background(TerminalTheme.canvas.ignoresSafeArea())
            .navigationTitle(
                updater.updatePlan.map { L10n.tr("update_available_title", $0.latestRelease.tagName) }
                    ?? L10n.tr("settings_updates_title")
            )
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(L10n.tr("update_ignore_version")) {
                        updater.ignoreLatestVersion()
                    }
                    .foregroundStyle(TerminalTheme.inkMuted)
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button(L10n.tr("update_later")) {
                        dismiss()
                    }
                    .foregroundStyle(TerminalTheme.cyan)
                }
            }
            .sheet(
                isPresented: Binding(
                    get: { updater.shareIpaURL != nil },
                    set: { if !$0 { updater.shareIpaURL = nil } }
                )
            ) {
                if let url = updater.shareIpaURL {
                    ShareSheet(items: [url])
                }
            }
        }
        .preferredColorScheme(.dark)
    }
}
