package com.ytaudio.offline.ota

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

data class OtaManifest(
    val version: String,
    val bundleUrl: String,
    val sha256: String?,
    val notes: String
)

data class OtaState(
    val manifestUrl: String = "",
    val activeVersion: String = BUNDLED_VERSION,
    val availableVersion: String? = null,
    val availableNotes: String = "",
    val isCustomBundleActive: Boolean = false,
    val isChecking: Boolean = false,
    val lastStatus: String = "Đang dùng giao diện gốc ${BUNDLED_VERSION}"
) {
    companion object {
        const val BUNDLED_VERSION = "2.3.0"
        const val DEFAULT_MANIFEST_URL = "https://congdjnhh.github.io/109-hz/manifest.json"
    }
}

class OtaUiUpdater(context: Context) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("yt_ota_prefs", Context.MODE_PRIVATE)
    private val uiBundleDir = File(appContext.filesDir, "ui_bundle")

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val _state = MutableStateFlow(loadInitialState())
    val state: StateFlow<OtaState> = _state.asStateFlow()

    private fun loadInitialState(): OtaState {
        val hasBundle = File(uiBundleDir, "index.html").isFile
        val version = if (hasBundle) {
            prefs.getString("ota_version", OtaState.BUNDLED_VERSION) ?: OtaState.BUNDLED_VERSION
        } else {
            OtaState.BUNDLED_VERSION
        }
        val savedUrl = prefs.getString("ota_manifest_url", "")?.trim().orEmpty()
        return OtaState(
            manifestUrl = savedUrl.ifEmpty { OtaState.DEFAULT_MANIFEST_URL },
            activeVersion = version,
            isCustomBundleActive = hasBundle,
            lastStatus = if (hasBundle) "Đang dùng bản UI OTA $version" else "Đang dùng giao diện gốc ${OtaState.BUNDLED_VERSION}"
        )
    }

    fun setManifestUrl(rawUrl: String) {
        val cleaned = normalizeInputUrl(rawUrl).ifEmpty { OtaState.DEFAULT_MANIFEST_URL }
        prefs.edit().putString("ota_manifest_url", cleaned).apply()
        _state.value = _state.value.copy(manifestUrl = cleaned)
    }

    fun resetToBundled() {
        if (uiBundleDir.exists()) {
            uiBundleDir.deleteRecursively()
        }
        prefs.edit().remove("ota_version").apply()
        _state.value = _state.value.copy(
            activeVersion = OtaState.BUNDLED_VERSION,
            isCustomBundleActive = false,
            isChecking = false,
            lastStatus = "Đã khôi phục giao diện gốc ${OtaState.BUNDLED_VERSION}"
        )
    }

    suspend fun checkAvailableSilently() = withContext(Dispatchers.IO) {
        val manifestUrl = _state.value.manifestUrl.trim()
        if (!isValidOtaUrl(manifestUrl)) return@withContext
        runCatching {
            val req = Request.Builder().url(manifestUrl).build()
            val body = client.newCall(req).execute().use { res ->
                if (!res.isSuccessful) return@runCatching
                res.body?.string() ?: return@runCatching
            }
            val manifest = parseManifest(body, manifestUrl)
            if (manifest.version != _state.value.activeVersion) {
                _state.value = _state.value.copy(
                    availableVersion = manifest.version,
                    availableNotes = manifest.notes,
                    lastStatus = "Có bản cập nhật mới ${manifest.version}"
                )
            } else {
                _state.value = _state.value.copy(
                    availableVersion = null,
                    availableNotes = ""
                )
            }
        }
    }

    suspend fun checkAndApplyUpdate(): Result<Boolean> = withContext(Dispatchers.IO) {
        val manifestUrl = _state.value.manifestUrl.trim()
        if (!isValidOtaUrl(manifestUrl)) {
            val msg = "URL OTA không hợp lệ (dùng HTTPS cho Internet hoặc HTTP cho mạng LAN Wi-Fi)."
            _state.value = _state.value.copy(isChecking = false, lastStatus = msg)
            return@withContext Result.failure(IllegalArgumentException(msg))
        }

        _state.value = _state.value.copy(isChecking = true, lastStatus = "Đang kiểm tra bản cập nhật UI...")
        runCatching {
            val manifestReq = Request.Builder().url(manifestUrl).build()
            val manifestBody = client.newCall(manifestReq).execute().use { res ->
                if (!res.isSuccessful) error("HTTP ${res.code} khi tải manifest.json")
                res.body?.string() ?: error("manifest.json trống")
            }

            val manifest = parseManifest(manifestBody, manifestUrl)
            val resolvedBundleUrl = resolveRelativeUrl(manifestUrl, manifest.bundleUrl)
            require(isValidOtaUrl(resolvedBundleUrl)) {
                "URL gói UI trong manifest không hợp lệ."
            }

            if (_state.value.isCustomBundleActive && manifest.version == _state.value.activeVersion) {
                _state.value = _state.value.copy(
                    isChecking = false,
                    lastStatus = "Đang ở bản mới nhất (${manifest.version})"
                )
                return@runCatching false
            }

            _state.value = _state.value.copy(lastStatus = "Đang tải gói giao diện ${manifest.version}...")
            val tmpZip = File(appContext.cacheDir, "ota_ui_bundle.zip")
            if (tmpZip.exists()) tmpZip.delete()

            val bundleReq = Request.Builder().url(resolvedBundleUrl).build()
            client.newCall(bundleReq).execute().use { res ->
                if (!res.isSuccessful) error("HTTP ${res.code} khi tải gói UI")
                val body = res.body ?: error("Gói UI trống")
                FileOutputStream(tmpZip).use { out ->
                    body.byteStream().copyTo(out)
                }
            }

            if (!manifest.sha256.isNullOrBlank()) {
                val actualHash = sha256Hex(tmpZip)
                require(actualHash.equals(manifest.sha256, ignoreCase = true)) {
                    "Mã kiểm tra SHA-256 không khớp (tệp có thể bị hỏng)."
                }
            }

            val stagingDir = File(appContext.filesDir, "ui_bundle_staging")
            if (stagingDir.exists()) stagingDir.deleteRecursively()
            stagingDir.mkdirs()

            extractZipSafely(tmpZip, stagingDir)
            tmpZip.delete()

            require(File(stagingDir, "index.html").isFile) {
                "Gói cập nhật UI thiếu tệp index.html."
            }

            val backupDir = File(appContext.filesDir, "ui_bundle_old")
            if (backupDir.exists()) backupDir.deleteRecursively()
            if (uiBundleDir.exists()) {
                uiBundleDir.renameTo(backupDir)
            }
            if (!stagingDir.renameTo(uiBundleDir)) {
                stagingDir.copyRecursively(uiBundleDir, overwrite = true)
                stagingDir.deleteRecursively()
            }
            if (backupDir.exists()) backupDir.deleteRecursively()

            prefs.edit().putString("ota_version", manifest.version).apply()
            val noteSuffix = if (manifest.notes.isNotBlank()) " — ${manifest.notes}" else ""
            _state.value = _state.value.copy(
                activeVersion = manifest.version,
                availableVersion = null,
                availableNotes = "",
                isCustomBundleActive = true,
                isChecking = false,
                lastStatus = "Đã cập nhật lên ${manifest.version}$noteSuffix"
            )
            true
        }.onFailure { err ->
            _state.value = _state.value.copy(
                isChecking = false,
                lastStatus = "Lỗi cập nhật UI: ${err.message ?: "Không xác định"}"
            )
        }
    }

    companion object {
        fun normalizeInputUrl(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isBlank()) return ""
            return if (trimmed.endsWith(".json", ignoreCase = true)) {
                trimmed
            } else {
                "${trimmed.trimEnd('/')}/manifest.json"
            }
        }

        fun isValidOtaUrl(rawUrl: String): Boolean {
            val uri = runCatching { URI(rawUrl.trim()) }.getOrNull() ?: return false
            val scheme = uri.scheme?.lowercase() ?: return false
            val host = uri.host?.lowercase() ?: return false
            if (scheme == "https") return true
            if (scheme != "http") return false
            return isLocalLanHost(host)
        }

        private fun isLocalLanHost(host: String): Boolean {
            if (host == "localhost" || host == "127.0.0.1" || host == "10.0.2.2" || host.endsWith(".local")) {
                return true
            }
            if (host.startsWith("192.168.") || host.startsWith("10.")) return true
            val parts = host.split('.')
            if (parts.size == 4 && parts[0] == "172") {
                val second = parts[1].toIntOrNull() ?: return false
                return second in 16..31
            }
            return false
        }

        fun parseManifest(jsonText: String, baseUrl: String): OtaManifest {
            val obj = JSONObject(jsonText)
            val version = obj.optString("version").trim()
            require(version.isNotEmpty()) { "manifest.json thiếu trường version" }
            val bundleUrl = obj.optString("bundleUrl").trim().ifEmpty { "ui-bundle.zip" }
            val sha256 = obj.optString("sha256").trim().ifEmpty { null }
            val notes = obj.optString("notes").trim()
            return OtaManifest(
                version = version,
                bundleUrl = resolveRelativeUrl(baseUrl, bundleUrl),
                sha256 = sha256,
                notes = notes
            )
        }

        fun resolveRelativeUrl(baseUrl: String, target: String): String {
            return runCatching { URI(baseUrl).resolve(target).toString() }.getOrDefault(target)
        }

        fun sha256Hex(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { input ->
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    digest.update(buf, 0, read)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        fun extractZipSafely(zipFile: File, destDir: File) {
            val destCanonical = destDir.canonicalPath + File.separator
            ZipInputStream(FileInputStream(zipFile).buffered()).use { zis ->
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val entry = zis.nextEntry ?: break
                    val target = File(destDir, entry.name)
                    val targetCanonical = target.canonicalPath
                    if (!targetCanonical.startsWith(destCanonical) && targetCanonical != destDir.canonicalPath) {
                        throw SecurityException("Phát hiện đường dẫn Zip không an toàn: ${entry.name}")
                    }
                    if (entry.isDirectory) {
                        target.mkdirs()
                    } else {
                        target.parentFile?.mkdirs()
                        FileOutputStream(target).use { fos ->
                            while (true) {
                                val len = zis.read(buf)
                                if (len <= 0) break
                                fos.write(buf, 0, len)
                            }
                        }
                    }
                    zis.closeEntry()
                }
            }
        }
    }
}
