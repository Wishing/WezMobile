package com.wishing.wezmobile

/**
 * Pure-Kotlin resolver that expands profile-referenced SSH jump chains,
 * inherits the outermost hop's proxy when the target has none, detects cycles,
 * and serializes the result to Rust's `TransportConfig` JSON schema.
 */
internal object TransportResolver {
    const val MAX_JUMP_HOPS = 5

    sealed class ResolveError {
        data class MissingProxy(val proxyId: String) : ResolveError()
        data class MissingJumpProfile(val profileId: String) : ResolveError()
        data class CycleDetected(val profileName: String) : ResolveError()
        data class TooManyHops(val max: Int, val actual: Int) : ResolveError()
    }

    sealed class ResolveResult {
        data class Ok(
            val transportJson: String,
            val resolvedProxy: ProxyProfile?,
            val resolvedHops: List<ConnectionProfile>,
        ) : ResolveResult()

        data class Error(val error: ResolveError) : ResolveResult()
    }

    fun resolve(
        target: ConnectionProfile,
        profiles: List<ConnectionProfile>,
        proxies: List<ProxyProfile>,
        resolveIdentityPath: (String) -> String,
    ): ResolveResult {
        val profilesById = profiles.associateBy { it.id }
        val proxiesById = proxies.associateBy { it.id }
        val visited = mutableSetOf(target.id)
        val resolvedHops = mutableListOf<ConnectionProfile>()

        fun expand(node: ConnectionProfile): ResolveError? {
            for (jumpId in node.jumpProfileIds) {
                val trimmedId = jumpId.trim()
                if (trimmedId.isBlank()) continue
                if (trimmedId in visited) {
                    return ResolveError.CycleDetected(profilesById[trimmedId]?.name ?: trimmedId)
                }
                val hop = profilesById[trimmedId]
                    ?: return ResolveError.MissingJumpProfile(trimmedId)
                visited.add(trimmedId)
                val nestedError = expand(hop)
                if (nestedError != null) return nestedError
                resolvedHops.add(hop)
                if (resolvedHops.size > MAX_JUMP_HOPS) {
                    return ResolveError.TooManyHops(MAX_JUMP_HOPS, resolvedHops.size)
                }
            }
            return null
        }

        val expandError = expand(target)
        if (expandError != null) return ResolveResult.Error(expandError)

        val effectiveProxyId = target.proxyId.ifBlank {
            resolvedHops.firstOrNull()?.proxyId.orEmpty()
        }
        val resolvedProxy = if (effectiveProxyId.isNotBlank()) {
            proxiesById[effectiveProxyId]
                ?: return ResolveResult.Error(ResolveError.MissingProxy(effectiveProxyId))
        } else {
            null
        }

        if (resolvedProxy == null && resolvedHops.isEmpty()) {
            return ResolveResult.Ok("", null, emptyList())
        }

        val json = encodeTransportJson(resolvedProxy, resolvedHops, resolveIdentityPath)
        return ResolveResult.Ok(json, resolvedProxy, resolvedHops)
    }

    fun canAddAsJump(
        targetId: String,
        candidateJumpId: String,
        currentJumpIds: List<String>,
        profiles: List<ConnectionProfile>,
    ): Boolean {
        val syntheticTarget = ConnectionProfile(
            id = targetId,
            name = targetId,
            host = "target",
            user = "user",
            port = 22,
            remoteWeztermPath = "",
            useMux = false,
            jumpProfileIds = currentJumpIds + candidateJumpId,
        )
        return resolve(
            target = syntheticTarget,
            profiles = profiles,
            proxies = emptyList(),
            resolveIdentityPath = { "" },
        ) is ResolveResult.Ok
    }

    private fun encodeTransportJson(
        proxy: ProxyProfile?,
        hops: List<ConnectionProfile>,
        resolveIdentityPath: (String) -> String,
    ): String {
        val fields = mutableListOf<String>()
        if (proxy != null) {
            val proxyFields = mutableListOf(
                jsonField("kind", proxy.kind.wireName),
                jsonField("host", proxy.host),
                "\"port\":${proxy.port}",
            )
            if (proxy.username.isNotBlank()) {
                proxyFields.add(jsonField("username", proxy.username))
            }
            if (proxy.password.isNotBlank()) {
                proxyFields.add(jsonField("password", proxy.password))
            }
            fields.add("\"proxy\":{${proxyFields.joinToString(",")}}")
        }
        if (hops.isNotEmpty()) {
            val encodedHops = hops.joinToString(",") { hop ->
                val hopFields = mutableListOf(
                    jsonField("label", hop.name),
                    jsonField("host", hop.host),
                    jsonField("user", hop.user),
                    "\"port\":${hop.port}",
                )
                val identityPath = resolveIdentityPath(hop.identityKeyName)
                if (identityPath.isNotBlank()) {
                    hopFields.add(jsonField("identity_file", identityPath))
                }
                "{${hopFields.joinToString(",")}}"
            }
            fields.add("\"jump_hosts\":[$encodedHops]")
        }
        return "{${fields.joinToString(",")}}"
    }

    private fun jsonField(key: String, value: String): String =
        "${escapeJsonString(key)}:${escapeJsonString(value)}"

    private fun escapeJsonString(value: String): String = buildString(value.length + 2) {
        append('"')
        for (ch in value) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch.code < 0x20) {
                    append("\\u%04x".format(ch.code))
                } else {
                    append(ch)
                }
            }
        }
        append('"')
    }
}
