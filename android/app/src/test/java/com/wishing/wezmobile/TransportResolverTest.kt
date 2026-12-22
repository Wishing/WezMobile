package com.wishing.wezmobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TransportResolverTest {
    private val socksProxy = ProxyProfile(
        id = "px-socks",
        name = "Local SOCKS5",
        kind = ProxyKind.SOCKS5,
        host = "127.0.0.1",
        port = 7890,
        username = "alice",
        password = "secret",
    )

    private fun profile(
        id: String,
        name: String = id,
        host: String = "$id.example",
        user: String = "ops",
        port: Int = 22,
        key: String = "",
        proxyId: String = "",
        jumps: List<String> = emptyList(),
    ) = ConnectionProfile(
        id = id,
        name = name,
        host = host,
        user = user,
        port = port,
        remoteWeztermPath = "wezterm",
        identityKeyName = key,
        proxyId = proxyId,
        jumpProfileIds = jumps,
    )

    @Test
    fun directProfileReturnsEmptyJson() {
        val target = profile("target")
        val result = TransportResolver.resolve(target, listOf(target), emptyList()) { "" }
        assertTrue(result is TransportResolver.ResolveResult.Ok)
        val ok = result as TransportResolver.ResolveResult.Ok
        assertEquals("", ok.transportJson)
        assertTrue(ok.resolvedHops.isEmpty())
    }

    @Test
    fun expandsNestedJumpsAndInheritsOutermostProxy() {
        val jump1 = profile("j1", name = "Bastion", key = "k1", proxyId = "px-socks")
        val jump2 = profile("j2", name = "DMZ", port = 2222, jumps = listOf("j1"))
        val target = profile("target", jumps = listOf("j2"))

        val result = TransportResolver.resolve(
            target = target,
            profiles = listOf(jump1, jump2, target),
            proxies = listOf(socksProxy),
            resolveIdentityPath = { if (it == "k1") "/files/ssh/identities/k1" else "" },
        ) as TransportResolver.ResolveResult.Ok

        assertEquals(listOf("j1", "j2"), result.resolvedHops.map { it.id })
        assertEquals("px-socks", result.resolvedProxy?.id)
        assertEquals(
            """{"proxy":{"kind":"socks5","host":"127.0.0.1","port":7890,"username":"alice","password":"secret"},"jump_hosts":[{"label":"Bastion","host":"j1.example","user":"ops","port":22,"identity_file":"/files/ssh/identities/k1"},{"label":"DMZ","host":"j2.example","user":"ops","port":2222}]}""",
            result.transportJson,
        )
    }

    @Test
    fun detectsCyclesAndMissingReferencesAndHopLimit() {
        val a = profile("a", name = "Alpha", jumps = listOf("b"))
        val b = profile("b", name = "Beta", jumps = listOf("a"))
        val cycle = TransportResolver.resolve(a, listOf(a, b), emptyList()) { "" }
        assertTrue(cycle is TransportResolver.ResolveResult.Error)
        assertTrue((cycle as TransportResolver.ResolveResult.Error).error is TransportResolver.ResolveError.CycleDetected)
        assertFalse(TransportResolver.canAddAsJump("a", "a", emptyList(), listOf(a, b)))

        val missingProxy = TransportResolver.resolve(profile("t", proxyId = "gone"), emptyList(), emptyList()) { "" }
        assertTrue((missingProxy as TransportResolver.ResolveResult.Error).error is TransportResolver.ResolveError.MissingProxy)

        val missingJump = TransportResolver.resolve(profile("t", jumps = listOf("gone")), emptyList(), emptyList()) { "" }
        assertTrue((missingJump as TransportResolver.ResolveResult.Error).error is TransportResolver.ResolveError.MissingJumpProfile)

        val hops = (1..6).map { profile("h$it") }
        val target = profile("t", jumps = hops.map { it.id })
        val tooMany = TransportResolver.resolve(target, hops + target, emptyList()) { "" }
        assertTrue((tooMany as TransportResolver.ResolveResult.Error).error is TransportResolver.ResolveError.TooManyHops)
    }
}
