package com.uacspoofer.mobile.update

import android.app.DownloadManager
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.uacspoofer.mobile.BuildConfig
import com.uacspoofer.mobile.logging.AppLogRepository
import com.uacspoofer.mobile.logging.LogSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import kotlin.math.max

internal data class AppRelease(
    val version: String,
    val tagName: String,
    val title: String,
    val notes: String,
    val apkName: String,
    val apkUrl: String,
    val releaseUrl: String,
    val size: Long = 0L,
    val sha256: String = "",
)

internal sealed interface UpdateCheckResult {
    data object Current : UpdateCheckResult
    data class Available(val release: AppRelease) : UpdateCheckResult
}

internal sealed interface UpdateUiState {
    data object Idle : UpdateUiState
    data object Checking : UpdateUiState
    data object UpToDate : UpdateUiState
    data class Available(val release: AppRelease) : UpdateUiState
    data class Downloading(val release: AppRelease, val progress: Int?) : UpdateUiState
    data class Ready(val release: AppRelease, val fileName: String) : UpdateUiState
    data class Error(val message: String, val release: AppRelease? = null) : UpdateUiState
}

internal class AppUpdateManager(context: Context) {
    private val appContext = context.applicationContext
    private val preferences = appContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

    // This is a modified build: an official release would replace it (license lock and our changes),
    // so updates are never offered.
    suspend fun checkForUpdate(): UpdateCheckResult = UpdateCheckResult.Current

    private fun opener(route: UpdateRoute): UpdateOpener = { address -> openUpdateConnection(address, route, USER_AGENT) }

    private fun readLatestRelease(open: UpdateOpener): String {
        val connection = open(LATEST_RELEASE_API).apply {
            requestMethod = "GET"
            setRequestProperty("Accept", "application/vnd.github+json")
        }
        try {
            val status = connection.responseCode
            if (status != HttpURLConnection.HTTP_OK) {
                error("GitHub Releases returned HTTP $status")
            }
            return connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    suspend fun downloadUpdate(
        release: AppRelease,
        onProgress: (Int?) -> Unit,
    ): String = withContext(Dispatchers.IO) {
        require(Uri.parse(release.apkUrl).scheme.equals("https", ignoreCase = true)) {
            "The release APK does not use HTTPS"
        }
        val downloadManager = appContext.getSystemService(DownloadManager::class.java)
            ?: error("Android Download Manager is unavailable")
        val safeVersion = release.version.replace(Regex("[^0-9A-Za-z._-]"), "_")
        val fileName = "UAC-SNI-Spoofer-$safeVersion-${System.currentTimeMillis()}.apk"
        val proxied = currentUpdateRoutes(appContext).filterNot { it.direct }
        if (proxied.isNotEmpty()) {
            try {
                downloadThroughApp(release, fileName, proxied.map(::opener), onProgress)
                return@withContext fileName
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (refused: UpdateFileRefused) {
                throw refused
            } catch (failed: Exception) {
                runCatching {
                    AppLogRepository.warning(
                        LogSource.APP,
                        "Update download through the app's proxy failed (${failed.javaClass.simpleName}); " +
                            "the system downloader takes over",
                    )
                }
            }
        }
        val request = DownloadManager.Request(Uri.parse(release.apkUrl))
            .setTitle("UAC SNI Spoofer ${release.version}")
            .setDescription("Downloading the verified GitHub release")
            .setMimeType(APK_MIME_TYPE)
            .setAllowedOverMetered(true)
            .setAllowedOverRoaming(false)
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)

        val downloadId = downloadManager.enqueue(request)
        try {
            awaitDownload(downloadManager, downloadId, onProgress)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            runCatching { downloadManager.remove(downloadId) }
            throw error
        }
        if (release.sha256.isNotEmpty()) {
            val hash = runCatching { hashOfDownload(downloadManager, downloadId, fileName) }.getOrNull()
            if (hash == null) {
                runCatching {
                    AppLogRepository.warning(LogSource.APP, "The downloaded update could not be read for its check")
                }
            } else if (!hash.equals(release.sha256, ignoreCase = true)) {
                runCatching { downloadManager.remove(downloadId) }
                throw UpdateFileRefused("Downloaded file is damaged")
            }
        }
        fileName
    }

    private class UpdateFileRefused(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

    @Suppress("DEPRECATION")
    private fun hashOfDownload(downloadManager: DownloadManager, downloadId: Long, fileName: String): String? {
        val stream = downloadManager.getUriForDownloadedFile(downloadId)
            ?.let { uri -> runCatching { appContext.contentResolver.openInputStream(uri) }.getOrNull() }
            ?: if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), fileName)
                    .takeIf { it.isFile }?.inputStream()
            } else {
                null
            }
        return stream?.use { sha256Of(it) }
    }

    private suspend fun downloadThroughApp(
        release: AppRelease,
        fileName: String,
        routes: List<UpdateOpener>,
        onProgress: (Int?) -> Unit,
    ) {
        val folder = File(appContext.cacheDir, "update").apply { mkdirs() }
        val partial = File(folder, release.apkName.replace(Regex("[^0-9A-Za-z._-]"), "_") + ".part")
        // The part of an older version is of no use any more.
        folder.listFiles()?.filterNot { it.name.startsWith(partial.name) }?.forEach { it.delete() }
        val checkAndSave: suspend () -> Unit = {
            try {
                // On the complete file, whatever number of tries it came in.
                if (release.sha256.isNotEmpty() && !sha256Of(partial).equals(release.sha256, ignoreCase = true)) {
                    throw UpdateFileRefused("Downloaded file is damaged")
                }
                try {
                    saveToDownloads(partial, fileName)
                } catch (failed: Exception) {
                    throw UpdateFileRefused("The file could not be saved in Downloads", failed)
                }
            } finally {
                discardPartial(partial)
            }
        }
        downloadWithResume(release.apkUrl, partial, release.size, routes, whenComplete = checkAndSave) { progress ->
            withContext(Dispatchers.Main.immediate) { onProgress(progress) }
        }
    }

    private fun saveToDownloads(source: File, fileName: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = appContext.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, APK_MIME_TYPE)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: error("The Downloads folder is unavailable")
            try {
                val output = resolver.openOutputStream(uri) ?: error("The Downloads folder is unavailable")
                output.use { target -> source.inputStream().use { it.copyTo(target) } }
                resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
            } catch (failed: Exception) {
                runCatching { resolver.delete(uri, null, null) }
                throw failed
            }
        } else {
            @Suppress("DEPRECATION")
            val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            downloads.mkdirs()
            val target = File(downloads, fileName)
            val writing = File(downloads, "$fileName.part")
            try {
                source.inputStream().use { input -> writing.outputStream().use { input.copyTo(it) } }
                check(writing.renameTo(target)) { "The file could not be saved" }
            } catch (failed: Exception) {
                writing.delete()
                throw failed
            }
        }
    }

    private suspend fun awaitDownload(
        downloadManager: DownloadManager,
        downloadId: Long,
        onProgress: (Int?) -> Unit,
    ) {
        var lastProgress: Int? = 0
        withContext(Dispatchers.Main.immediate) { onProgress(lastProgress) }
        while (true) {
            val snapshot = queryDownload(downloadManager, downloadId)
            when (snapshot.status) {
                DownloadManager.STATUS_SUCCESSFUL -> return
                DownloadManager.STATUS_FAILED -> error("Download failed (code ${snapshot.reason})")
                DownloadManager.STATUS_PENDING,
                DownloadManager.STATUS_PAUSED,
                DownloadManager.STATUS_RUNNING -> {
                    if (snapshot.progress != lastProgress) {
                        lastProgress = snapshot.progress
                        withContext(Dispatchers.Main.immediate) { onProgress(snapshot.progress) }
                    }
                }
                else -> error("Download stopped unexpectedly")
            }
            delay(DOWNLOAD_POLL_MS)
        }
    }

    private fun resolveInstalledApkVariant(): String {
        if (BuildConfig.TV_MODE) return APK_VARIANT_TV
        val apkPath = appContext.applicationInfo.sourceDir
        val packed = runCatching { abisPackedInApk(apkPath) }.getOrDefault(emptySet())
        if (packed.isNotEmpty()) {
            val variant = variantFromPackedAbis(packed, Build.SUPPORTED_ABIS, tvMode = false)
            preferences.edit().putString(KEY_INSTALLED_APK_VARIANT, variant).apply()
            return variant
        }
        return preferences.getString(KEY_INSTALLED_APK_VARIANT, null)
            ?: variantFromPackedAbis(emptySet(), Build.SUPPORTED_ABIS, tvMode = false)
    }

    private fun parseRelease(jsonText: String, installedVariant: String): AppRelease {
        val root = JSONObject(jsonText)
        val tagName = root.getString("tag_name")
        val version = extractVersion(tagName)
            ?: extractVersion(root.optString("name"))
            ?: error("The latest release has no readable version")
        val assets = root.getJSONArray("assets")
        val apkAssets = buildList {
            for (index in 0 until assets.length()) {
                val asset = assets.getJSONObject(index)
                val name = asset.optString("name")
                if (!name.endsWith(".apk", ignoreCase = true)) continue
                add(
                    ReleaseApkAsset(
                        name = name,
                        url = asset.getString("browser_download_url"),
                        size = asset.optLong("size"),
                        sha256 = asset.optString("digest").takeIf { it.startsWith("sha256:") }
                            ?.removePrefix("sha256:").orEmpty(),
                    ),
                )
            }
        }
        val apk = selectReleaseApk(apkAssets, installedVariant)
            ?: error("Release $tagName does not include a signed APK for $installedVariant")
        return AppRelease(
            version = version,
            tagName = tagName,
            title = root.optString("name").ifBlank { "UAC SNI Spoofer $version" },
            notes = root.optString("body"),
            apkName = apk.name,
            apkUrl = apk.url,
            releaseUrl = root.getString("html_url"),
            size = apk.size,
            sha256 = apk.sha256,
        )
    }

    private data class DownloadSnapshot(
        val status: Int,
        val reason: Int,
        val progress: Int?,
    )

    private fun queryDownload(downloadManager: DownloadManager, downloadId: Long): DownloadSnapshot {
        downloadManager.query(DownloadManager.Query().setFilterById(downloadId)).use { cursor ->
            check(cursor != null && cursor.moveToFirst()) { "Downloaded file is no longer available" }
            val status = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
            val reason = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))
            val received = cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
            val total = cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
            val progress = if (total > 0L) ((received * 100L) / total).toInt().coerceIn(0, 100) else null
            return DownloadSnapshot(status, reason, progress)
        }
    }

    companion object {
        internal const val REPOSITORY_URL = "https://github.com/Floxu1/UAC-SNI-Spoofer-Android"
        internal const val RELEASES_URL = "$REPOSITORY_URL/releases"
        private const val LATEST_RELEASE_API = "https://api.github.com/repos/Floxu1/UAC-SNI-Spoofer-Android/releases/latest"
        private const val APK_MIME_TYPE = "application/vnd.android.package-archive"
        private const val PREFERENCES_NAME = "app_update_state"
        private const val KEY_INSTALLED_APK_VARIANT = "installed_apk_variant"
        private val USER_AGENT = "UAC-SNI-Spoofer-Android/${BuildConfig.VERSION_NAME}"
        private const val DOWNLOAD_POLL_MS = 450L

    }
}

internal fun isVersionNewer(candidate: String, current: String): Boolean {
    val candidateParts = versionParts(candidate)
    val currentParts = versionParts(current)
    if (candidateParts.isEmpty() || currentParts.isEmpty()) return false
    for (index in 0 until max(candidateParts.size, currentParts.size)) {
        val candidatePart = candidateParts.getOrElse(index) { 0 }
        val currentPart = currentParts.getOrElse(index) { 0 }
        if (candidatePart != currentPart) return candidatePart > currentPart
    }
    return false
}

private fun versionParts(raw: String): List<Int> =
    extractVersion(raw)?.split('.')?.mapNotNull(String::toIntOrNull).orEmpty()

private fun extractVersion(raw: String): String? =
    Regex("\\d+(?:\\.\\d+)+").find(raw)?.value
