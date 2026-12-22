package com.wishing.wezmobile

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal data class ConnectionProfile(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val host: String,
    val user: String,
    val port: Int,
    val remoteWeztermPath: String,
    val identityKeyName: String = "",
    val useMux: Boolean = true,
    val proxyId: String = "",
    val jumpProfileIds: List<String> = emptyList(),
)

/**
 * Pure-Kotlin connection profile logic paired with backward-compatible SharedPreferences storage.
 */
internal object ProfileStore {
    const val PREFERENCES_NAME = "ssh_endpoint"
    const val PREFERENCE_HOST = "host"
    const val PREFERENCE_USER = "user"
    const val PREFERENCE_PORT = "port"
    const val PREFERENCE_REMOTE_WEZTERM = "remote_wezterm_path"
    const val PREFERENCE_IDENTITY_KEY = "identity_key_name"
    const val PREFERENCE_MUX_PROFILES = "mux_profiles"
    const val PREFERENCE_MUX_SELECTED_PROFILE = "mux_selected_profile"
    const val PREFERENCE_MUX_AUTO_REATTACH = "mux_auto_reattach"
    const val PREFERENCE_LAST_PROFILE_ID = "last_connected_profile_id"
    const val PREFERENCE_LAST_TRANSPORT_JSON = "last_connected_transport_json"
    const val DEFAULT_PORT = 22
    const val DEFAULT_REMOTE_WEZTERM_PATH = "wezterm"

    sealed class ValidationResult {
        data class Valid(val profile: ConnectionProfile) : ValidationResult()
        data class Invalid(
            val hostBlank: Boolean,
            val userBlank: Boolean,
            val portInvalid: Boolean,
        ) : ValidationResult()
    }

    data class DeleteResult(
        val profiles: List<ConnectionProfile>,
        val removed: ConnectionProfile?,
        val nextSelected: ConnectionProfile?,
    )

    fun isValid(profile: ConnectionProfile): Boolean =
        profile.name.isNotBlank() &&
            profile.host.isNotBlank() &&
            profile.user.isNotBlank() &&
            profile.port in 1..65535 &&
            (!profile.useMux || profile.remoteWeztermPath.isNotBlank())

    fun validateAndBuild(
        existingId: String?,
        rawName: String,
        rawHost: String,
        rawUser: String,
        rawPort: String,
        rawRemotePath: String,
        identityKeyName: String,
        useMux: Boolean,
        proxyId: String = "",
        jumpProfileIds: List<String> = emptyList(),
    ): ValidationResult {
        val host = rawHost.trim()
        val user = rawUser.trim()
        val typedName = rawName.trim()
        val port = rawPort.trim().toIntOrNull()
        val resolvedRemotePath = rawRemotePath.trim().ifBlank { DEFAULT_REMOTE_WEZTERM_PATH }

        val hostBlank = host.isBlank()
        val userBlank = user.isBlank()
        val portInvalid = port == null || port !in 1..65535
        if (hostBlank || userBlank || portInvalid) {
            return ValidationResult.Invalid(
                hostBlank = hostBlank,
                userBlank = userBlank,
                portInvalid = portInvalid,
            )
        }
        return ValidationResult.Valid(
            ConnectionProfile(
                id = existingId?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString(),
                name = typedName.ifBlank { host },
                host = host,
                user = user,
                port = port!!,
                remoteWeztermPath = if (useMux) resolvedRemotePath else "",
                identityKeyName = identityKeyName,
                useMux = useMux,
                proxyId = proxyId.trim(),
                jumpProfileIds = jumpProfileIds.map { it.trim() }.filter { it.isNotBlank() },
            ),
        )
    }

    fun selectProfile(
        profiles: List<ConnectionProfile>,
        selectedKey: String?,
    ): ConnectionProfile? =
        profiles.firstOrNull { selectedKey != null && (it.id == selectedKey || it.name == selectedKey) }
            ?: profiles.firstOrNull()

    fun upsert(
        profiles: List<ConnectionProfile>,
        profile: ConnectionProfile,
    ): List<ConnectionProfile> {
        val result = profiles.toMutableList()
        val existingIndex = result.indexOfFirst { it.id == profile.id }
        if (existingIndex >= 0) {
            result[existingIndex] = profile
        } else {
            result.add(profile)
        }
        return result
    }

    fun delete(
        profiles: List<ConnectionProfile>,
        id: String,
    ): DeleteResult {
        val index = profiles.indexOfFirst { it.id == id }
        if (index < 0) return DeleteResult(profiles, removed = null, nextSelected = null)
        val remaining = profiles.toMutableList()
        val removed = remaining.removeAt(index)
        val nextSelected = remaining.getOrNull(index.coerceAtMost(remaining.lastIndex))
        return DeleteResult(remaining, removed = removed, nextSelected = nextSelected)
    }

    fun rewriteIdentityKey(
        profiles: List<ConnectionProfile>,
        oldKeyName: String,
        newKeyName: String,
    ): Pair<List<ConnectionProfile>, Boolean> {
        var changed = false
        val updated = profiles.map { profile ->
            if (profile.identityKeyName == oldKeyName) {
                changed = true
                profile.copy(identityKeyName = newKeyName)
            } else {
                profile
            }
        }
        return updated to changed
    }

    fun clearProxyReference(
        profiles: List<ConnectionProfile>,
        proxyId: String,
    ): Pair<List<ConnectionProfile>, Boolean> {
        var changed = false
        val updated = profiles.map { profile ->
            if (profile.proxyId == proxyId) {
                changed = true
                profile.copy(proxyId = "")
            } else {
                profile
            }
        }
        return updated to changed
    }

    fun removeJumpReference(
        profiles: List<ConnectionProfile>,
        removedProfileId: String,
    ): Pair<List<ConnectionProfile>, Boolean> {
        var changed = false
        val updated = profiles.map { profile ->
            val filtered = profile.jumpProfileIds.filterNot { it == removedProfileId }
            if (filtered.size != profile.jumpProfileIds.size) {
                changed = true
                profile.copy(jumpProfileIds = filtered)
            } else {
                profile
            }
        }
        return updated to changed
    }

    fun migrateLegacy(
        host: String,
        user: String,
        port: Int,
        remoteWeztermPath: String,
    ): ConnectionProfile? {
        val trimmedHost = host.trim()
        val trimmedUser = user.trim()
        if (trimmedHost.isBlank() || trimmedUser.isBlank()) return null
        return ConnectionProfile(
            name = trimmedHost,
            host = trimmedHost,
            user = trimmedUser,
            port = port.takeIf { it in 1..65535 } ?: DEFAULT_PORT,
            remoteWeztermPath = remoteWeztermPath.ifBlank { DEFAULT_REMOTE_WEZTERM_PATH },
        )
    }

    fun sshSessionLabel(profile: ConnectionProfile): String =
        profile.name
            .takeIf { it.isNotBlank() && it != profile.host }
            ?: "${profile.user}@${profile.host}"

    fun preferences(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

    fun load(preferences: SharedPreferences): MutableList<ConnectionProfile> {
        val encoded = preferences.getString(PREFERENCE_MUX_PROFILES, null)
        if (encoded != null) {
            try {
                val profiles = mutableListOf<ConnectionProfile>()
                val array = JSONArray(encoded)
                var migratedIds = false
                for (index in 0 until array.length()) {
                    val item = array.optJSONObject(index) ?: continue
                    val rawId = item.optString("id").trim()
                    if (rawId.isBlank()) migratedIds = true
                    val jumpIds = mutableListOf<String>()
                    val jumpArray = item.optJSONArray("jump_profile_ids")
                    if (jumpArray != null) {
                        for (j in 0 until jumpArray.length()) {
                            val jumpId = jumpArray.optString(j).trim()
                            if (jumpId.isNotBlank()) jumpIds.add(jumpId)
                        }
                    }
                    val profile = ConnectionProfile(
                        id = rawId.ifBlank { UUID.randomUUID().toString() },
                        name = item.optString("name").trim(),
                        host = item.optString("host").trim(),
                        user = item.optString("user").trim(),
                        port = item.optInt("port", -1),
                        remoteWeztermPath = item.optString("remote_wezterm_path").trim(),
                        identityKeyName = item.optString("identityKeyName").trim(),
                        useMux = item.optBoolean("use_mux", true),
                        proxyId = item.optString("proxy_id").trim(),
                        jumpProfileIds = jumpIds,
                    )
                    if (isValid(profile)) {
                        val duplicate = profiles.indexOfFirst { it.id == profile.id }
                        if (duplicate >= 0) profiles[duplicate] = profile else profiles.add(profile)
                    }
                }
                if (migratedIds) {
                    persist(preferences, profiles)
                }
                return profiles
            } catch (failure: Throwable) {
                Log.w("WezMobile", "MUX profile load failed", failure)
            }
        }
        val migrated = migrateLegacy(
            host = preferences.getString(PREFERENCE_HOST, "").orEmpty(),
            user = preferences.getString(PREFERENCE_USER, "").orEmpty(),
            port = preferences.getInt(PREFERENCE_PORT, DEFAULT_PORT),
            remoteWeztermPath = preferences.getString(
                PREFERENCE_REMOTE_WEZTERM,
                DEFAULT_REMOTE_WEZTERM_PATH,
            ).orEmpty(),
        )
        val profiles = mutableListOf<ConnectionProfile>()
        if (migrated != null) {
            profiles.add(migrated)
            persist(preferences, profiles)
            setSelectedId(preferences, migrated.id)
        }
        return profiles
    }

    fun persist(preferences: SharedPreferences, profiles: List<ConnectionProfile>) {
        val encoded = JSONArray()
        profiles.forEach { profile ->
            val jumpArray = JSONArray()
            profile.jumpProfileIds.forEach { jumpArray.put(it) }
            encoded.put(
                JSONObject()
                    .put("id", profile.id)
                    .put("name", profile.name)
                    .put("host", profile.host)
                    .put("user", profile.user)
                    .put("port", profile.port)
                    .put("remote_wezterm_path", profile.remoteWeztermPath)
                    .put("identityKeyName", profile.identityKeyName)
                    .put("use_mux", profile.useMux)
                    .put("proxy_id", profile.proxyId)
                    .put("jump_profile_ids", jumpArray),
            )
        }
        preferences.edit()
            .putString(PREFERENCE_MUX_PROFILES, encoded.toString())
            .apply()
    }

    fun selectedKey(preferences: SharedPreferences): String? =
        preferences.getString(PREFERENCE_MUX_SELECTED_PROFILE, null)

    fun setSelectedId(preferences: SharedPreferences, id: String?) {
        val editor = preferences.edit()
        if (id.isNullOrBlank()) {
            editor.remove(PREFERENCE_MUX_SELECTED_PROFILE)
        } else {
            editor.putString(PREFERENCE_MUX_SELECTED_PROFILE, id)
        }
        editor.apply()
    }

    fun saveLastConnectedEndpoint(
        preferences: SharedPreferences,
        profile: ConnectionProfile,
        transportJson: String = "",
        clearAutoReattach: Boolean = true,
    ) {
        preferences.edit()
            .putString(PREFERENCE_HOST, profile.host)
            .putString(PREFERENCE_USER, profile.user)
            .putInt(PREFERENCE_PORT, profile.port)
            .putString(PREFERENCE_IDENTITY_KEY, profile.identityKeyName)
            .putString(PREFERENCE_LAST_PROFILE_ID, profile.id)
            .putString(PREFERENCE_LAST_TRANSPORT_JSON, transportJson)
            .apply {
                if (profile.useMux) {
                    putString(PREFERENCE_REMOTE_WEZTERM, profile.remoteWeztermPath)
                    if (clearAutoReattach) {
                        putBoolean(PREFERENCE_MUX_AUTO_REATTACH, false)
                    }
                }
            }
            .apply()
    }

    fun syncIdentityKeyReference(context: Context, oldName: String, newName: String) {
        val prefs = preferences(context)
        val editor = prefs.edit()
        var changed = false
        if (prefs.getString(PREFERENCE_IDENTITY_KEY, "") == oldName) {
            editor.putString(PREFERENCE_IDENTITY_KEY, newName)
            changed = true
        }
        val encoded = prefs.getString(PREFERENCE_MUX_PROFILES, null)
        if (!encoded.isNullOrBlank()) {
            runCatching {
                val array = JSONArray(encoded)
                var profilesChanged = false
                for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i) ?: continue
                    if (item.optString("identityKeyName") == oldName) {
                        item.put("identityKeyName", newName)
                        profilesChanged = true
                    }
                }
                if (profilesChanged) {
                    editor.putString(PREFERENCE_MUX_PROFILES, array.toString())
                    changed = true
                }
            }
        }
        if (changed) editor.apply()
    }
}
