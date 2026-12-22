package com.wishing.wezmobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProxyStoreTest {
    @Test
    fun toStringRedactsPassword() {
        val proxy = ProxyProfile(
            id = "px-1",
            name = "Clash",
            kind = ProxyKind.SOCKS5,
            host = "127.0.0.1",
            port = 7890,
            username = "alice",
            password = "super-secret-password",
        )
        val rendered = proxy.toString()
        assertTrue(rendered.contains("127.0.0.1"))
        assertTrue(rendered.contains("hasAuth=true"))
        assertFalse(rendered.contains("super-secret-password"))
    }

    @Test
    fun validateAndBuildRejectsInvalidFieldsAndCredentials() {
        val invalid = ProxyStore.validateAndBuild(
            existingId = null,
            rawName = "",
            kind = ProxyKind.SOCKS5,
            rawHost = "   ",
            rawPort = "99999",
            rawUsername = "a".repeat(256),
            rawPassword = "",
        ) as ProxyStore.ValidationResult.Invalid
        assertTrue(invalid.hostBlank)
        assertTrue(invalid.portInvalid)
        assertTrue(invalid.credentialsInvalid)

        val httpCrlf = ProxyStore.validateAndBuild(
            existingId = null,
            rawName = "Corp",
            kind = ProxyKind.HTTP_CONNECT,
            rawHost = "proxy.corp",
            rawPort = "8080",
            rawUsername = "bob\r\nX-Bad: 1",
            rawPassword = "pw",
        ) as ProxyStore.ValidationResult.Invalid
        assertFalse(httpCrlf.hostBlank)
        assertFalse(httpCrlf.portInvalid)
        assertTrue(httpCrlf.credentialsInvalid)
    }

    @Test
    fun upsertFindAndDeleteWorkById() {
        val valid = ProxyStore.validateAndBuild(
            existingId = "px-1",
            rawName = "",
            kind = ProxyKind.HTTP_CONNECT,
            rawHost = "127.0.0.1",
            rawPort = "8080",
            rawUsername = "",
            rawPassword = "",
        ) as ProxyStore.ValidationResult.Valid
        assertEquals("127.0.0.1", valid.proxy.name)

        val list = ProxyStore.upsert(emptyList(), valid.proxy)
        assertEquals(valid.proxy, ProxyStore.findById(list, "px-1"))

        val updated = ProxyStore.upsert(list, valid.proxy.copy(name = "Office"))
        assertEquals(1, updated.size)
        assertEquals("Office", updated[0].name)

        val deleted = ProxyStore.delete(updated, "px-1")
        assertEquals("Office", deleted.removed?.name)
        assertTrue(deleted.proxies.isEmpty())
        assertNull(ProxyStore.findById(deleted.proxies, "px-1"))
    }
}
