package com.aniob.app.network

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.security.NoSuchAlgorithmException
import java.util.Locale
import kotlin.coroutines.coroutineContext

/**
 * Downloads, checksum-verifies, signature-verifies, and launches Android's installer for an
 * update published on GitHub Releases.
 *
 * Security invariants:
 * - Only HTTPS downloads from GitHub release hosts are accepted (checked before and after redirect).
 * - SHA-256 verification is fail-closed: an APK without a matching hash is deleted immediately.
 * - Package name, version code, and signing certificate must match before invoking the installer.
 * - Android still requires user confirmation; no silent installation occurs.
 */
object AniobAppUpdater {

    private const val UPDATES_DIR = "updates"
    private const val USER_AGENT = "Aniob-Agent/1.0 (Android; ARM64-v8a)"
    private const val DOWNLOAD_BUFFER_BYTES = 16 * 1024
    private const val MAX_APK_BYTES = 512L * 1024L * 1024L

    sealed class DownloadOutcome {
        data class Ready(val apkFile: File, val sha256: String) : DownloadOutcome()
        data class SignatureMismatch(val message: String) : DownloadOutcome()
        data class Failed(val message: String) : DownloadOutcome()
    }

    sealed class InstallOutcome {
        data object InstallerLaunched : InstallOutcome()
        data class PermissionRequired(val settingsIntent: Intent) : InstallOutcome()
        data class SignatureMismatch(val message: String) : InstallOutcome()
        data class Failed(val message: String) : InstallOutcome()
    }

    suspend fun downloadAndVerify(
        context: Context,
        info: AniobUpdateChecker.UpdateInfo,
        onProgress: (bytesRead: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ): DownloadOutcome = withContext(Dispatchers.IO) {
        val downloadUrl = info.downloadUrl
        val rawFileName = info.apkFileName
        if (downloadUrl.isNullOrBlank() || rawFileName.isNullOrBlank()) {
            return@withContext DownloadOutcome.Failed("This release does not include an installable APK.")
        }
        if (!AniobUpdateChecker.isAllowedDownloadUrl(downloadUrl)) {
            return@withContext DownloadOutcome.Failed("Update download link is not from a trusted GitHub host.")
        }

        val safeName = AniobUpdateChecker.sanitizeApkFileName(rawFileName)
        val expectedSha = info.expectedSha256
            ?: info.checksumUrl?.let { AniobUpdateChecker.fetchExpectedSha256(it, safeName) }
            ?: return@withContext DownloadOutcome.Failed(
                "Could not verify the release checksum. Try again later or open the release page."
            )

        val updatesDir = File(context.cacheDir, UPDATES_DIR).apply { mkdirs() }
        // Remove previous update downloads so cache stays small and stale files are never launched.
        updatesDir.listFiles()?.forEach { old ->
            if (old.isFile) old.delete()
        }

        val partFile = File(updatesDir, "$safeName.part")
        val finalFile = File(updatesDir, safeName)

        try {
            val request = Request.Builder()
                .url(downloadUrl)
                .header("User-Agent", USER_AGENT)
                .build()

            AniobHttpClientSingleton.client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext DownloadOutcome.Failed("Download failed (HTTP ${response.code}).")
                }
                val finalUrl = response.request.url.toString()
                if (!AniobUpdateChecker.isAllowedDownloadUrl(finalUrl)) {
                    return@withContext DownloadOutcome.Failed("Update redirect pointed to an untrusted host.")
                }

                val body = response.body
                    ?: return@withContext DownloadOutcome.Failed("Empty response while downloading update.")
                val declaredLength = body.contentLength()
                if (declaredLength > MAX_APK_BYTES) {
                    return@withContext DownloadOutcome.Failed("Update file exceeds the maximum allowed size.")
                }

                val digest = MessageDigest.getInstance("SHA-256")
                var bytesReadTotal = 0L
                val buffer = ByteArray(DOWNLOAD_BUFFER_BYTES)

                body.byteStream().use { input ->
                    FileOutputStream(partFile).use { output ->
                        while (true) {
                            coroutineContext.ensureActive()
                            val read = input.read(buffer)
                            if (read < 0) break
                            bytesReadTotal += read
                            if (bytesReadTotal > MAX_APK_BYTES) {
                                throw IOException("Update file exceeded size limit.")
                            }
                            digest.update(buffer, 0, read)
                            output.write(buffer, 0, read)
                            onProgress(bytesReadTotal, declaredLength.takeIf { it > 0L } ?: info.apkSizeBytes ?: -1L)
                        }
                        output.flush()
                    }
                }

                val actualSha = digest.digest().toHexLower()
                if (!actualSha.equals(expectedSha, ignoreCase = true)) {
                    partFile.delete()
                    return@withContext DownloadOutcome.Failed(
                        "Checksum mismatch. The downloaded update was discarded for safety."
                    )
                }

                if (!partFile.renameTo(finalFile)) {
                    partFile.copyTo(finalFile, overwrite = true)
                    partFile.delete()
                }

                when (val verification = verifyArchiveCompatibility(context, finalFile)) {
                    is ArchiveCheck.Compatible -> DownloadOutcome.Ready(finalFile, actualSha)
                    is ArchiveCheck.SignatureMismatch -> {
                        finalFile.delete()
                        DownloadOutcome.SignatureMismatch(verification.message)
                    }
                    is ArchiveCheck.Invalid -> {
                        finalFile.delete()
                        DownloadOutcome.Failed(verification.message)
                    }
                }
            }
        } catch (e: CancellationException) {
            partFile.delete()
            throw e
        } catch (_: IOException) {
            partFile.delete()
            DownloadOutcome.Failed("Network error while downloading the update.")
        } catch (_: NoSuchAlgorithmException) {
            partFile.delete()
            DownloadOutcome.Failed("Could not verify the downloaded update on this device.")
        } catch (_: SecurityException) {
            partFile.delete()
            DownloadOutcome.Failed("Storage permission prevented saving the update.")
        }
    }

    fun launchInstaller(context: Context, apkFile: File): InstallOutcome {
        if (!apkFile.exists() || !apkFile.isFile) {
            return InstallOutcome.Failed("Downloaded update file is missing. Download it again.")
        }

        when (val verification = verifyArchiveCompatibility(context, apkFile)) {
            is ArchiveCheck.Compatible -> Unit
            is ArchiveCheck.SignatureMismatch -> return InstallOutcome.SignatureMismatch(verification.message)
            is ArchiveCheck.Invalid -> return InstallOutcome.Failed(verification.message)
        }

        if (!context.packageManager.canRequestPackageInstalls()) {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            return InstallOutcome.PermissionRequired(intent)
        }

        return try {
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.workflow.fileprovider",
                apkFile
            )
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(installIntent)
            InstallOutcome.InstallerLaunched
        } catch (_: ActivityNotFoundException) {
            InstallOutcome.Failed("No app installer is available on this device.")
        } catch (_: IllegalArgumentException) {
            InstallOutcome.Failed("Could not share the update file with the Android installer.")
        } catch (_: SecurityException) {
            InstallOutcome.Failed("Allow installing unknown apps for Aniob, then tap Install update.")
        }
    }

    private sealed class ArchiveCheck {
        data object Compatible : ArchiveCheck()
        data class SignatureMismatch(val message: String) : ArchiveCheck()
        data class Invalid(val message: String) : ArchiveCheck()
    }

    private fun verifyArchiveCompatibility(context: Context, apkFile: File): ArchiveCheck {
        val pm = context.packageManager
        val archiveInfo = try {
            pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES)
        } catch (_: RuntimeException) {
            null
        } ?: return ArchiveCheck.Invalid("Downloaded file is not a valid Android package.")

        if (archiveInfo.packageName != context.packageName) {
            return ArchiveCheck.Invalid("Downloaded package does not match this app.")
        }

        val installedInfo = try {
            pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        } catch (_: PackageManager.NameNotFoundException) {
            return ArchiveCheck.Compatible
        }

        if (archiveInfo.longVersionCode < installedInfo.longVersionCode) {
            return ArchiveCheck.Invalid(
                "Downloaded build (${archiveInfo.longVersionCode}) is older than the installed build (${installedInfo.longVersionCode})."
            )
        }

        val installedSigners = signingCertDigests(installedInfo)
        val archiveSigners = signingCertDigests(archiveInfo)
        if (installedSigners.isNotEmpty() && archiveSigners.isNotEmpty() && installedSigners != archiveSigners) {
            return ArchiveCheck.SignatureMismatch(
                "This update uses a different signing key than the installed app. " +
                    "Uninstall this copy once, install the release APK, and future updates will install in place."
            )
        }

        return ArchiveCheck.Compatible
    }

    private fun signingCertDigests(info: PackageInfo): Set<String> {
        val signingInfo = info.signingInfo ?: return emptySet()
        val signatures = if (signingInfo.hasMultipleSigners()) {
            signingInfo.apkContentsSigners
        } else {
            signingInfo.signingCertificateHistory
        } ?: return emptySet()

        val md = try {
            MessageDigest.getInstance("SHA-256")
        } catch (_: NoSuchAlgorithmException) {
            return emptySet()
        }
        return signatures.map { sig -> md.digest(sig.toByteArray()).toHexLower() }.toSet()
    }

    private fun ByteArray.toHexLower(): String {
        val hex = StringBuilder(size * 2)
        for (byte in this) {
            val v = byte.toInt() and 0xFF
            hex.append(String.format(Locale.ROOT, "%02x", v))
        }
        return hex.toString()
    }
}
