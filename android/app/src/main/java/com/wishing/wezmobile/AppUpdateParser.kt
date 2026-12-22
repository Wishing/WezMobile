package com.wishing.wezmobile

import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure-Kotlin parsing, comparison, localization, and multi-version changelog
 * aggregation helpers for [AppUpdater].
 */
internal object AppUpdateParser {
    private const val RELEASES_PER_PAGE = 10
    private const val MAX_CHANGELOG_RELEASES = 6

    fun parseSemVer(raw: String): List<Int>? {
        val cleaned = raw.trim().removePrefix("v").removePrefix("V")
            .substringBefore('-')
            .substringBefore('+')
            .trim()
        if (cleaned.isEmpty()) return null
        val parts = cleaned.split('.')
        val numbers = parts.map { it.toIntOrNull() ?: return null }
        return if (numbers.isNotEmpty()) numbers else null
    }

    fun compareSemVer(a: String, b: String): Int {
        val aParts = parseSemVer(a)
        val bParts = parseSemVer(b)
        if (aParts == null && bParts == null) return 0
        if (aParts == null) return -1
        if (bParts == null) return 1
        val maxLen = maxOf(aParts.size, bParts.size)
        for (i in 0 until maxLen) {
            val av = aParts.getOrElse(i) { 0 }
            val bv = bParts.getOrElse(i) { 0 }
            if (av != bv) return av.compareTo(bv)
        }
        return 0
    }

    fun isNewerVersion(remote: String, current: String): Boolean {
        if (parseSemVer(remote) == null || parseSemVer(current) == null) return false
        return compareSemVer(remote, current) > 0
    }

    fun parseExpectedSha256(content: String): String? {
        val token = content.trim().split(Regex("\\s+")).firstOrNull()?.lowercase() ?: return null
        return token.takeIf { it.length == 64 && it.all { ch -> ch in '0'..'9' || ch in 'a'..'f' } }
    }

    fun selectReleaseInfo(
        tagName: String,
        draft: Boolean,
        prerelease: Boolean,
        htmlUrl: String,
        notes: String,
        assets: List<Pair<String, String>>,
    ): AppUpdater.ReleaseInfo? {
        if (draft || prerelease) return null
        val trimmedTag = tagName.trim()
        if (trimmedTag.isEmpty()) return null
        val version = trimmedTag.removePrefix("v").removePrefix("V").trim()
        if (version.isEmpty()) return null
        val safeHtmlUrl = htmlUrl.trim().ifEmpty { AppUpdater.RELEASES_PAGE_URL }

        var arm64Apk: Pair<String, String>? = null
        var fallbackApk: Pair<String, String>? = null
        val sha256Urls = mutableMapOf<String, String>()

        for ((rawName, rawUrl) in assets) {
            val name = rawName.trim()
            val url = rawUrl.trim()
            if (name.isEmpty() || url.isEmpty()) continue
            when {
                name.endsWith("-arm64.apk", ignoreCase = true) -> arm64Apk = name to url
                name.endsWith(".apk", ignoreCase = true) && fallbackApk == null -> fallbackApk = name to url
                name.endsWith(".sha256", ignoreCase = true) -> sha256Urls[name] = url
            }
        }

        val (apkName, apkUrl) = arm64Apk ?: fallbackApk ?: return null
        val sha256Url = sha256Urls["$apkName.sha256"]
        return AppUpdater.ReleaseInfo(
            tagName = trimmedTag,
            version = version,
            notes = notes.trim(),
            htmlUrl = safeHtmlUrl,
            apkName = apkName,
            apkUrl = apkUrl,
            sha256Url = sha256Url,
        )
    }

    private fun parseReleaseObject(root: JSONObject): AppUpdater.ReleaseInfo? {
        val assetsArray = root.optJSONArray("assets") ?: return null
        val assets = buildList {
            for (i in 0 until assetsArray.length()) {
                val asset = assetsArray.optJSONObject(i) ?: continue
                add(asset.optString("name") to asset.optString("browser_download_url"))
            }
        }
        return selectReleaseInfo(
            tagName = root.optString("tag_name"),
            draft = root.optBoolean("draft", false),
            prerelease = root.optBoolean("prerelease", false),
            htmlUrl = root.optString("html_url"),
            notes = root.optString("body"),
            assets = assets,
        )
    }

    fun parseLatestReleaseJson(jsonText: String): AppUpdater.ReleaseInfo? =
        parseReleaseObject(JSONObject(jsonText))

    fun parseReleasesListJson(jsonText: String): List<AppUpdater.ReleaseInfo> {
        val array = JSONArray(jsonText)
        return buildList {
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                parseReleaseObject(obj)?.let(::add)
            }
        }
    }

    fun buildUpdatePlan(
        releases: List<AppUpdater.ReleaseInfo>,
        currentVersion: String,
        maxChangelogReleases: Int = MAX_CHANGELOG_RELEASES,
    ): AppUpdater.UpdatePlan? {
        val newer = releases
            .filter { isNewerVersion(it.version, currentVersion) }
            .sortedWith { a, b -> compareSemVer(b.version, a.version) }
            .distinctBy { it.version }
        if (newer.isEmpty()) return null
        val included = newer.take(maxChangelogReleases)
        val hasMore = newer.size > maxChangelogReleases ||
            (releases.size >= RELEASES_PER_PAGE && newer.size == releases.size)
        return AppUpdater.UpdatePlan(
            latestRelease = newer.first(),
            includedReleases = included,
            hasMoreOlderReleases = hasMore,
        )
    }

    fun formatReleaseNotesForDialog(raw: String): String {
        val cleanedLines = raw.lineSequence().map { rawLine ->
            val trimmed = rawLine.trimEnd().trim()
            when {
                trimmed == "---" || trimmed == "***" -> ""
                trimmed.startsWith("## ") -> trimmed.removePrefix("## ").trim()
                trimmed.startsWith("### ") -> trimmed.removePrefix("### ").trim()
                trimmed.startsWith("- ") -> "• " + trimmed.removePrefix("- ").trim()
                trimmed.startsWith("* ") -> "• " + trimmed.removePrefix("* ").trim()
                else -> trimmed
            }.let { s ->
                s.replace(Regex("\\[([^\\]]+)]\\([^)]+\\)"), "$1")
                    .replace("**", "")
                    .replace("`", "")
            }
        }
        val result = mutableListOf<String>()
        var lastBlank = true
        for (line in cleanedLines) {
            if (line.isBlank()) {
                if (!lastBlank) {
                    result.add("")
                    lastBlank = true
                }
            } else {
                result.add(line)
                lastBlank = false
            }
        }
        return result.joinToString("\n").trim()
    }

    fun extractLocalizedNotes(raw: String, preferChinese: Boolean): String {
        val strippedLines = mutableListOf<String>()
        for (rawLine in raw.lineSequence()) {
            val trimmed = rawLine.trim()
            if (trimmed.startsWith("## What's Changed", ignoreCase = true)) break
            if (trimmed.startsWith("**Full Changelog**:", ignoreCase = true) ||
                trimmed.startsWith("Full Changelog:", ignoreCase = true)
            ) {
                continue
            }
            strippedLines.add(rawLine)
        }

        val zhLines = mutableListOf<String>()
        val enLines = mutableListOf<String>()
        var currentTarget: MutableList<String>? = null
        var sawKnownHeading = false

        for (rawLine in strippedLines) {
            val trimmed = rawLine.trim()
            when {
                trimmed.startsWith("## 更新内容") -> {
                    sawKnownHeading = true
                    currentTarget = zhLines
                }
                trimmed.startsWith("## What's New", ignoreCase = true) -> {
                    sawKnownHeading = true
                    currentTarget = enLines
                }
                trimmed.startsWith("## ") -> {
                    currentTarget = null
                }
                trimmed == "---" || trimmed == "***" -> {
                    // Ignore horizontal rules separating language sections.
                }
                else -> currentTarget?.add(rawLine)
            }
        }

        if (sawKnownHeading) {
            val primary = (if (preferChinese) zhLines else enLines).joinToString("\n").trim()
            if (primary.isNotEmpty()) return primary
            val fallback = (if (preferChinese) enLines else zhLines).joinToString("\n").trim()
            if (fallback.isNotEmpty()) return fallback
        }
        return strippedLines.joinToString("\n").trim()
    }

    fun formatCombinedReleaseNotes(
        plan: AppUpdater.UpdatePlan,
        preferChinese: Boolean,
        moreHint: String? = null,
    ): String {
        val result = if (plan.includedReleases.size == 1) {
            val release = plan.includedReleases.first()
            val localized = extractLocalizedNotes(release.notes, preferChinese)
            formatReleaseNotesForDialog(localized).ifBlank { formatReleaseNotesForDialog(release.notes) }
        } else {
            plan.includedReleases.mapNotNull { release ->
                val localized = extractLocalizedNotes(release.notes, preferChinese)
                val body = formatReleaseNotesForDialog(localized).ifBlank {
                    formatReleaseNotesForDialog(release.notes)
                }
                body.takeIf { it.isNotBlank() }?.let { "${release.tagName}\n$it" }
            }.joinToString("\n\n")
        }
        return if (plan.hasMoreOlderReleases && !moreHint.isNullOrBlank() && result.isNotBlank()) {
            "$result\n\n$moreHint"
        } else {
            result
        }
    }
}
