package com.wishing.wezmobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileStoreTest {
    @Test
    fun validateAndBuildRejectsInvalidFields() {
        val result = ProfileStore.validateAndBuild(
            existingId = null,
            rawName = "",
            rawHost = "   ",
            rawUser = "",
            rawPort = "70000",
            rawRemotePath = "",
            identityKeyName = "",
            useMux = true,
        )
        assertTrue(result is ProfileStore.ValidationResult.Invalid)
        val invalid = result as ProfileStore.ValidationResult.Invalid
        assertTrue(invalid.hostBlank)
        assertTrue(invalid.userBlank)
        assertTrue(invalid.portInvalid)
    }

    @Test
    fun validateAndBuildAppliesDefaultsForMuxAndSsh() {
        val muxResult = ProfileStore.validateAndBuild(
            existingId = "p-1",
            rawName = "",
            rawHost = " 10.0.0.5 ",
            rawUser = " dev ",
            rawPort = "2222",
            rawRemotePath = "  ",
            identityKeyName = "id_ed25519",
            useMux = true,
        ) as ProfileStore.ValidationResult.Valid
        assertEquals("p-1", muxResult.profile.id)
        assertEquals("10.0.0.5", muxResult.profile.name)
        assertEquals("10.0.0.5", muxResult.profile.host)
        assertEquals("dev", muxResult.profile.user)
        assertEquals(2222, muxResult.profile.port)
        assertEquals("wezterm", muxResult.profile.remoteWeztermPath)
        assertEquals("id_ed25519", muxResult.profile.identityKeyName)

        val sshResult = ProfileStore.validateAndBuild(
            existingId = null,
            rawName = "Jump",
            rawHost = "ssh.example.com",
            rawUser = "ops",
            rawPort = "22",
            rawRemotePath = "C:\\WezTerm\\wezterm.exe",
            identityKeyName = "",
            useMux = false,
        ) as ProfileStore.ValidationResult.Valid
        assertTrue(sshResult.profile.id.isNotBlank())
        assertEquals("Jump", sshResult.profile.name)
        assertEquals("", sshResult.profile.remoteWeztermPath)
        assertFalse(sshResult.profile.useMux)
    }

    @Test
    fun selectProfileMatchesIdThenNameThenFirst() {
        val p1 = ConnectionProfile(id = "id-1", name = "Work", host = "h1", user = "u1", port = 22, remoteWeztermPath = "wezterm")
        val p2 = ConnectionProfile(id = "id-2", name = "Home", host = "h2", user = "u2", port = 22, remoteWeztermPath = "wezterm")
        val list = listOf(p1, p2)

        assertEquals(p2, ProfileStore.selectProfile(list, "id-2"))
        assertEquals(p2, ProfileStore.selectProfile(list, "Home"))
        assertEquals(p1, ProfileStore.selectProfile(list, "missing"))
        assertNull(ProfileStore.selectProfile(emptyList(), "id-1"))
    }

    @Test
    fun upsertUpdatesInPlaceByIdAndAppendsNew() {
        val p1 = ConnectionProfile(id = "id-1", name = "Old", host = "h1", user = "u1", port = 22, remoteWeztermPath = "wezterm")
        val renamed = p1.copy(name = "New")
        val added = ConnectionProfile(id = "id-2", name = "Second", host = "h2", user = "u2", port = 22, remoteWeztermPath = "wezterm")

        val afterRename = ProfileStore.upsert(listOf(p1), renamed)
        assertEquals(1, afterRename.size)
        assertEquals("New", afterRename[0].name)

        val afterAdd = ProfileStore.upsert(afterRename, added)
        assertEquals(2, afterAdd.size)
        assertEquals("id-2", afterAdd[1].id)
    }

    @Test
    fun deleteSelectsNeighborOrNullWhenEmpty() {
        val p1 = ConnectionProfile(id = "id-1", name = "One", host = "h1", user = "u1", port = 22, remoteWeztermPath = "wezterm")
        val p2 = ConnectionProfile(id = "id-2", name = "Two", host = "h2", user = "u2", port = 22, remoteWeztermPath = "wezterm")

        val removedFirst = ProfileStore.delete(listOf(p1, p2), "id-1")
        assertEquals(p1, removedFirst.removed)
        assertEquals(p2, removedFirst.nextSelected)
        assertEquals(1, removedFirst.profiles.size)

        val removedLast = ProfileStore.delete(removedFirst.profiles, "id-2")
        assertEquals(p2, removedLast.removed)
        assertNull(removedLast.nextSelected)
        assertTrue(removedLast.profiles.isEmpty())

        val missing = ProfileStore.delete(listOf(p1), "unknown")
        assertNull(missing.removed)
        assertNull(missing.nextSelected)
        assertEquals(1, missing.profiles.size)
    }

    @Test
    fun rewriteIdentityKeyUpdatesMatchingReferencesOnly() {
        val p1 = ConnectionProfile(id = "1", name = "A", host = "h1", user = "u1", port = 22, remoteWeztermPath = "wezterm", identityKeyName = "old_key")
        val p2 = ConnectionProfile(id = "2", name = "B", host = "h2", user = "u2", port = 22, remoteWeztermPath = "wezterm", identityKeyName = "other_key")

        val (renamed, changed) = ProfileStore.rewriteIdentityKey(listOf(p1, p2), "old_key", "new_key")
        assertTrue(changed)
        assertEquals("new_key", renamed[0].identityKeyName)
        assertEquals("other_key", renamed[1].identityKeyName)

        val (_, unchanged) = ProfileStore.rewriteIdentityKey(renamed, "missing_key", "")
        assertFalse(unchanged)
    }

    @Test
    fun migrateLegacyAndSshSessionLabelWorkAsExpected() {
        assertNull(ProfileStore.migrateLegacy("", "user", 22, ""))
        assertNull(ProfileStore.migrateLegacy("host", "", 22, ""))

        val migrated = ProfileStore.migrateLegacy(" 192.168.1.10 ", " admin ", 99999, "")
        assertNotNull(migrated)
        assertEquals("192.168.1.10", migrated!!.name)
        assertEquals(22, migrated.port)
        assertEquals("wezterm", migrated.remoteWeztermPath)
        assertEquals("admin@192.168.1.10", ProfileStore.sshSessionLabel(migrated))

        val named = migrated.copy(name = "Workbox")
        assertEquals("Workbox", ProfileStore.sshSessionLabel(named))
    }

    @Test
    fun clearProxyAndRemoveJumpReferencesUpdateOnlyMatches() {
        val p1 = ConnectionProfile(
            id = "1",
            name = "A",
            host = "h1",
            user = "u1",
            port = 22,
            remoteWeztermPath = "wezterm",
            proxyId = "px-1",
            jumpProfileIds = listOf("j1", "j2"),
        )
        val p2 = ConnectionProfile(
            id = "2",
            name = "B",
            host = "h2",
            user = "u2",
            port = 22,
            remoteWeztermPath = "wezterm",
            proxyId = "px-2",
            jumpProfileIds = listOf("j2"),
        )

        val (afterProxy, proxyChanged) = ProfileStore.clearProxyReference(listOf(p1, p2), "px-1")
        assertTrue(proxyChanged)
        assertEquals("", afterProxy[0].proxyId)
        assertEquals("px-2", afterProxy[1].proxyId)

        val (afterJump, jumpChanged) = ProfileStore.removeJumpReference(afterProxy, "j1")
        assertTrue(jumpChanged)
        assertEquals(listOf("j2"), afterJump[0].jumpProfileIds)
        assertEquals(listOf("j2"), afterJump[1].jumpProfileIds)
    }
}
