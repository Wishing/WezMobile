package com.wishing.wezmobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdaterTest {
    @Test
    fun semVerComparisonHandlesPrefixesAndMultiDigitParts() {
        assertEquals(listOf(0, 3, 2), AppUpdater.parseSemVer("v0.3.2"))
        assertEquals(listOf(0, 3, 2), AppUpdater.parseSemVer("0.3.2-mux"))
        assertTrue(AppUpdater.isNewerVersion("v0.3.3", "0.3.2"))
        assertTrue(AppUpdater.isNewerVersion("0.10.0", "0.9.9"))
        assertFalse(AppUpdater.isNewerVersion("v0.3.2", "0.3.2"))
        assertFalse(AppUpdater.isNewerVersion("0.3.1", "0.3.2"))
        assertNull(AppUpdater.parseSemVer("not-a-version"))
    }

    @Test
    fun parseExpectedSha256HandlesStandardSha256SumOutput() {
        val hash = "a".repeat(64)
        assertEquals(hash, AppUpdater.parseExpectedSha256("$hash  WezMobile-v0.4.1-arm64.apk\n"))
        assertEquals(hash, AppUpdater.parseExpectedSha256(hash.uppercase()))
        assertNull(AppUpdater.parseExpectedSha256("short"))
        assertNull(AppUpdater.parseExpectedSha256(""))
    }

    @Test
    fun selectReleaseInfoPicksArm64ApkAndMatchingSha256() {
        val info = AppUpdater.selectReleaseInfo(
            tagName = "v0.3.3",
            draft = false,
            prerelease = false,
            htmlUrl = "https://github.com/Wishing/WezMobile/releases/tag/v0.3.3",
            notes = "Added self-updater.",
            assets = listOf(
                "WezMobile-v0.4.1-universal.apk" to "https://example.com/universal.apk",
                "WezMobile-v0.4.1-arm64.apk" to "https://example.com/app-arm64.apk",
                "WezMobile-v0.4.1-arm64.apk.sha256" to "https://example.com/app-arm64.apk.sha256",
            ),
        )
        assertNotNull(info)
        assertEquals("0.3.3", info!!.version)
        assertEquals("WezMobile-v0.4.1-arm64.apk", info.apkName)
        assertEquals("https://example.com/app-arm64.apk", info.apkUrl)
        assertEquals("https://example.com/app-arm64.apk.sha256", info.sha256Url)
    }

    @Test
    fun selectReleaseInfoIgnoresDraftAndPrerelease() {
        assertNull(
            AppUpdater.selectReleaseInfo("v0.4.0", draft = true, prerelease = false, "", "", emptyList()),
        )
        assertNull(
            AppUpdater.selectReleaseInfo("v0.4.0-beta", draft = false, prerelease = true, "", "", emptyList()),
        )
    }

    @Test
    fun formatReleaseNotesStripsMarkdownNoise() {
        val raw = """
            ## 更新内容（v0.3.6）

            - **UI 重构**：详见 [`DESIGN.md`](DESIGN.md)。

            ---

            ## What's New (v0.3.6)

            * **Theme**: Always-dark `Obsidian` palette.
        """.trimIndent()
        val formatted = AppUpdater.formatReleaseNotesForDialog(raw)
        val expected = """
            更新内容（v0.3.6）

            • UI 重构：详见 DESIGN.md。

            What's New (v0.3.6)

            • Theme: Always-dark Obsidian palette.
        """.trimIndent()
        assertEquals(expected, formatted)
    }

    @Test
    fun buildUpdatePlanFiltersSortsAndCapsCrossVersionReleases() {
        fun fakeRelease(version: String) = AppUpdater.ReleaseInfo(
            tagName = "v$version",
            version = version,
            notes = "notes $version",
            htmlUrl = "https://example.com/$version",
            apkName = "WezMobile-v$version-android-arm64.apk",
            apkUrl = "https://example.com/$version.apk",
            sha256Url = null,
        )

        val releases = listOf(
            fakeRelease("0.4.2"),
            fakeRelease("0.4.4"),
            fakeRelease("0.4.1"),
            fakeRelease("0.4.3"),
            fakeRelease("0.4.0"),
        )
        val plan = AppUpdater.buildUpdatePlan(releases, currentVersion = "0.4.1")
        assertNotNull(plan)
        assertEquals("0.4.4", plan!!.latestRelease.version)
        assertEquals(listOf("0.4.4", "0.4.3", "0.4.2"), plan.includedReleases.map { it.version })
        assertFalse(plan.hasMoreOlderReleases)

        val capped = AppUpdater.buildUpdatePlan(releases, currentVersion = "0.4.1", maxChangelogReleases = 2)
        assertNotNull(capped)
        assertEquals("0.4.4", capped!!.latestRelease.version)
        assertEquals(listOf("0.4.4", "0.4.3"), capped.includedReleases.map { it.version })
        assertTrue(capped.hasMoreOlderReleases)
    }

    @Test
    fun extractLocalizedNotesSelectsActiveLanguageAndStripsAutoTail() {
        val raw = """
            ## 更新内容（v0.4.4）

            - **零重排**：输入法弹出不滚屏。

            ---

            ## What's New (v0.4.4)

            - **Zero-reflow**: Soft keyboard overlay no longer scrolls.

            ## What's Changed
            * Some commit by @user in https://github.com/Wishing/WezMobile/pull/1

            **Full Changelog**: https://github.com/Wishing/WezMobile/compare/v0.4.3...v0.4.4
        """.trimIndent()

        assertEquals(
            "- **零重排**：输入法弹出不滚屏。",
            AppUpdater.extractLocalizedNotes(raw, preferChinese = true),
        )
        assertEquals(
            "- **Zero-reflow**: Soft keyboard overlay no longer scrolls.",
            AppUpdater.extractLocalizedNotes(raw, preferChinese = false),
        )

        val custom = "Single language note.\n\n**Full Changelog**: https://example.com/compare"
        assertEquals("Single language note.", AppUpdater.extractLocalizedNotes(custom, preferChinese = true))
    }

    @Test
    fun formatCombinedReleaseNotesFormatsSingleAndMultiVersionUpgrades() {
        fun fakeRelease(version: String, zhBullet: String, enBullet: String) = AppUpdater.ReleaseInfo(
            tagName = "v$version",
            version = version,
            notes = "## 更新内容（v$version）\n\n- $zhBullet\n\n---\n\n## What's New (v$version)\n\n- $enBullet",
            htmlUrl = "https://example.com/$version",
            apkName = "WezMobile-v$version-android-arm64.apk",
            apkUrl = "https://example.com/$version.apk",
            sha256Url = null,
        )

        val singlePlan = AppUpdater.UpdatePlan(
            latestRelease = fakeRelease("0.4.4", "零重排", "Zero reflow"),
            includedReleases = listOf(fakeRelease("0.4.4", "零重排", "Zero reflow")),
            hasMoreOlderReleases = false,
        )
        assertEquals(
            "• 零重排",
            AppUpdater.formatCombinedReleaseNotes(singlePlan, preferChinese = true, moreHint = "More..."),
        )

        val multiPlan = AppUpdater.UpdatePlan(
            latestRelease = fakeRelease("0.4.4", "零重排", "Zero reflow"),
            includedReleases = listOf(
                fakeRelease("0.4.4", "零重排", "Zero reflow"),
                fakeRelease("0.4.3", "双指缩放", "Pinch zoom"),
            ),
            hasMoreOlderReleases = true,
        )
        assertEquals(
            "v0.4.4\n• Zero reflow\n\nv0.4.3\n• Pinch zoom\n\nMore...",
            AppUpdater.formatCombinedReleaseNotes(multiPlan, preferChinese = false, moreHint = "More..."),
        )
    }
}
