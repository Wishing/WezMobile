import Foundation

struct AppReleaseInfo: Identifiable, Equatable {
    var id: String { tagName }
    let tagName: String
    let version: String
    let notes: String
    let htmlUrl: String
    let ipaName: String
    let ipaUrl: String
    let sha256Url: String?
}

struct AppUpdatePlan: Equatable {
    let latestRelease: AppReleaseInfo
    let includedReleases: [AppReleaseInfo]
    let hasMoreOlderReleases: Bool
}

enum AppUpdateParser {
    static let maxChangelogReleases = 6
    static let fallbackReleasesPageURL = "https://github.com/Wishing/WezMobile/releases"

    static func parseSemVer(_ raw: String) -> [Int]? {
        let cleaned = raw
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .replacingOccurrences(of: "^[vV]", with: "", options: .regularExpression)
            .split(separator: "-", maxSplits: 1).first.map(String.init) ?? ""
        let core = cleaned.split(separator: "+", maxSplits: 1).first.map(String.init) ?? ""
        let trimmed = core.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return nil }
        let parts = trimmed.split(separator: ".")
        var numbers: [Int] = []
        for part in parts {
            guard let n = Int(part) else { return nil }
            numbers.append(n)
        }
        return numbers.isEmpty ? nil : numbers
    }

    static func compareSemVer(_ a: String, _ b: String) -> Int {
        let aParts = parseSemVer(a)
        let bParts = parseSemVer(b)
        if aParts == nil && bParts == nil { return 0 }
        if aParts == nil { return -1 }
        if bParts == nil { return 1 }
        let ap = aParts!
        let bp = bParts!
        let maxLen = max(ap.count, bp.count)
        for i in 0..<maxLen {
            let av = i < ap.count ? ap[i] : 0
            let bv = i < bp.count ? bp[i] : 0
            if av != bv { return av < bv ? -1 : 1 }
        }
        return 0
    }

    static func isNewerVersion(remote: String, current: String) -> Bool {
        guard parseSemVer(remote) != nil, parseSemVer(current) != nil else { return false }
        return compareSemVer(remote, current) > 0
    }

    static func parseExpectedSha256(_ content: String) -> String? {
        let first = content
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .split(whereSeparator: \.isWhitespace)
            .first
            .map { $0.lowercased() } ?? ""
        guard first.count == 64 else { return nil }
        let hexChars = CharacterSet(charactersIn: "0123456789abcdef")
        return first.unicodeScalars.allSatisfy { hexChars.contains($0) } ? first : nil
    }

    static func selectReleaseInfo(
        tagName: String,
        draft: Bool,
        prerelease: Bool,
        htmlUrl: String,
        notes: String,
        assets: [(name: String, url: String)]
    ) -> AppReleaseInfo? {
        guard !draft, !prerelease else { return nil }
        let trimmedTag = tagName.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmedTag.isEmpty else { return nil }
        let version = trimmedTag
            .replacingOccurrences(of: "^[vV]", with: "", options: .regularExpression)
            .trimmingCharacters(in: .whitespacesAndNewlines)
        guard !version.isEmpty else { return nil }
        let safeHtmlUrl = htmlUrl.trimmingCharacters(in: .whitespacesAndNewlines)
        let resolvedHtml = safeHtmlUrl.isEmpty ? fallbackReleasesPageURL : safeHtmlUrl

        var arm64UnsignedIpa: (String, String)?
        var fallbackIpa: (String, String)?
        var sha256Urls: [String: String] = [:]

        for asset in assets {
            let name = asset.name.trimmingCharacters(in: .whitespacesAndNewlines)
            let url = asset.url.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !name.isEmpty, !url.isEmpty else { continue }
            let lower = name.lowercased()
            if lower.hasSuffix("-ios-arm64-unsigned.ipa") {
                arm64UnsignedIpa = (name, url)
            } else if lower.hasSuffix(".ipa") && fallbackIpa == nil {
                fallbackIpa = (name, url)
            } else if lower.hasSuffix(".sha256") {
                sha256Urls[name] = url
            }
        }

        guard let (ipaName, ipaUrl) = arm64UnsignedIpa ?? fallbackIpa else { return nil }
        return AppReleaseInfo(
            tagName: trimmedTag,
            version: version,
            notes: notes.trimmingCharacters(in: .whitespacesAndNewlines),
            htmlUrl: resolvedHtml,
            ipaName: ipaName,
            ipaUrl: ipaUrl,
            sha256Url: sha256Urls["\(ipaName).sha256"]
        )
    }

    static func parseReleasesListJson(_ data: Data) -> [AppReleaseInfo] {
        guard let array = try? JSONSerialization.jsonObject(with: data) as? [[String: Any]] else {
            return []
        }
        return array.compactMap { obj in
            guard let assetsArray = obj["assets"] as? [[String: Any]] else { return nil }
            let assets: [(String, String)] = assetsArray.compactMap { item in
                guard let name = item["name"] as? String,
                      let url = item["browser_download_url"] as? String else { return nil }
                return (name, url)
            }
            return selectReleaseInfo(
                tagName: (obj["tag_name"] as? String) ?? "",
                draft: (obj["draft"] as? Bool) ?? false,
                prerelease: (obj["prerelease"] as? Bool) ?? false,
                htmlUrl: (obj["html_url"] as? String) ?? "",
                notes: (obj["body"] as? String) ?? "",
                assets: assets
            )
        }
    }

    static func buildUpdatePlan(
        releases: [AppReleaseInfo],
        currentVersion: String,
        maxChangelogReleases: Int = maxChangelogReleases
    ) -> AppUpdatePlan? {
        let newer = releases
            .filter { isNewerVersion(remote: $0.version, current: currentVersion) }
            .sorted { compareSemVer($0.version, $1.version) > 0 }
        guard let latest = newer.first else { return nil }
        let included = Array(newer.prefix(maxChangelogReleases))
        return AppUpdatePlan(
            latestRelease: latest,
            includedReleases: included,
            hasMoreOlderReleases: newer.count > included.count
        )
    }

    static func localizedNotes(raw: String, isChinese: Bool) -> String {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return "" }
        let targetHeader = isChinese ? "## 更新内容" : "## What's New"
        let lines = trimmed.components(separatedBy: .newlines)
        var capturing = false
        var collected: [String] = []
        for line in lines {
            if line.hasPrefix("## ") {
                if line.hasPrefix(targetHeader) {
                    capturing = true
                    continue
                } else if capturing {
                    break
                }
            }
            if capturing {
                if line.trimmingCharacters(in: .whitespaces) == "---" { break }
                collected.append(line)
            }
        }
        let result = collected.joined(separator: "\n").trimmingCharacters(in: .whitespacesAndNewlines)
        return result.isEmpty ? trimmed : result
    }
}
