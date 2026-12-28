package com.ytaudio.offline.ota

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.ytaudio.offline.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.URI
import java.util.concurrent.TimeUnit

data class AppUpdateState(
    val availableVersion: String? = null,
    val availableTag: String? = null,
    val downloadUrl: String? = null,
    val releaseNotes: String = "",
    val isChecking: Boolean = false,
    val isDownloading: Boolean = false,
    val downloadProgress: Int = 0,
    val status: String = ""
) {
    fun toJson(): JSONObject = JSONObject()
        .put("availableVersion", availableVersion ?: JSONObject.NULL)
        .put("availableTag", availableTag ?: JSONObject.NULL)
        .put("downloadUrl", downloadUrl ?: JSONObject.NULL)
        .put("releaseNotes", releaseNotes)
        .put("isChecking", isChecking)
        .put("isDownloading", isDownloading)
        .put("downloadProgress", downloadProgress)
        .put("status", status)
}

data class ParsedApkTag(
    val version: String,
    val runNumber: Int
)

data class ApkReleaseCandidate(
    val version: String,
    val runNumber: Int,
    val tagName: String,
    val downloadUrl: String,
    val releaseNotes: String
)

class ApkSelfUpdater(
    context: Context,
    private val currentVersion: String = BuildConfig.APP_VERSION,
    private val currentVersionCode: Int = BuildConfig.VERSION_CODE,
    private val releasesApiUrl: String = RELEASES_API_URL
) {

    private val appContext = context.applicationContext
    private val updatesDir = File(appContext.cacheDir, "updates")

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    private val _state = MutableStateFlow(AppUpdateState())
    val state: StateFlow<AppUpdateState> = _state.asStateFlow()

    @Volatile
    private var downloadedTag: String? = null

    fun toJson(): JSONObject = _state.value.toJson()

    suspend fun checkSilently() {
        checkForUpdate(silent = true)
    }

    suspend fun checkForUpdate(silent: Boolean = false): Result<AppUpdateState> =
        withContext(Dispatchers.IO) {
            if (_state.value.isChecking || _state.value.isDownloading) {
                return@withContext Result.success(_state.value)
            }
            if (!isAllowedApkDownloadUrl(releasesApiUrl)) {
                val msg = "Nguồn kiểm tra APK không hợp lệ."
                if (!silent) {
                    _state.value = _state.value.copy(isChecking = false, status = msg)
                }
                return@withContext Result.failure(SecurityException(msg))
            }

            _state.value = _state.value.copy(
                isChecking = true,
                status = if (silent) _state.value.status else "Đang kiểm tra bản cập nhật App..."
            )

            runCatching {
                val body = executeWithAllowedRedirects(
                    startUrl = releasesApiUrl,
                    acceptHeader = "application/vnd.github+json"
                ) { res ->
                    if (!res.isSuccessful) error("HTTP ${res.code} khi kiểm tra GitHub Releases")
                    readLimitedString(res, MAX_API_RESPONSE_BYTES)
                }

                val candidate = parseLatestApkRelease(body, currentVersion, currentVersionCode)
                if (candidate != null) {
                    _state.value = _state.value.copy(
                        availableVersion = candidate.version,
                        availableTag = candidate.tagName,
                        downloadUrl = candidate.downloadUrl,
                        releaseNotes = candidate.releaseNotes,
                        isChecking = false,
                        status = "Có phiên bản App mới v${candidate.version}"
                    )
                } else {
                    _state.value = _state.value.copy(
                        availableVersion = null,
                        availableTag = null,
                        downloadUrl = null,
                        releaseNotes = "",
                        isChecking = false,
                        status = if (silent) "" else "App đang ở phiên bản mới nhất ($currentVersion)"
                    )
                }
                _state.value
            }.onFailure { err ->
                _state.value = _state.value.copy(
                    isChecking = false,
                    status = if (silent) {
                        _state.value.status
                    } else {
                        "Lỗi kiểm tra bản App: ${err.message ?: "không thể kết nối"}"
                    }
                )
            }
        }

    suspend fun downloadAndInstall(): Result<Boolean> = withContext(Dispatchers.IO) {
        if (_state.value.isDownloading) {
            return@withContext Result.success(false)
        }

        if (_state.value.downloadUrl.isNullOrBlank()) {
            checkForUpdate(silent = false)
        }

        val snapshot = _state.value
        val downloadUrl = snapshot.downloadUrl
        val targetTag = snapshot.availableTag
        if (downloadUrl.isNullOrBlank()) {
            return@withContext Result.failure(
                IllegalStateException("Hiện chưa có phiên bản APK mới hơn.")
            )
        }
        if (!isAllowedApkDownloadUrl(downloadUrl)) {
            val msg = "Chặn tải APK từ máy chủ không tin cậy."
            _state.value = _state.value.copy(isDownloading = false, status = msg)
            return@withContext Result.failure(SecurityException(msg))
        }

        runCatching {
            if (!updatesDir.exists()) updatesDir.mkdirs()
            val apkFile = File(updatesDir, UPDATE_APK_FILENAME)

            val alreadyReady = targetTag != null &&
                targetTag == downloadedTag &&
                apkFile.isFile &&
                apkFile.length() > 1024L

            if (!alreadyReady) {
                _state.value = _state.value.copy(
                    isDownloading = true,
                    downloadProgress = 0,
                    status = "Đang tải phiên bản v${snapshot.availableVersion ?: ""}..."
                )

                val partFile = File(updatesDir, "$UPDATE_APK_FILENAME.part")
                if (partFile.exists()) partFile.delete()

                executeWithAllowedRedirects(startUrl = downloadUrl) { res ->
                    if (!res.isSuccessful) error("HTTP ${res.code} khi tải tệp APK")
                    downloadApkWithLimit(res, partFile, MAX_APK_BYTES) { pct ->
                        if (_state.value.downloadProgress != pct) {
                            _state.value = _state.value.copy(
                                isDownloading = true,
                                downloadProgress = pct,
                                status = "Đang tải APK... $pct%"
                            )
                        }
                    }
                }

                if (apkFile.exists()) apkFile.delete()
                if (!partFile.renameTo(apkFile)) {
                    partFile.copyTo(apkFile, overwrite = true)
                    partFile.delete()
                }
                downloadedTag = targetTag
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                !appContext.packageManager.canRequestPackageInstalls()
            ) {
                _state.value = _state.value.copy(
                    isDownloading = false,
                    downloadProgress = 100,
                    status = "Vui lòng bật quyền \"Cài đặt ứng dụng không xác định\" cho 109 Hz rồi bấm Cập nhật lại."
                )
                val settingsIntent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${appContext.packageName}")
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                withContext(Dispatchers.Main) {
                    appContext.startActivity(settingsIntent)
                }
                return@runCatching false
            }

            val apkUri = FileProvider.getUriForFile(
                appContext,
                "${appContext.packageName}.fileprovider",
                apkFile
            )
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(apkUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            withContext(Dispatchers.Main) {
                appContext.startActivity(installIntent)
            }

            _state.value = _state.value.copy(
                isDownloading = false,
                downloadProgress = 100,
                status = "Đã mở trình cài đặt cho bản v${snapshot.availableVersion ?: ""}."
            )
            true
        }.onFailure { err ->
            _state.value = _state.value.copy(
                isDownloading = false,
                downloadProgress = 0,
                status = "Lỗi cập nhật App: ${err.message ?: "không xác định"}"
            )
        }
    }

    private fun <T> executeWithAllowedRedirects(
        startUrl: String,
        acceptHeader: String? = null,
        handler: (Response) -> T
    ): T {
        var currentUrl = startUrl
        var redirects = 0
        while (true) {
            if (!isAllowedApkDownloadUrl(currentUrl)) {
                throw SecurityException("URL không thuộc danh sách GitHub HTTPS được phép: $currentUrl")
            }
            val reqBuilder = Request.Builder()
                .url(currentUrl)
                .header("User-Agent", "109Hz-Android/$currentVersion")
            if (!acceptHeader.isNullOrBlank()) {
                reqBuilder.header("Accept", acceptHeader)
            }
            client.newCall(reqBuilder.build()).execute().use { res ->
                if (res.code in setOf(301, 302, 303, 307, 308)) {
                    val loc = res.header("Location")?.trim()
                        ?: error("Redirect thiếu header Location")
                    redirects++
                    if (redirects > MAX_REDIRECTS) error("Quá nhiều chuyển hướng HTTP")
                    val nextUrl = OtaUiUpdater.resolveRelativeUrl(currentUrl, loc)
                    if (!isAllowedApkDownloadUrl(nextUrl)) {
                        throw SecurityException("Bị chặn chuyển hướng tới máy chủ không tin cậy: $nextUrl")
                    }
                    currentUrl = nextUrl
                } else {
                    return handler(res)
                }
            }
        }
    }

    companion object {
        const val RELEASES_API_URL =
            "https://api.github.com/repos/CongDjnhh/109-hz/releases?per_page=10"
        const val UPDATE_APK_FILENAME = "109hz-update.apk"
        const val MAX_APK_BYTES = 120L * 1024L * 1024L
        const val MAX_API_RESPONSE_BYTES = 2L * 1024L * 1024L
        const val MAX_REDIRECTS = 5
        const val VERSION_CODE_BASE = 11

        val ALLOWED_HOSTS: Set<String> = setOf(
            "github.com",
            "api.github.com",
            "objects.githubusercontent.com",
            "release-assets.githubusercontent.com"
        )

        private val ANDROID_TAG_REGEX =
            Regex("""^android-v(\d+\.\d+\.\d+)(?:-(\d+))?$""", RegexOption.IGNORE_CASE)

        @Volatile
        private var instance: ApkSelfUpdater? = null

        fun getInstance(context: Context): ApkSelfUpdater =
            instance ?: synchronized(this) {
                instance ?: ApkSelfUpdater(context.applicationContext).also { instance = it }
            }

        fun parseReleaseTag(tagName: String): ParsedApkTag? {
            val match = ANDROID_TAG_REGEX.matchEntire(tagName.trim()) ?: return null
            val version = match.groupValues[1]
            val runNumber = match.groupValues.getOrNull(2)?.toIntOrNull() ?: 0
            return ParsedApkTag(version = version, runNumber = runNumber)
        }

        fun compareReleaseTags(a: ParsedApkTag, b: ParsedApkTag): Int {
            val verCmp = OtaUiUpdater.compareVersions(a.version, b.version)
            if (verCmp != 0) return verCmp
            return a.runNumber.compareTo(b.runNumber)
        }

        fun isNewerRelease(
            candidate: ParsedApkTag,
            currentVersion: String,
            currentVersionCode: Int
        ): Boolean {
            val verCmp = OtaUiUpdater.compareVersions(candidate.version, currentVersion)
            if (verCmp > 0) return true
            if (verCmp < 0) return false
            if (candidate.runNumber <= 0) return false
            val currentRunNumber = (currentVersionCode - VERSION_CODE_BASE).coerceAtLeast(0)
            return candidate.runNumber > currentRunNumber
        }

        fun isAllowedApkDownloadUrl(rawUrl: String): Boolean {
            val trimmed = rawUrl.trim()
            if (trimmed.isEmpty()) return false
            val uri = runCatching { URI(trimmed) }.getOrNull() ?: return false
            if (!uri.scheme.equals("https", ignoreCase = true)) return false
            if (uri.userInfo != null) return false
            val host = uri.host?.lowercase() ?: return false
            if (host !in ALLOWED_HOSTS) return false
            return !uri.path.isNullOrBlank()
        }

        fun parseLatestApkRelease(
            releasesJson: String,
            currentVersion: String,
            currentVersionCode: Int
        ): ApkReleaseCandidate? {
            val array = runCatching { JSONArray(releasesJson) }.getOrNull() ?: return null
            var bestCandidate: ApkReleaseCandidate? = null
            var bestParsed: ParsedApkTag? = null

            for (i in 0 until array.length()) {
                val release = array.optJSONObject(i) ?: continue
                if (release.optBoolean("draft", false) || release.optBoolean("prerelease", false)) {
                    continue
                }
                val tagName = release.optString("tag_name").trim()
                val parsed = parseReleaseTag(tagName) ?: continue

                val assets = release.optJSONArray("assets") ?: continue
                var apkUrl: String? = null
                for (a in 0 until assets.length()) {
                    val asset = assets.optJSONObject(a) ?: continue
                    val name = asset.optString("name").trim()
                    if (!name.endsWith(".apk", ignoreCase = true)) continue
                    val size = asset.optLong("size", 0L)
                    if (size > MAX_APK_BYTES) continue
                    val url = asset.optString("browser_download_url").trim()
                    if (isAllowedApkDownloadUrl(url)) {
                        apkUrl = url
                        break
                    }
                }
                if (apkUrl == null) continue

                if (bestParsed == null || compareReleaseTags(parsed, bestParsed) > 0) {
                    bestParsed = parsed
                    bestCandidate = ApkReleaseCandidate(
                        version = parsed.version,
                        runNumber = parsed.runNumber,
                        tagName = tagName,
                        downloadUrl = apkUrl,
                        releaseNotes = release.optString("body").trim().take(600)
                    )
                }
            }

            if (bestParsed == null || bestCandidate == null) return null
            return if (isNewerRelease(bestParsed, currentVersion, currentVersionCode)) {
                bestCandidate
            } else {
                null
            }
        }

        private fun readLimitedString(res: Response, maxBytes: Long): String {
            val body = res.body ?: error("Phản hồi trống")
            val contentLength = body.contentLength()
            if (contentLength > maxBytes) error("Phản hồi API vượt giới hạn cho phép")
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8 * 1024)
            var total = 0L
            body.byteStream().use { input ->
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    total += read
                    if (total > maxBytes) error("Phản hồi API vượt giới hạn cho phép")
                    out.write(buf, 0, read)
                }
            }
            return out.toString(Charsets.UTF_8.name())
        }

        private fun downloadApkWithLimit(
            res: Response,
            target: File,
            maxBytes: Long,
            onProgress: (Int) -> Unit
        ) {
            val body = res.body ?: error("Nội dung APK trống")
            val totalExpected = body.contentLength()
            if (totalExpected > maxBytes) {
                error("Tệp APK vượt giới hạn ${maxBytes / (1024 * 1024)} MB")
            }

            var totalRead = 0L
            val buf = ByteArray(32 * 1024)
            FileOutputStream(target).use { out ->
                body.byteStream().use { input ->
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        totalRead += read
                        if (totalRead > maxBytes) {
                            target.delete()
                            error("Tệp APK vượt giới hạn ${maxBytes / (1024 * 1024)} MB")
                        }
                        out.write(buf, 0, read)
                        if (totalExpected > 0L) {
                            val pct = ((totalRead * 100L) / totalExpected).toInt().coerceIn(0, 100)
                            onProgress(pct)
                        }
                    }
                }
            }
            if (totalRead < 1024L) {
                target.delete()
                error("Tệp APK tải về không hợp lệ")
            }
            onProgress(100)
        }
    }
}
