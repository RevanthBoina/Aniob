package com.aniob.app.ui.screens

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.aniob.app.BuildConfig
import com.aniob.app.network.AniobAppUpdater
import com.aniob.app.network.AniobUpdateChecker
import com.aniob.app.ui.components.BannerKind
import com.aniob.app.ui.components.StatusBanner
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

@Composable
fun AniobAppUpdatesCard() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var checking by remember { mutableStateOf(false) }
    var downloading by remember { mutableStateOf(false) }
    var bytesDownloaded by remember { mutableLongStateOf(0L) }
    var totalBytes by remember { mutableLongStateOf(-1L) }
    var updateInfo by remember { mutableStateOf<AniobUpdateChecker.UpdateInfo?>(null) }
    var downloadedApk by remember { mutableStateOf<File?>(null) }
    var bannerKind by remember { mutableStateOf<BannerKind?>(null) }
    var bannerTitle by remember { mutableStateOf("") }
    var bannerBody by remember { mutableStateOf("") }
    var permissionIntent by remember { mutableStateOf<Intent?>(null) }

    fun handleInstallOutcome(outcome: AniobAppUpdater.InstallOutcome) {
        when (outcome) {
            AniobAppUpdater.InstallOutcome.InstallerLaunched -> {
                permissionIntent = null
                bannerKind = BannerKind.INFO
                bannerTitle = "Ready to update"
                bannerBody = "Confirm the Android update prompt to finish installing."
            }
            is AniobAppUpdater.InstallOutcome.PermissionRequired -> {
                permissionIntent = outcome.settingsIntent
                bannerKind = BannerKind.WARNING
                bannerTitle = "Allow app installs once"
                bannerBody = "Turn on \"Allow from this source\" for Aniob, then come back and tap Install update."
            }
            is AniobAppUpdater.InstallOutcome.SignatureMismatch -> {
                permissionIntent = null
                downloadedApk = null
                bannerKind = BannerKind.ERROR
                bannerTitle = "Different signing key"
                bannerBody = outcome.message
            }
            is AniobAppUpdater.InstallOutcome.Failed -> {
                permissionIntent = null
                bannerKind = BannerKind.ERROR
                bannerTitle = "Could not install update"
                bannerBody = outcome.message
            }
        }
    }

    Card(modifier = Modifier.fillMaxWidth().testTag("card_app_updates")) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = "App updates",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary
            )
            Text(
                text = "Installed: v${BuildConfig.VERSION_NAME} (build ${BuildConfig.VERSION_CODE})",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = "Updates are downloaded from GitHub Releases and checked against the release checksum and signing key before installing.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            val activeBanner = bannerKind
            if (activeBanner != null) {
                StatusBanner(
                    kind = activeBanner,
                    title = bannerTitle,
                    body = bannerBody,
                    modifier = Modifier.testTag("banner_update_status")
                )
            }

            if (downloading) {
                val fraction = if (totalBytes > 0L) {
                    (bytesDownloaded.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
                } else {
                    null
                }
                if (fraction != null) {
                    LinearProgressIndicator(
                        progress = { fraction },
                        modifier = Modifier.fillMaxWidth()
                    )
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                Text(
                    text = formatDownloadProgress(bytesDownloaded, totalBytes),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            val currentUpdate = updateInfo
            if (currentUpdate != null && currentUpdate.isUpdateAvailable) {
                val sizeLabel = currentUpdate.apkSizeBytes?.let { " (${formatBytes(it)})" }.orEmpty()
                Text(
                    text = "New version: ${currentUpdate.latestVersion}$sizeLabel",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold
                )
                currentUpdate.releaseNotes?.let { notes ->
                    Text(
                        text = notes,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedButton(
                    onClick = {
                        checking = true
                        permissionIntent = null
                        bannerKind = null
                        scope.launch {
                            val result = AniobUpdateChecker.checkForUpdate(BuildConfig.VERSION_NAME)
                            checking = false
                            updateInfo = result
                            downloadedApk = null
                            when {
                                !result.errorMessage.isNullOrBlank() -> {
                                    bannerKind = BannerKind.ERROR
                                    bannerTitle = "Update check failed"
                                    bannerBody = result.errorMessage
                                }
                                result.isUpdateAvailable && result.canInstallInApp -> {
                                    bannerKind = BannerKind.INFO
                                    bannerTitle = "Update available"
                                    bannerBody = "Version ${result.latestVersion} is ready to download and install."
                                }
                                result.isUpdateAvailable -> {
                                    bannerKind = BannerKind.WARNING
                                    bannerTitle = "Update available"
                                    bannerBody = "Version ${result.latestVersion} does not have an installable APK attached yet."
                                }
                                else -> {
                                    bannerKind = BannerKind.SUCCESS
                                    bannerTitle = "Up to date"
                                    bannerBody = "You are on the latest release."
                                }
                            }
                        }
                    },
                    enabled = !checking && !downloading,
                    modifier = Modifier.weight(1f).testTag("btn_check_updates")
                ) {
                    Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(if (checking) "Checking…" else "Check")
                }

                val pendingIntent = permissionIntent
                val cachedApk = downloadedApk
                when {
                    pendingIntent != null -> {
                        Button(
                            onClick = {
                                try {
                                    context.startActivity(pendingIntent)
                                    permissionIntent = null
                                } catch (_: ActivityNotFoundException) {
                                    bannerKind = BannerKind.ERROR
                                    bannerTitle = "Cannot open settings"
                                    bannerBody = "Open Settings > Apps > Aniob > Install unknown apps manually."
                                }
                            },
                            modifier = Modifier.weight(1f).testTag("btn_allow_update_install")
                        ) {
                            Icon(Icons.Default.SystemUpdate, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Allow installs")
                        }
                    }
                    cachedApk != null && cachedApk.exists() -> {
                        Button(
                            onClick = {
                                handleInstallOutcome(AniobAppUpdater.launchInstaller(context, cachedApk))
                            },
                            enabled = !downloading,
                            modifier = Modifier.weight(1f).testTag("btn_install_update")
                        ) {
                            Icon(Icons.Default.SystemUpdate, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Install update")
                        }
                    }
                    currentUpdate != null && currentUpdate.canInstallInApp -> {
                        Button(
                            onClick = {
                                downloading = true
                                bytesDownloaded = 0L
                                totalBytes = currentUpdate.apkSizeBytes ?: -1L
                                bannerKind = null
                                scope.launch {
                                    val outcome = AniobAppUpdater.downloadAndVerify(
                                        context = context,
                                        info = currentUpdate,
                                        onProgress = { read, total ->
                                            bytesDownloaded = read
                                            totalBytes = total
                                        }
                                    )
                                    downloading = false
                                    when (outcome) {
                                        is AniobAppUpdater.DownloadOutcome.Ready -> {
                                            downloadedApk = outcome.apkFile
                                            handleInstallOutcome(AniobAppUpdater.launchInstaller(context, outcome.apkFile))
                                        }
                                        is AniobAppUpdater.DownloadOutcome.SignatureMismatch -> {
                                            downloadedApk = null
                                            bannerKind = BannerKind.ERROR
                                            bannerTitle = "Different signing key"
                                            bannerBody = outcome.message
                                        }
                                        is AniobAppUpdater.DownloadOutcome.Failed -> {
                                            downloadedApk = null
                                            bannerKind = BannerKind.ERROR
                                            bannerTitle = "Download failed"
                                            bannerBody = outcome.message
                                        }
                                    }
                                }
                            },
                            enabled = !checking && !downloading,
                            modifier = Modifier.weight(1f).testTag("btn_download_update")
                        ) {
                            Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(if (downloading) "Downloading…" else "Download & install")
                        }
                    }
                }
            }

            val releaseUrl = currentUpdate?.releasePageUrl
            if (!releaseUrl.isNullOrBlank() && currentUpdate.isUpdateAvailable) {
                TextButton(
                    onClick = {
                        try {
                            context.startActivity(
                                Intent(Intent.ACTION_VIEW, Uri.parse(releaseUrl)).apply {
                                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                                }
                            )
                        } catch (_: ActivityNotFoundException) {
                            bannerKind = BannerKind.ERROR
                            bannerTitle = "No browser found"
                            bannerBody = "Could not open the release page on this device."
                        }
                    },
                    modifier = Modifier.align(Alignment.End).testTag("btn_open_release_page")
                ) {
                    Text("Open release page")
                }
            }
        }
    }
}

private fun formatDownloadProgress(bytesRead: Long, totalBytes: Long): String =
    if (totalBytes > 0L) {
        "${formatBytes(bytesRead)} of ${formatBytes(totalBytes)}"
    } else {
        "${formatBytes(bytesRead)} downloaded"
    }

private fun formatBytes(bytes: Long): String {
    val mb = bytes.toDouble() / (1024.0 * 1024.0)
    return if (mb >= 1.0) {
        String.format(Locale.ROOT, "%.1f MB", mb)
    } else {
        val kb = (bytes / 1024L).coerceAtLeast(1L)
        "$kb KB"
    }
}
