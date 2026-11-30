package com.hudcinema.sender

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

data class UpdateInfo(
    val versionCode: Int,
    val versionName: String,
    val commit: String,
    val apkUrl: String,
    val notes: String
)

/**
 * Checks GitHub Releases (`latest/version.json`) for newer APK builds and installs
 * them cleanly in-place via Android FileProvider.
 */
object AppUpdater {

    private const val VERSION_JSON_URL =
        "https://github.com/${BuildConfig.GITHUB_REPO}/releases/download/latest/version.json"
    private const val DEFAULT_APK_URL =
        "https://github.com/${BuildConfig.GITHUB_REPO}/releases/download/latest/HUD-Cinema-Sender.apk"
    private const val API_LATEST_URL =
        "https://api.github.com/repos/${BuildConfig.GITHUB_REPO}/releases/tags/latest"

    suspend fun checkForUpdate(): UpdateInfo? = withContext(Dispatchers.IO) {
        val remote = fetchVersionJson() ?: fetchFallbackFromApi() ?: return@withContext null

        val isNewerCode = remote.versionCode > BuildConfig.VERSION_CODE
        val isNewerCommit = remote.versionCode >= BuildConfig.VERSION_CODE &&
            remote.commit.isNotBlank() &&
            BuildConfig.BUILD_COMMIT != "local" &&
            !remote.commit.equals(BuildConfig.BUILD_COMMIT, ignoreCase = true)

        if (isNewerCode || isNewerCommit) remote else null
    }

    private fun fetchVersionJson(): UpdateInfo? {
        return try {
            val text = httpGetText(VERSION_JSON_URL) ?: return null
            val json = JSONObject(text)
            val code = json.optInt("versionCode", 0)
            if (code <= 0) return null
            UpdateInfo(
                versionCode = code,
                versionName = json.optString("versionName", "1.0.0"),
                commit = json.optString("commit", ""),
                apkUrl = json.optString("apkUrl", DEFAULT_APK_URL).ifBlank { DEFAULT_APK_URL },
                notes = json.optString("notes", "Nuova versione disponibile su GitHub.")
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun fetchFallbackFromApi(): UpdateInfo? {
        return try {
            val text = httpGetText(API_LATEST_URL) ?: return null
            val json = JSONObject(text)
            val body = json.optString("body", "")
            val assets = json.optJSONArray("assets") ?: return null
            var apkUrl = ""
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                if (a.optString("name").endsWith(".apk", ignoreCase = true)) {
                    apkUrl = a.optString("browser_download_url", "")
                    break
                }
            }
            if (apkUrl.isBlank()) return null

            val commitMatch = Regex("Commit.*?`([a-f0-9]{7,40})`", RegexOption.IGNORE_CASE).find(body)
            val commit = commitMatch?.groupValues?.getOrNull(1)?.take(7) ?: ""
            val codeMatch = Regex("build\\s*#?(\\d+)", RegexOption.IGNORE_CASE).find(body)
            val code = codeMatch?.groupValues?.getOrNull(1)?.toIntOrNull() ?: BuildConfig.VERSION_CODE

            UpdateInfo(
                versionCode = code,
                versionName = json.optString("name", "Latest"),
                commit = commit,
                apkUrl = apkUrl,
                notes = "Aggiornamento disponibile su GitHub Releases."
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun httpGetText(urlStr: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = true
                connectTimeout = 8_000
                readTimeout = 8_000
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", "HudCinemaSender/${BuildConfig.VERSION_NAME}")
                setRequestProperty("Cache-Control", "no-cache")
            }
            if (conn.responseCode in 200..299) {
                conn.inputStream.bufferedReader().use { it.readText() }
            } else null
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    suspend fun downloadApk(
        context: Context,
        apkUrl: String,
        onProgress: (percent: Int) -> Unit
    ): File = withContext(Dispatchers.IO) {
        val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
        val targetFile = File(updatesDir, "HUD-Cinema-Sender.apk")
        if (targetFile.exists()) targetFile.delete()

        var conn: HttpURLConnection? = null
        try {
            conn = (URL(apkUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = true
                connectTimeout = 15_000
                readTimeout = 30_000
                setRequestProperty("User-Agent", "HudCinemaSender/${BuildConfig.VERSION_NAME}")
            }
            val status = conn.responseCode
            if (status !in 200..299) {
                throw IllegalStateException("Download HTTP $status")
            }

            val totalBytes = conn.contentLengthLong
            var downloaded = 0L
            var lastPct = -1

            conn.inputStream.use { input ->
                FileOutputStream(targetFile).use { output ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val read = input.read(buf)
                        if (read == -1) break
                        output.write(buf, 0, read)
                        downloaded += read
                        if (totalBytes > 0) {
                            val pct = ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                            if (pct != lastPct) {
                                lastPct = pct
                                onProgress(pct)
                            }
                        }
                    }
                    output.flush()
                }
            }
            onProgress(100)
            targetFile
        } finally {
            conn?.disconnect()
        }
    }

    fun canInstallPackages(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            true
        }
    }

    fun openInstallPermissionSettings(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }

    fun launchApkInstaller(context: Context, apkFile: File) {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }
}
