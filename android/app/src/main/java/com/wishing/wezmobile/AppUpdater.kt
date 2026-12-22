package com.wishing.wezmobile

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

internal object AppUpdater {
    const val LATEST_RELEASE_API =
        "https://api.github.com/repos/Wishing/WezMobile/releases/latest"
    const val RELEASES_PAGE_URL =
        "https://github.com/Wishing/WezMobile/releases"
    private const val PREFS_NAME = "app_updater"
    private const val KEY_LAST_CHECK_MS = "last_check_ms"
    private const val KEY_IGNORED_VERSION = "ignored_version"
    private const val KEY_VERIFIED_APK_NAME = "verified_apk_name"
    private const val KEY_VERIFIED_VERSION = "verified_version"
    private const val KEY_RESUME_AFTER_PERMISSION = "resume_install_after_permission"
    private const val CHECK_INTERVAL_MS = 24L * 60L * 60L * 1000L
    private const val UPDATES_DIR = "updates"
    private const val USER_AGENT = "WezMobile"
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 30_000
    private const val MAX_REDIRECTS = 5
    private const val PROGRESS_UPDATE_INTERVAL_MS = 100L

    data class ReleaseInfo(
        val tagName: String,
        val version: String,
        val notes: String,
        val htmlUrl: String,
        val apkName: String,
        val apkUrl: String,
        val sha256Url: String?,
    )

    data class DownloadedUpdate(
        val version: String,
        val tagName: String,
        val apkFile: File,
        val sizeBytes: Long,
    )

    fun getDownloadedUpdate(context: Context): DownloadedUpdate? {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val verifiedName = prefs.getString(KEY_VERIFIED_APK_NAME, null) ?: return null
        val verifiedVersion = prefs.getString(KEY_VERIFIED_VERSION, null) ?: return null
        if (!isNewerVersion(verifiedVersion, appVersionName(context))) return null
        val apkFile = File(File(context.cacheDir, UPDATES_DIR), verifiedName)
        if (!apkFile.isFile || apkFile.length() <= 0L) return null
        return DownloadedUpdate(
            version = verifiedVersion,
            tagName = "v$verifiedVersion",
            apkFile = apkFile,
            sizeBytes = apkFile.length(),
        )
    }

    fun installDownloadedUpdate(activity: AppCompatActivity) {
        getDownloadedUpdate(activity)?.let { installApk(activity, it.apkFile) }
    }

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

    fun isNewerVersion(remote: String, current: String): Boolean {
        val remoteParts = parseSemVer(remote) ?: return false
        val currentParts = parseSemVer(current) ?: return false
        val maxLen = maxOf(remoteParts.size, currentParts.size)
        for (i in 0 until maxLen) {
            val r = remoteParts.getOrElse(i) { 0 }
            val c = currentParts.getOrElse(i) { 0 }
            if (r != c) return r > c
        }
        return false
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
    ): ReleaseInfo? {
        if (draft || prerelease) return null
        val trimmedTag = tagName.trim()
        if (trimmedTag.isEmpty()) return null
        val version = trimmedTag.removePrefix("v").removePrefix("V").trim()
        if (version.isEmpty()) return null
        val safeHtmlUrl = htmlUrl.trim().ifEmpty { RELEASES_PAGE_URL }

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
        return ReleaseInfo(
            tagName = trimmedTag,
            version = version,
            notes = notes.trim(),
            htmlUrl = safeHtmlUrl,
            apkName = apkName,
            apkUrl = apkUrl,
            sha256Url = sha256Url,
        )
    }

    fun parseLatestReleaseJson(jsonText: String): ReleaseInfo? {
        val root = JSONObject(jsonText)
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

    fun cleanupCachedApks(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val verifiedName = prefs.getString(KEY_VERIFIED_APK_NAME, null)
        val verifiedVersion = prefs.getString(KEY_VERIFIED_VERSION, null)
        val keepVerified = !verifiedName.isNullOrBlank() &&
            !verifiedVersion.isNullOrBlank() &&
            isNewerVersion(verifiedVersion, appVersionName(context))
        if (!keepVerified && (verifiedName != null || verifiedVersion != null)) {
            prefs.edit()
                .remove(KEY_VERIFIED_APK_NAME)
                .remove(KEY_VERIFIED_VERSION)
                .remove(KEY_RESUME_AFTER_PERMISSION)
                .apply()
        }
        val dir = File(context.cacheDir, UPDATES_DIR)
        if (!dir.exists()) return
        thread(name = "updater-cleanup", isDaemon = true) {
            dir.listFiles()?.forEach { file ->
                if (file.isFile && !(keepVerified && file.name == verifiedName)) {
                    runCatching { file.delete() }
                }
            }
        }
    }

    fun resumePendingInstall(activity: AppCompatActivity) {
        val prefs = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_RESUME_AFTER_PERMISSION, false)) return
        val verifiedName = prefs.getString(KEY_VERIFIED_APK_NAME, null)
        val verifiedVersion = prefs.getString(KEY_VERIFIED_VERSION, null)
        if (verifiedName.isNullOrBlank() || verifiedVersion.isNullOrBlank() ||
            !isNewerVersion(verifiedVersion, appVersionName(activity))
        ) {
            prefs.edit()
                .remove(KEY_VERIFIED_APK_NAME)
                .remove(KEY_VERIFIED_VERSION)
                .remove(KEY_RESUME_AFTER_PERMISSION)
                .apply()
            return
        }
        val apkFile = File(File(activity.cacheDir, UPDATES_DIR), verifiedName)
        if (!apkFile.isFile || apkFile.length() <= 0L) {
            prefs.edit()
                .remove(KEY_VERIFIED_APK_NAME)
                .remove(KEY_VERIFIED_VERSION)
                .remove(KEY_RESUME_AFTER_PERMISSION)
                .apply()
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !activity.packageManager.canRequestPackageInstalls()
        ) {
            return
        }
        prefs.edit().putBoolean(KEY_RESUME_AFTER_PERMISSION, false).apply()
        launchInstallerIntent(activity, apkFile)
    }

    fun checkForUpdate(
        activity: AppCompatActivity,
        manual: Boolean,
        onStateChanged: (() -> Unit)? = null,
    ) {
        val prefs = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (!manual) {
            val lastCheck = prefs.getLong(KEY_LAST_CHECK_MS, 0L)
            if (now - lastCheck < CHECK_INTERVAL_MS) return
        }
        prefs.edit().putLong(KEY_LAST_CHECK_MS, now).apply()

        val currentVersion = appVersionName(activity)
        val checkingDialog = if (manual) {
            MaterialAlertDialogBuilder(activity)
                .setMessage(R.string.update_checking)
                .setCancelable(false)
                .create()
                .also { it.show() }
        } else {
            null
        }

        thread(name = "updater-check", isDaemon = true) {
            val result = runCatching {
                val json = fetchText(LATEST_RELEASE_API, acceptHeader = "application/vnd.github+json")
                parseLatestReleaseJson(json)
            }
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                checkingDialog?.dismiss()
                result.onSuccess { release ->
                    if (release != null && isNewerVersion(release.version, currentVersion)) {
                        val ignoredVersion = prefs.getString(KEY_IGNORED_VERSION, null)
                        if (manual || ignoredVersion != release.version) {
                            showUpdateDialog(activity, release, currentVersion, manual, onStateChanged)
                        }
                    } else if (manual) {
                        MaterialAlertDialogBuilder(activity)
                            .setTitle(R.string.update_up_to_date_title)
                            .setMessage(activity.getString(R.string.update_up_to_date_message, currentVersion))
                            .setPositiveButton(android.R.string.ok, null)
                            .setNeutralButton(R.string.update_open_github) { _, _ ->
                                openUrl(activity, RELEASES_PAGE_URL)
                            }
                            .show()
                    }
                }.onFailure { error ->
                    if (manual) {
                        MaterialAlertDialogBuilder(activity)
                            .setTitle(R.string.update_check_failed_title)
                            .setMessage(error.message ?: activity.getString(R.string.ssh_key_unknown_error))
                            .setPositiveButton(android.R.string.ok, null)
                            .setNeutralButton(R.string.update_open_github) { _, _ ->
                                openUrl(activity, RELEASES_PAGE_URL)
                            }
                            .show()
                    }
                }
            }
        }
    }

    fun formatReleaseNotesForDialog(raw: String): String {
        val cleanedLines = raw.lineSequence().map { rawLine ->
            var line = rawLine.trimEnd()
            val trimmed = line.trim()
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

    private fun showUpdateDialog(
        activity: AppCompatActivity,
        release: ReleaseInfo,
        currentVersion: String,
        manual: Boolean,
        onStateChanged: (() -> Unit)? = null,
    ) {
        val density = activity.resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()
        val maxLogHeightPx = minOf(
            dp(300),
            (activity.resources.displayMetrics.heightPixels * 0.42f).toInt().coerceAtLeast(dp(160)),
        )

        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(
                TextView(activity).apply {
                    text = activity.getString(R.string.update_version_transition, currentVersion, release.tagName)
                    textSize = 12.5f
                    typeface = android.graphics.Typeface.create(
                        android.graphics.Typeface.MONOSPACE,
                        android.graphics.Typeface.BOLD,
                    )
                    setTextColor(TerminalTheme.CYAN)
                    isSingleLine = true
                    ellipsize = android.text.TextUtils.TruncateAt.END
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(8)
                },
            )
            addView(
                TextView(activity).apply {
                    text = "GitHub ↗"
                    textSize = 11.5f
                    typeface = android.graphics.Typeface.MONOSPACE
                    setTextColor(TerminalTheme.INK_MUTED)
                    setPadding(dp(10), dp(5), dp(10), dp(5))
                    background = TerminalTheme.borderedBoxBackground(
                        activity,
                        fillColor = TerminalTheme.CANVAS,
                        strokeColor = TerminalTheme.BORDER,
                        radiusDp = 6f,
                    )
                    setOnClickListener { openUrl(activity, release.htmlUrl) }
                },
            )
        }

        val messageView = TextView(activity).apply {
            val formattedNotes = formatReleaseNotesForDialog(release.notes)
            text = formattedNotes.ifBlank {
                activity.getString(R.string.update_no_release_notes)
            }
            textSize = 13f
            setTextColor(TerminalTheme.INK_PRIMARY)
            setLineSpacing(0f, 1.3f)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        val scroll = object : ScrollView(activity) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val mode = android.view.View.MeasureSpec.getMode(heightMeasureSpec)
                val size = android.view.View.MeasureSpec.getSize(heightMeasureSpec)
                val clamped = if (mode == android.view.View.MeasureSpec.UNSPECIFIED || size > maxLogHeightPx) {
                    android.view.View.MeasureSpec.makeMeasureSpec(maxLogHeightPx, android.view.View.MeasureSpec.AT_MOST)
                } else {
                    heightMeasureSpec
                }
                super.onMeasure(widthMeasureSpec, clamped)
            }
        }.apply {
            background = TerminalTheme.borderedBoxBackground(
                activity,
                fillColor = TerminalTheme.CANVAS,
                strokeColor = TerminalTheme.BORDER,
                radiusDp = 10f,
            )
            isVerticalScrollBarEnabled = true
            isScrollbarFadingEnabled = false
            clipToPadding = false
            addView(
                messageView,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
            addView(
                headerRow,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(10) },
            )
            addView(
                scroll,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }

        val builder = MaterialAlertDialogBuilder(activity)
            .setTitle(activity.getString(R.string.update_available_title, release.tagName))
            .setView(root)
            .setPositiveButton(R.string.update_now) { _, _ ->
                downloadAndInstall(activity, release, onStateChanged)
            }
            .setNegativeButton(R.string.update_later, null)
        if (!manual) {
            builder.setNeutralButton(R.string.update_ignore_version) { _, _ ->
                activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putString(KEY_IGNORED_VERSION, release.version)
                    .apply()
            }
        }
        builder.show()
    }

    private fun downloadAndInstall(
        activity: AppCompatActivity,
        release: ReleaseInfo,
        onStateChanged: (() -> Unit)? = null,
    ) {
        val prefs = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val cachedFile = File(File(activity.cacheDir, UPDATES_DIR), release.apkName)
        val hasVerifiedCache = cachedFile.isFile &&
            cachedFile.length() > 0L &&
            prefs.getString(KEY_VERIFIED_APK_NAME, null) == release.apkName &&
            prefs.getString(KEY_VERIFIED_VERSION, null) == release.version
        if (hasVerifiedCache) {
            installApk(activity, cachedFile)
            return
        }

        val density = activity.resources.displayMetrics.density
        val pad = (20 * density).toInt()
        val progressBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            max = 100
        }
        val statusView = TextView(activity).apply {
            text = activity.getString(R.string.update_download_progress_unknown, 0.0)
            textSize = 13f
            setPadding(0, (8 * density).toInt(), 0, 0)
        }
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (12 * density).toInt(), pad, (4 * density).toInt())
            addView(
                progressBar,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
            addView(statusView)
        }

        val cancelled = AtomicBoolean(false)
        val dialog: AlertDialog = MaterialAlertDialogBuilder(activity)
            .setTitle(activity.getString(R.string.update_downloading_title, release.tagName))
            .setView(container)
            .setCancelable(false)
            .setNegativeButton(android.R.string.cancel) { _, _ -> cancelled.set(true) }
            .setNeutralButton(R.string.update_open_github) { _, _ ->
                cancelled.set(true)
                openUrl(activity, release.htmlUrl)
            }
            .create()
        dialog.show()

        thread(name = "updater-download", isDaemon = true) {
            val updatesDir = File(activity.cacheDir, UPDATES_DIR).apply { mkdirs() }
            val partFile = File(updatesDir, "${release.apkName}.part")
            val finalFile = File(updatesDir, release.apkName)
            var connection: HttpURLConnection? = null
            try {
                connection = openConnectionFollowingRedirects(release.apkUrl)
                val totalBytes = connection.contentLengthLong
                val digest = MessageDigest.getInstance("SHA-256")
                var downloadedBytes = 0L
                var lastUiUpdateMs = 0L

                connection.inputStream.use { input ->
                    FileOutputStream(partFile).use { output ->
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            if (cancelled.get()) {
                                partFile.delete()
                                return@thread
                            }
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            digest.update(buffer, 0, read)
                            downloadedBytes += read
                            val nowMs = System.currentTimeMillis()
                            if (nowMs - lastUiUpdateMs >= PROGRESS_UPDATE_INTERVAL_MS) {
                                lastUiUpdateMs = nowMs
                                val downloadedSnap = downloadedBytes
                                activity.runOnUiThread {
                                    if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                                    val downloadedMb = downloadedSnap / (1024.0 * 1024.0)
                                    if (totalBytes > 0L) {
                                        val percent = ((downloadedSnap * 100L) / totalBytes).toInt().coerceIn(0, 100)
                                        val totalMb = totalBytes / (1024.0 * 1024.0)
                                        progressBar.isIndeterminate = false
                                        progressBar.progress = percent
                                        statusView.text = activity.getString(
                                            R.string.update_download_progress,
                                            percent,
                                            downloadedMb,
                                            totalMb,
                                        )
                                    } else {
                                        statusView.text = activity.getString(
                                            R.string.update_download_progress_unknown,
                                            downloadedMb,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                if (cancelled.get()) {
                    partFile.delete()
                    return@thread
                }

                if (release.sha256Url != null) {
                    activity.runOnUiThread {
                        if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                        progressBar.isIndeterminate = true
                        statusView.setText(R.string.update_verifying_sha256)
                    }
                    val expectedRaw = fetchText(release.sha256Url)
                    val expected = parseExpectedSha256(expectedRaw)
                    val actual = digest.digest().joinToString("") { byte -> "%02x".format(byte) }
                    if (expected == null || !expected.equals(actual, ignoreCase = true)) {
                        partFile.delete()
                        activity.runOnUiThread {
                            if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                            dialog.dismiss()
                            MaterialAlertDialogBuilder(activity)
                                .setTitle(R.string.update_download_failed_title)
                                .setMessage(R.string.update_checksum_mismatch)
                                .setPositiveButton(android.R.string.ok, null)
                                .setNeutralButton(R.string.update_open_github) { _, _ ->
                                    openUrl(activity, release.htmlUrl)
                                }
                                .show()
                        }
                        return@thread
                    }
                }

                if (finalFile.exists()) finalFile.delete()
                if (!partFile.renameTo(finalFile)) {
                    throw IllegalStateException("Failed to move downloaded APK into cache.")
                }
                prefs.edit()
                    .putString(KEY_VERIFIED_APK_NAME, release.apkName)
                    .putString(KEY_VERIFIED_VERSION, release.version)
                    .apply()

                activity.runOnUiThread {
                    if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                    onStateChanged?.invoke()
                    dialog.dismiss()
                    installApk(activity, finalFile)
                }
            } catch (error: Throwable) {
                partFile.delete()
                if (cancelled.get()) return@thread
                activity.runOnUiThread {
                    if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                    dialog.dismiss()
                    MaterialAlertDialogBuilder(activity)
                        .setTitle(R.string.update_download_failed_title)
                        .setMessage(error.message ?: activity.getString(R.string.ssh_key_unknown_error))
                        .setPositiveButton(android.R.string.ok, null)
                        .setNeutralButton(R.string.update_open_github) { _, _ ->
                            openUrl(activity, release.htmlUrl)
                        }
                        .show()
                }
            } finally {
                connection?.disconnect()
            }
        }
    }

    private fun installApk(activity: AppCompatActivity, apkFile: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !activity.packageManager.canRequestPackageInstalls()
        ) {
            MaterialAlertDialogBuilder(activity)
                .setTitle(R.string.update_install_permission_title)
                .setMessage(R.string.update_install_permission_message)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.update_open_settings) { _, _ ->
                    activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                        .edit()
                        .putBoolean(KEY_RESUME_AFTER_PERMISSION, true)
                        .apply()
                    val intent = Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${activity.packageName}"),
                    )
                    activity.startActivity(intent)
                }
                .show()
            return
        }
        activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_RESUME_AFTER_PERMISSION, false)
            .apply()
        launchInstallerIntent(activity, apkFile)
    }

    private fun launchInstallerIntent(activity: AppCompatActivity, apkFile: File) {
        val uri = FileProvider.getUriForFile(
            activity,
            "${activity.packageName}.fileprovider",
            apkFile,
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        activity.startActivity(intent)
    }

    private fun fetchText(urlString: String, acceptHeader: String? = null): String {
        val connection = openConnectionFollowingRedirects(urlString, acceptHeader)
        return try {
            connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    private fun openConnectionFollowingRedirects(
        urlString: String,
        acceptHeader: String? = null,
    ): HttpURLConnection {
        var currentUrl = urlString
        repeat(MAX_REDIRECTS) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty("User-Agent", USER_AGENT)
                if (acceptHeader != null) setRequestProperty("Accept", acceptHeader)
            }
            val code = conn.responseCode
            if (code in 301..303 || code == 307 || code == 308) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) {
                    throw IllegalStateException("HTTP $code redirect missing Location header")
                }
                currentUrl = URL(URL(currentUrl), location).toString()
            } else if (code in 200..299) {
                return conn
            } else {
                conn.disconnect()
                throw IllegalStateException("HTTP $code")
            }
        }
        throw IllegalStateException("Too many redirects")
    }

    private fun appVersionName(context: Context): String = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "0.0.0"
    }.getOrDefault("0.0.0")

    private fun openUrl(activity: AppCompatActivity, url: String) {
        runCatching {
            activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }
    }
}
