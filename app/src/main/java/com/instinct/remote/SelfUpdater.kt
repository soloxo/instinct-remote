package com.instinct.remote

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Checks https://api.github.com/repos/soloxo/instinct-remote/releases/latest
 * at most once per 24h on launch (or immediately when triggered manually).
 * Downloads the APK with notification progress, verifies the signing certificate
 * matches the installed app (discarding & logging on mismatch), and prompts the
 * standard Android package installer (never silent).
 */
class SelfUpdater(private val context: Context) {

    data class UpdateCheckResult(
        val status: String,
        val updateAvailable: Boolean,
        val remoteVersionCode: Long = 0L
    )

    suspend fun checkForUpdate(force: Boolean): UpdateCheckResult = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        if (!force && now - AppState.getLastUpdateCheckMs(context) < CHECK_INTERVAL_MS) {
            return@withContext UpdateCheckResult("Checked within last 24h", false)
        }
        AppState.setLastUpdateCheckMs(context, now)

        val installedVersion = getInstalledVersionCode()
        val releaseJson = fetchLatestReleaseJson()
            ?: return@withContext UpdateCheckResult("No GitHub release found", false)

        val remoteVersion = parseRemoteVersionCode(releaseJson)
        if (remoteVersion <= installedVersion) {
            AppState.logCommand("Update check: up to date (v$installedVersion)")
            return@withContext UpdateCheckResult("Up to date (versionCode $installedVersion)", false, remoteVersion)
        }

        val apkUrl = findApkDownloadUrl(releaseJson)
            ?: return@withContext UpdateCheckResult("Release v$remoteVersion has no APK download URL", false, remoteVersion)

        AppState.logCommand("Update available: versionCode $remoteVersion (installed $installedVersion)")
        val apkFile = downloadApkWithProgress(apkUrl)
            ?: return@withContext UpdateCheckResult("Failed to download update APK", true, remoteVersion)

        if (!verifyApkSignatureMatchesInstalled(apkFile)) {
            apkFile.delete()
            AppState.logCommand("SECURITY: Discarded update APK due to signing certificate mismatch!")
            cancelProgressNotification()
            return@withContext UpdateCheckResult("Rejected: signing certificate mismatch", false, remoteVersion)
        }

        cancelProgressNotification()
        AppState.logCommand("Update APK verified; launching Android installer")
        promptAndroidInstaller(apkFile)
        UpdateCheckResult("Update v$remoteVersion verified; installer opened", true, remoteVersion)
    }

    private fun getInstalledVersionCode(): Long {
        val pm = context.packageManager
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(context.packageName, 0)
        }
        return info.longVersionCode
    }

    private fun fetchLatestReleaseJson(): JSONObject? {
        val conn = (URL(LATEST_RELEASE_API).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 10_000
            readTimeout = 10_000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "InstinctRemote-Android")
        }
        return try {
            if (conn.responseCode != 200) return null
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            JSONObject(body)
        } finally {
            conn.disconnect()
        }
    }

    private fun parseRemoteVersionCode(release: JSONObject): Long {
        val body = release.optString("body", "")
        val match = Regex("versionCode\\s*[:=]\\s*(\\d+)", RegexOption.IGNORE_CASE).find(body)
        if (match != null) {
            return match.groupValues[1].toLongOrNull() ?: 0L
        }
        val tag = release.optString("tag_name", "").removePrefix("v")
        val major = tag.split(".").firstOrNull()?.toLongOrNull() ?: 0L
        return major
    }

    private fun findApkDownloadUrl(release: JSONObject): String? {
        val assets = release.optJSONArray("assets")
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val name = asset.optString("name", "")
                if (name.endsWith(".apk", ignoreCase = true)) {
                    val url = asset.optString("browser_download_url", "")
                    if (url.isNotEmpty()) return url
                }
            }
        }
        // Fallback: look for a direct GitHub raw APK link in release notes
        val body = release.optString("body", "")
        val urlMatch = Regex("https://github\\.com/soloxo/instinct-remote/raw/[^\\s)]+\\.apk").find(body)
        return urlMatch?.value
    }

    private fun downloadApkWithProgress(urlStr: String): File? {
        ensureUpdateChannel()
        val outFile = File(context.cacheDir, "instinct_update.apk")
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 15_000
            readTimeout = 30_000
            setRequestProperty("User-Agent", "InstinctRemote-Android")
        }
        return try {
            if (conn.responseCode !in 200..299) return null
            val total = conn.contentLengthLong
            var downloaded = 0L
            var lastPct = -1

            conn.inputStream.use { input ->
                FileOutputStream(outFile).use { output ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                        downloaded += n
                        if (total > 0) {
                            val pct = ((downloaded * 100) / total).toInt().coerceIn(0, 100)
                            if (pct != lastPct && pct % 5 == 0) {
                                lastPct = pct
                                showProgressNotification(pct)
                            }
                        }
                    }
                }
            }
            outFile
        } catch (t: Throwable) {
            outFile.delete()
            cancelProgressNotification()
            AppState.logCommand("Update download failed: ${t.message}")
            null
        } finally {
            conn.disconnect()
        }
    }

    private fun verifyApkSignatureMatchesInstalled(apkFile: File): Boolean {
        val pm = context.packageManager
        val installedDigests = getCertSha256Digests(getInstalledSigningInfo(pm))
        val archiveInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageArchiveInfo(
                apkFile.absolutePath,
                PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
            )
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES)
        } ?: return false

        if (archiveInfo.packageName != context.packageName) return false
        val archiveDigests = getCertSha256Digests(archiveInfo)
        return installedDigests.isNotEmpty() && installedDigests == archiveDigests
    }

    private fun getInstalledSigningInfo(pm: PackageManager): PackageInfo {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(
                context.packageName,
                PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
            )
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        }
    }

    private fun getCertSha256Digests(info: PackageInfo): Set<String> {
        val signingInfo = info.signingInfo ?: return emptySet()
        val sigs = if (signingInfo.hasMultipleSigners()) {
            signingInfo.apkContentsSigners
        } else {
            signingInfo.signingCertificateHistory
        } ?: return emptySet()

        val md = MessageDigest.getInstance("SHA-256")
        return sigs.map { sig ->
            md.digest(sig.toByteArray()).joinToString("") { "%02x".format(it) }
        }.toSet()
    }

    private fun promptAndroidInstaller(apkFile: File) {
        if (!context.packageManager.canRequestPackageInstalls()) {
            val settingsIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(settingsIntent)
            return
        }

        val apkUri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile
        )
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(apkUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(installIntent)
    }

    private fun ensureUpdateChannel() {
        val nm = context.getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            UPDATE_CHANNEL_ID,
            "Instinct Remote Updates",
            NotificationManager.IMPORTANCE_LOW
        )
        nm.createNotificationChannel(channel)
    }

    private fun showProgressNotification(percent: Int) {
        val nm = context.getSystemService(NotificationManager::class.java)
        val notif = NotificationCompat.Builder(context, UPDATE_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Downloading Instinct Remote update")
            .setContentText("$percent%")
            .setProgress(100, percent, false)
            .setOngoing(true)
            .build()
        nm.notify(UPDATE_NOTIF_ID, notif)
    }

    private fun cancelProgressNotification() {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.cancel(UPDATE_NOTIF_ID)
    }

    companion object {
        private const val LATEST_RELEASE_API =
            "https://api.github.com/repos/soloxo/instinct-remote/releases/latest"
        private const val CHECK_INTERVAL_MS = 24 * 60 * 60 * 1000L
        private const val UPDATE_CHANNEL_ID = "instinct_update_channel"
        private const val UPDATE_NOTIF_ID = 1002
    }
}
