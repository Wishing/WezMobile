package com.wishing.wezmobile

import android.content.SharedPreferences
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal enum class ProxyKind(val wireName: String) {
    SOCKS5("socks5"),
    HTTP_CONNECT("http_connect"),
    ;

    companion object {
        fun fromWireName(raw: String?): ProxyKind? =
            entries.firstOrNull { it.wireName == raw?.trim()?.lowercase() }
    }
}

internal data class ProxyProfile(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val kind: ProxyKind,
    val host: String,
    val port: Int,
    val username: String = "",
    val password: String = "",
) {
    override fun toString(): String =
        "ProxyProfile(id=$id, name=$name, kind=${kind.wireName}, host=$host, port=$port, " +
            "hasAuth=${username.isNotBlank() || password.isNotBlank()})"
}

/**
 * Pure-Kotlin proxy preset management backed by SharedPreferences JSON storage.
 */
internal object ProxyStore {
    const val PREFERENCE_PROXY_PROFILES = "proxy_profiles"
    private const val MAX_SOCKS5_CREDENTIAL_BYTES = 255

    sealed class ValidationResult {
        data class Valid(val proxy: ProxyProfile) : ValidationResult()
        data class Invalid(
            val hostBlank: Boolean,
            val portInvalid: Boolean,
            val credentialsInvalid: Boolean,
        ) : ValidationResult()
    }

    data class DeleteResult(
        val proxies: List<ProxyProfile>,
        val removed: ProxyProfile?,
    )

    fun isValid(proxy: ProxyProfile): Boolean =
        proxy.name.isNotBlank() &&
            proxy.host.isNotBlank() &&
            proxy.port in 1..65535 &&
            areCredentialsValid(proxy.kind, proxy.username, proxy.password)

    private fun areCredentialsValid(
        kind: ProxyKind,
        username: String,
        password: String,
    ): Boolean = when (kind) {
        ProxyKind.SOCKS5 ->
            username.toByteArray(Charsets.UTF_8).size <= MAX_SOCKS5_CREDENTIAL_BYTES &&
                password.toByteArray(Charsets.UTF_8).size <= MAX_SOCKS5_CREDENTIAL_BYTES
        ProxyKind.HTTP_CONNECT ->
            username.none { it.isISOControl() } && password.none { it.isISOControl() }
    }

    fun validateAndBuild(
        existingId: String?,
        rawName: String,
        kind: ProxyKind,
        rawHost: String,
        rawPort: String,
        rawUsername: String,
        rawPassword: String,
    ): ValidationResult {
        val host = rawHost.trim()
        val typedName = rawName.trim()
        val port = rawPort.trim().toIntOrNull()
        val username = rawUsername.trim()
        val password = if (rawPassword.isBlank()) "" else rawPassword

        val hostBlank = host.isBlank()
        val portInvalid = port == null || port !in 1..65535
        val credentialsInvalid = !areCredentialsValid(kind, username, password)
        if (hostBlank || portInvalid || credentialsInvalid) {
            return ValidationResult.Invalid(
                hostBlank = hostBlank,
                portInvalid = portInvalid,
                credentialsInvalid = credentialsInvalid,
            )
        }
        return ValidationResult.Valid(
            ProxyProfile(
                id = existingId?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString(),
                name = typedName.ifBlank { host },
                kind = kind,
                host = host,
                port = port!!,
                username = username,
                password = password,
            ),
        )
    }

    fun findById(proxies: List<ProxyProfile>, id: String?): ProxyProfile? =
        if (id.isNullOrBlank()) null else proxies.firstOrNull { it.id == id }

    fun upsert(proxies: List<ProxyProfile>, proxy: ProxyProfile): List<ProxyProfile> {
        val result = proxies.toMutableList()
        val existingIndex = result.indexOfFirst { it.id == proxy.id }
        if (existingIndex >= 0) {
            result[existingIndex] = proxy
        } else {
            result.add(proxy)
        }
        return result
    }

    fun delete(proxies: List<ProxyProfile>, id: String): DeleteResult {
        val index = proxies.indexOfFirst { it.id == id }
        if (index < 0) return DeleteResult(proxies, removed = null)
        val remaining = proxies.toMutableList()
        val removed = remaining.removeAt(index)
        return DeleteResult(remaining, removed = removed)
    }

    fun load(preferences: SharedPreferences): MutableList<ProxyProfile> {
        val encoded = preferences.getString(PREFERENCE_PROXY_PROFILES, null) ?: return mutableListOf()
        return try {
            val proxies = mutableListOf<ProxyProfile>()
            val array = JSONArray(encoded)
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val kind = ProxyKind.fromWireName(item.optString("kind")) ?: continue
                val profile = ProxyProfile(
                    id = item.optString("id").trim().ifBlank { UUID.randomUUID().toString() },
                    name = item.optString("name").trim(),
                    kind = kind,
                    host = item.optString("host").trim(),
                    port = item.optInt("port", -1),
                    username = item.optString("username").trim(),
                    password = item.optString("password").let { if (it.isBlank()) "" else it },
                )
                if (isValid(profile)) {
                    val duplicate = proxies.indexOfFirst { it.id == profile.id }
                    if (duplicate >= 0) proxies[duplicate] = profile else proxies.add(profile)
                }
            }
            proxies
        } catch (failure: Throwable) {
            Log.w("WezMobile", "Proxy profile load failed", failure)
            mutableListOf()
        }
    }

    fun persist(preferences: SharedPreferences, proxies: List<ProxyProfile>) {
        val encoded = JSONArray()
        proxies.forEach { proxy ->
            encoded.put(
                JSONObject()
                    .put("id", proxy.id)
                    .put("name", proxy.name)
                    .put("kind", proxy.kind.wireName)
                    .put("host", proxy.host)
                    .put("port", proxy.port)
                    .put("username", proxy.username)
                    .put("password", proxy.password),
            )
        }
        preferences.edit()
            .putString(PREFERENCE_PROXY_PROFILES, encoded.toString())
            .apply()
    }
}
