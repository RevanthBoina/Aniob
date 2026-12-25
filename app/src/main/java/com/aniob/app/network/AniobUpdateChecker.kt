package com.aniob.app.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.URI
import java.net.URISyntaxException
import java.util.Locale

/**
 * In-app update checker using the GitHub Releases API for this repository.
 *
 * Strictly read-only metadata lookup: validates every download and checksum URL against HTTPS and
 * GitHub release hosts before returning it to the installer.
 */
object AniobUpdateChecker {

    private const val GITHUB_REPO = "RevanthBoina/Aniob"
    private const val RELEASES_API_URL = "https://api.github.com/repos/$GITHUB_REPO/releases/latest"
    private const val USER_AGENT = "Aniob-Agent/1.0 (Android; ARM64-v8a)"
    private const val MAX_JSON_BYTES = 1024 * 1024
    private const val MAX_CHECKSUM_BYTES = 128 * 1024

    private val ALLOWED_DOWNLOAD_HOSTS = setOf(
        "github.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com"
    )

    private val SHA256_HEX_REGEX = Regex("^[0-9a-fA-F]{64}$")
    private val UNSAFE_FILENAME_CHARS = Regex("[^A-Za-z0-9._-]")

    data class UpdateInfo(
        val isUpdateAvailable: Boolean,
        val latestVersion: String,
        val downloadUrl: String? = null,
        val apkFileName: String? = null,
        val apkSizeBytes: Long? = null,
        val expectedSha256: String? = null,
        val checksumUrl: String? = null,
        val releasePageUrl: String? = null,
        val releaseNotes: String? = null,
        val errorMessage: String? = null
    ) {
        val canInstallInApp: Boolean
            get() = isUpdateAvailable && !downloadUrl.isNullOrBlank() && !apkFileName.isNullOrBlank()
    }

    suspend fun checkForUpdate(currentVersion: String): UpdateInfo = withContext(Dispatchers.IO) {
        try {
            val request = Request.Builder()
                .url(RELEASES_API_URL)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/vnd.github+json")
                .build()

            AniobHttpClientSingleton.client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext UpdateInfo(
                        isUpdateAvailable = false,
                        latestVersion = currentVersion,
                        errorMessage = "Could not check releases (HTTP ${response.code})."
                    )
                }

                val body = response.body?.string().orEmpty()
                if (body.length > MAX_JSON_BYTES) {
                    return@withContext UpdateInfo(
                        isUpdateAvailable = false,
                        latestVersion = currentVersion,
                        errorMessage = "Unexpectedly large release response."
                    )
                }

                parseLatestReleaseJson(body, currentVersion)
            }
        } catch (_: IOException) {
            UpdateInfo(
                isUpdateAvailable = false,
                latestVersion = currentVersion,
                errorMessage = "Network error while checking for updates."
            )
        } catch (_: IllegalArgumentException) {
            UpdateInfo(
                isUpdateAvailable = false,
                latestVersion = currentVersion,
                errorMessage = "Invalid update response."
            )
        }
    }

    suspend fun fetchExpectedSha256(checksumUrl: String, apkFileName: String): String? =
        withContext(Dispatchers.IO) {
            if (!isAllowedDownloadUrl(checksumUrl)) return@withContext null
            try {
                val request = Request.Builder()
                    .url(checksumUrl)
                    .header("User-Agent", USER_AGENT)
                    .build()

                AniobHttpClientSingleton.client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@withContext null
                    val finalUrl = response.request.url.toString()
                    if (!isAllowedDownloadUrl(finalUrl)) return@withContext null
                    val text = response.body?.string().orEmpty()
                    if (text.length > MAX_CHECKSUM_BYTES) return@withContext null
                    parseChecksumForFile(text, apkFileName)
                }
            } catch (_: IOException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
        }

    internal fun parseLatestReleaseJson(body: String, currentVersion: String): UpdateInfo {
        return try {
            val root = JSONObject(body)
            if (root.optBoolean("draft", false) || root.optBoolean("prerelease", false)) {
                return UpdateInfo(isUpdateAvailable = false, latestVersion = currentVersion)
            }

            val tagName = root.optString("tag_name", "").trim()
            if (tagName.isEmpty()) {
                return UpdateInfo(
                    isUpdateAvailable = false,
                    latestVersion = currentVersion,
                    errorMessage = "Release metadata is missing a version tag."
                )
            }

            val releasePageUrl = root.optString("html_url", "").trim()
                .takeIf { isAllowedDownloadUrl(it) }
            val releaseNotes = root.optString("body", "").trim()
                .takeIf { it.isNotEmpty() }
                ?.take(600)

            val assets = root.optJSONArray("assets")
            var chosenApkName: String? = null
            var chosenApkUrl: String? = null
            var chosenApkSize: Long? = null
            var chosenApkDigest: String? = null
            var checksumUrl: String? = null

            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val asset = assets.optJSONObject(i) ?: continue
                    val rawName = asset.optString("name", "").trim()
                    val url = asset.optString("browser_download_url", "").trim()
                    if (rawName.isEmpty() || !isAllowedDownloadUrl(url)) continue

                    val lowerName = rawName.lowercase(Locale.ROOT)
                    if (lowerName == "checksums.txt") {
                        checksumUrl = url
                        continue
                    }

                    if (!lowerName.endsWith(".apk")) continue
                    val isBetterChoice = chosenApkName == null ||
                        (chosenApkName.lowercase(Locale.ROOT).contains("unsigned") && !lowerName.contains("unsigned")) ||
                        (chosenApkName.lowercase(Locale.ROOT).contains("debug") && !lowerName.contains("debug"))
                    if (isBetterChoice) {
                        chosenApkName = rawName
                        chosenApkUrl = url
                        chosenApkSize = asset.optLong("size", -1L).takeIf { it > 0L }
                        chosenApkDigest = parseGitHubDigest(asset.optString("digest", ""))
                    }
                }
            }

            val isNewer = isVersionNewer(tagName, currentVersion)
            UpdateInfo(
                isUpdateAvailable = isNewer,
                latestVersion = tagName,
                downloadUrl = chosenApkUrl,
                apkFileName = chosenApkName?.let(::sanitizeApkFileName),
                apkSizeBytes = chosenApkSize,
                expectedSha256 = chosenApkDigest,
                checksumUrl = checksumUrl,
                releasePageUrl = releasePageUrl,
                releaseNotes = releaseNotes ?: "Release $tagName"
            )
        } catch (_: JSONException) {
            UpdateInfo(
                isUpdateAvailable = false,
                latestVersion = currentVersion,
                errorMessage = "Could not read release information."
            )
        }
    }

    internal fun parseGitHubDigest(rawDigest: String): String? {
        val trimmed = rawDigest.trim()
        if (!trimmed.startsWith("sha256:", ignoreCase = true)) return null
        val hex = trimmed.substringAfter(':').trim()
        return hex.lowercase(Locale.ROOT).takeIf { SHA256_HEX_REGEX.matches(it) }
    }

    internal fun parseChecksumForFile(checksumsText: String, targetFileName: String): String? {
        val safeTarget = sanitizeApkFileName(targetFileName).lowercase(Locale.ROOT)
        for (rawLine in checksumsText.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            val parts = line.split(Regex("\\s+"), limit = 2)
            if (parts.size != 2) continue
            val hash = parts[0].trim()
            val fileToken = parts[1].trim().removePrefix("*").substringAfterLast('/')
            if (!SHA256_HEX_REGEX.matches(hash)) continue
            if (fileToken.lowercase(Locale.ROOT) == safeTarget ||
                sanitizeApkFileName(fileToken).lowercase(Locale.ROOT) == safeTarget
            ) {
                return hash.lowercase(Locale.ROOT)
            }
        }
        return null
    }

    internal fun isAllowedDownloadUrl(rawUrl: String): Boolean {
        if (rawUrl.isBlank()) return false
        return try {
            val uri = URI(rawUrl)
            val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
            val host = uri.host?.lowercase(Locale.ROOT) ?: return false
            scheme == "https" && uri.userInfo == null && host in ALLOWED_DOWNLOAD_HOSTS
        } catch (_: URISyntaxException) {
            false
        }
    }

    internal fun sanitizeApkFileName(rawName: String): String {
        val base = rawName.substringAfterLast('/').substringAfterLast('\\')
            .replace("..", "")
            .replace(UNSAFE_FILENAME_CHARS, "_")
            .trim('_')
        val normalized = if (base.lowercase(Locale.ROOT).endsWith(".apk")) base else "${base.ifEmpty { "aniob-update" }}.apk"
        return normalized.take(120)
    }

    internal fun isVersionNewer(candidate: String, current: String): Boolean {
        val candParts = candidate.trimStart('v', 'V').substringBefore('-').split('.').mapNotNull { it.toIntOrNull() }
        val currParts = current.trimStart('v', 'V').substringBefore('-').split('.').mapNotNull { it.toIntOrNull() }
        if (candParts.isEmpty() || currParts.isEmpty()) {
            return candidate.trimStart('v', 'V') != current.trimStart('v', 'V')
        }
        val maxLen = maxOf(candParts.size, currParts.size)
        for (i in 0 until maxLen) {
            val c = candParts.getOrElse(i) { 0 }
            val cur = currParts.getOrElse(i) { 0 }
            if (c != cur) return c > cur
        }
        return false
    }
}
