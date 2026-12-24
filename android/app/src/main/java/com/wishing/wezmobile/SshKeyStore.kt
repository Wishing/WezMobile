package com.wishing.wezmobile

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File

internal object SshKeyStore {
    private const val MAX_KEY_BYTES = 64 * 1024

    data class KeyInfo(
        val name: String,
        val formatLabel: String,
        val sizeBytes: Long,
    )

    fun sshDir(context: Context): File = File(context.filesDir, "ssh").apply { mkdirs() }

    fun identitiesDir(context: Context): File =
        File(sshDir(context), "identities").apply { mkdirs() }

    fun knownHostsFile(context: Context): File = File(sshDir(context), "known_hosts")

    internal fun isPrivateKeyFileName(name: String): Boolean =
        name.isNotBlank() && !name.endsWith(".pub", ignoreCase = true)

    fun listKeyNames(context: Context): List<String> =
        identitiesDir(context)
            .listFiles()
            ?.filter { it.isFile && isPrivateKeyFileName(it.name) }
            ?.map { it.name }
            ?.sorted()
            ?: emptyList()

    fun listKeyInfos(context: Context): List<KeyInfo> =
        identitiesDir(context)
            .listFiles()
            ?.filter { it.isFile && isPrivateKeyFileName(it.name) }
            ?.sortedBy { it.name }
            ?.map { file ->
                val header = runCatching {
                    file.bufferedReader(Charsets.UTF_8).useLines { lines ->
                        lines.firstOrNull { it.isNotBlank() }.orEmpty()
                    }
                }.getOrDefault("")
                val format = when {
                    header.contains("OPENSSH PRIVATE KEY") -> "OpenSSH"
                    header.contains("RSA PRIVATE KEY") -> "RSA"
                    header.contains("EC PRIVATE KEY") -> "EC"
                    header.contains("ENCRYPTED PRIVATE KEY") -> "PKCS#8"
                    else -> "PEM"
                }
                KeyInfo(
                    name = file.name,
                    formatLabel = format,
                    sizeBytes = file.length(),
                )
            }
            ?: emptyList()

    fun readKeyContent(context: Context, name: String): String? =
        keyFile(context, name)?.takeIf { it.isFile }?.let { file ->
            runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
        }

    fun keyFile(context: Context, name: String): File? {
        if (name.isBlank()) return null
        val safe = sanitizeName(name)
        val file = File(identitiesDir(context), safe)
        return file.takeIf { it.isFile }
    }

    fun deleteKey(context: Context, name: String): Boolean {
        val file = keyFile(context, name) ?: return false
        val pubCompanion = File(identitiesDir(context), "${file.name}.pub")
        if (pubCompanion.isFile) pubCompanion.delete()
        return file.delete()
    }

    fun deleteKeyAndCleanupRefs(context: Context, name: String): Boolean {
        val deleted = deleteKey(context, name)
        ProfileStore.syncIdentityKeyReference(context, name, "")
        return deleted
    }

    fun updateKey(
        context: Context,
        oldName: String,
        newName: String,
        pemText: String,
    ): Result<String> = runCatching {
        val savedName = saveKeyContent(context, newName, pemText)
        if (savedName != oldName) {
            deleteKey(context, oldName)
            ProfileStore.syncIdentityKeyReference(context, oldName, savedName)
        }
        savedName
    }

    fun knownHostsEntryCount(context: Context): Int {
        val file = knownHostsFile(context)
        if (!file.isFile) return 0
        return runCatching {
            file.readLines().count { line ->
                val trimmed = line.trim()
                trimmed.isNotEmpty() && !trimmed.startsWith("#")
            }
        }.getOrDefault(0)
    }

    fun clearKnownHosts(context: Context): Boolean {
        val file = knownHostsFile(context)
        return !file.exists() || file.delete()
    }

    fun importFromUri(context: Context, uri: Uri): Result<String> = runCatching {
        val displayName = resolveDisplayName(context, uri) ?: "imported_key"
        val bytes = context.contentResolver.openInputStream(uri)?.use { stream ->
            val buf = ByteArray(MAX_KEY_BYTES + 1)
            var total = 0
            while (total < buf.size) {
                val read = stream.read(buf, total, buf.size - total)
                if (read <= 0) break
                total += read
            }
            if (total > MAX_KEY_BYTES) {
                error(context.getString(R.string.ssh_key_file_too_large))
            }
            buf.copyOf(total)
        } ?: error(context.getString(R.string.ssh_key_open_failed))

        val content = bytes.toString(Charsets.UTF_8)
        saveKeyContent(context, displayName, content)
    }

    fun importFromText(context: Context, name: String, pemText: String): Result<String> =
        runCatching {
            saveKeyContent(context, name, pemText)
        }

    private fun saveKeyContent(context: Context, rawName: String, content: String): String {
        val trimmed = content.trim()
        require(trimmed.isNotEmpty()) { context.getString(R.string.ssh_key_content_required) }
        require(trimmed.contains("PRIVATE KEY")) {
            context.getString(R.string.ssh_key_invalid_format)
        }
        val safeName = sanitizeName(rawName.ifBlank { "id_key" })
        val out = File(identitiesDir(context), safeName)
        val pubCompanion = File(identitiesDir(context), "$safeName.pub")
        if (pubCompanion.isFile) pubCompanion.delete()
        out.writeText(trimmed + "\n", Charsets.UTF_8)
        out.setReadable(false, false)
        out.setWritable(false, false)
        out.setExecutable(false, false)
        out.setReadable(true, true)
        out.setWritable(true, true)
        return safeName
    }

    private fun sanitizeName(raw: String): String {
        val cleaned = raw.trim().replace(Regex("[^A-Za-z0-9._-]"), "_")
        return cleaned.trim('.', '_').ifEmpty { "id_key" }.take(64)
    }

    private fun resolveDisplayName(context: Context, uri: Uri): String? =
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
        }.getOrNull()
}
