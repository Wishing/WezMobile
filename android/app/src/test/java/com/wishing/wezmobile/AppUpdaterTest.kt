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
}
