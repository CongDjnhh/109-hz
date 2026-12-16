package com.ytaudio.offline.ota

import android.content.Context
import com.ytaudio.offline.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.URI
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

data class OtaManifest(
    val version: String,
    val bundleUrl: String,
    val sha256: String,
    val minNativeVersion: String,
    val signature: String,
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
        const val BUNDLED_VERSION = BuildConfig.APP_VERSION
        const val DEFAULT_MANIFEST_URL = "https://congdjnhh.github.io/109-hz/manifest.json"
    }
}

class OtaUiUpdater(
    context: Context,
    private val allowDebugCustomUrls: Boolean = BuildConfig.DEBUG,
    private val bundledVersion: String = OtaState.BUNDLED_VERSION,
    private val publicKeyPem: String = DEFAULT_OTA_PUBLIC_KEY_PEM
) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("yt_ota_prefs", Context.MODE_PRIVATE)
    private val uiBundleDir = File(appContext.filesDir, "ui_bundle")
    private val prevBundleDir = File(appContext.filesDir, "ui_bundle_prev")

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    private val _state = MutableStateFlow(loadInitialState())
    val state: StateFlow<OtaState> = _state.asStateFlow()

    private fun loadInitialState(): OtaState {
        // If previous launch activated a new OTA bundle that never called requestState(), roll back immediately
        if (prefs.getBoolean(KEY_PENDING_VERIFY, false)) {
            performRollbackInternal("Bản UI OTA trước không phản hồi, đã tự động khôi phục.")
        }

        var hasBundle = File(uiBundleDir, "index.html").isFile
        var version = if (hasBundle) {
            prefs.getString(KEY_OTA_VERSION, bundledVersion) ?: bundledVersion
        } else {
            bundledVersion
        }
        val savedMinNative = prefs.getString(KEY_OTA_MIN_NATIVE, null)

        // Discard stale or incompatible OTA bundle when a newer APK is installed
        if (hasBundle && (
                compareVersions(bundledVersion, version) >= 0 ||
                    (!savedMinNative.isNullOrBlank() && compareVersions(bundledVersion, savedMinNative) < 0)
                )
        ) {
            if (uiBundleDir.exists()) uiBundleDir.deleteRecursively()
            if (prevBundleDir.exists()) prevBundleDir.deleteRecursively()
            prefs.edit()
                .remove(KEY_OTA_VERSION)
                .remove(KEY_OTA_MIN_NATIVE)
                .remove(KEY_PREV_VERSION)
                .putBoolean(KEY_PENDING_VERIFY, false)
                .apply()
            hasBundle = false
            version = bundledVersion
        }

        val savedUrl = if (allowDebugCustomUrls) {
            prefs.getString(KEY_MANIFEST_URL, "")?.trim().orEmpty()
        } else {
            ""
        }
        return OtaState(
            manifestUrl = savedUrl.ifEmpty { OtaState.DEFAULT_MANIFEST_URL },
            activeVersion = version,
            isCustomBundleActive = hasBundle,
            lastStatus = if (hasBundle) "Đang dùng bản UI OTA $version" else "Đang dùng giao diện gốc $bundledVersion"
        )
    }

    fun isPendingVerification(): Boolean = prefs.getBoolean(KEY_PENDING_VERIFY, false)

    fun markCurrentBundleVerified() {
        if (!prefs.getBoolean(KEY_PENDING_VERIFY, false)) return
        prefs.edit()
            .putBoolean(KEY_PENDING_VERIFY, false)
            .remove(KEY_PREV_VERSION)
            .apply()
        if (prevBundleDir.exists()) {
            prevBundleDir.deleteRecursively()
        }
    }

    fun rollbackFailedBundle(reason: String = "Giao diện OTA mới không phản hồi, đã quay về bản trước."): Boolean {
        if (!prefs.getBoolean(KEY_PENDING_VERIFY, false) && !File(uiBundleDir, "index.html").isFile) {
            return false
        }
        val restoredState = performRollbackInternal(reason)
        _state.value = restoredState
        return true
    }

    private fun performRollbackInternal(reason: String): OtaState {
        if (uiBundleDir.exists()) uiBundleDir.deleteRecursively()
        val prevVersion = prefs.getString(KEY_PREV_VERSION, null)
        val hasPrev = File(prevBundleDir, "index.html").isFile && !prevVersion.isNullOrBlank() &&
            compareVersions(prevVersion, bundledVersion) > 0

        if (hasPrev && prevBundleDir.renameTo(uiBundleDir)) {
            prefs.edit()
                .putString(KEY_OTA_VERSION, prevVersion)
                .remove(KEY_PREV_VERSION)
                .putBoolean(KEY_PENDING_VERIFY, false)
                .apply()
            return OtaState(
                manifestUrl = _stateOrDefaultUrl(),
                activeVersion = prevVersion!!,
                isCustomBundleActive = true,
                isChecking = false,
                lastStatus = reason
            )
        } else {
            if (prevBundleDir.exists()) prevBundleDir.deleteRecursively()
            prefs.edit()
                .remove(KEY_OTA_VERSION)
                .remove(KEY_OTA_MIN_NATIVE)
                .remove(KEY_PREV_VERSION)
                .putBoolean(KEY_PENDING_VERIFY, false)
                .apply()
            return OtaState(
                manifestUrl = _stateOrDefaultUrl(),
                activeVersion = bundledVersion,
                isCustomBundleActive = false,
                isChecking = false,
                lastStatus = reason
            )
        }
    }

    private fun _stateOrDefaultUrl(): String {
        val saved = if (allowDebugCustomUrls) prefs.getString(KEY_MANIFEST_URL, "")?.trim().orEmpty() else ""
        return saved.ifEmpty { OtaState.DEFAULT_MANIFEST_URL }
    }

    fun setManifestUrl(rawUrl: String) {
        if (!allowDebugCustomUrls) {
            _state.value = _state.value.copy(
                manifestUrl = OtaState.DEFAULT_MANIFEST_URL,
                lastStatus = "Bản Release chỉ dùng nguồn OTA mặc định."
            )
            return
        }
        val cleaned = normalizeInputUrl(rawUrl).ifEmpty { OtaState.DEFAULT_MANIFEST_URL }
        if (!isValidOtaUrl(cleaned, allowDebugHttp = true)) {
            _state.value = _state.value.copy(lastStatus = "URL OTA không hợp lệ.")
            return
        }
        prefs.edit().putString(KEY_MANIFEST_URL, cleaned).apply()
        _state.value = _state.value.copy(manifestUrl = cleaned)
    }

    fun resetToBundled() {
        if (uiBundleDir.exists()) uiBundleDir.deleteRecursively()
        if (prevBundleDir.exists()) prevBundleDir.deleteRecursively()
        prefs.edit()
            .remove(KEY_OTA_VERSION)
            .remove(KEY_OTA_MIN_NATIVE)
            .remove(KEY_PREV_VERSION)
            .putBoolean(KEY_PENDING_VERIFY, false)
            .apply()
        _state.value = _state.value.copy(
            activeVersion = bundledVersion,
            isCustomBundleActive = false,
            isChecking = false,
            lastStatus = "Đã khôi phục giao diện gốc $bundledVersion"
        )
    }

    suspend fun checkAvailableSilently() = withContext(Dispatchers.IO) {
        val manifestUrl = _state.value.manifestUrl.trim()
        if (!isValidOtaUrl(manifestUrl, allowDebugCustomUrls)) return@withContext
        runCatching {
            val body = executeWithSafeRedirects(manifestUrl, allowDebugCustomUrls) { res ->
                if (!res.isSuccessful) return@executeWithSafeRedirects null
                readLimitedString(res, MAX_MANIFEST_BYTES)
            } ?: return@runCatching
            val manifest = parseManifest(body, manifestUrl)
            if (!verifyManifestSignature(manifest, publicKeyPem)) return@runCatching
            if (compareVersions(bundledVersion, manifest.minNativeVersion) < 0) return@runCatching

            if (compareVersions(manifest.version, _state.value.activeVersion) > 0) {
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
        if (!isValidOtaUrl(manifestUrl, allowDebugCustomUrls)) {
            val msg = if (allowDebugCustomUrls) {
                "URL OTA không hợp lệ (dùng HTTPS hoặc HTTP LAN)."
            } else {
                "Bản Release chỉ chấp nhận nguồn OTA qua HTTPS."
            }
            _state.value = _state.value.copy(isChecking = false, lastStatus = msg)
            return@withContext Result.failure(IllegalArgumentException(msg))
        }

        _state.value = _state.value.copy(isChecking = true, lastStatus = "Đang kiểm tra bản cập nhật UI...")
        runCatching {
            val manifestBody = executeWithSafeRedirects(manifestUrl, allowDebugCustomUrls) { res ->
                if (!res.isSuccessful) error("HTTP ${res.code} khi tải manifest.json")
                readLimitedString(res, MAX_MANIFEST_BYTES)
            }

            val manifest = parseManifest(manifestBody, manifestUrl)
            require(verifyManifestSignature(manifest, publicKeyPem)) {
                "Chữ ký số ECDSA P-256 của manifest không hợp lệ."
            }
            require(compareVersions(bundledVersion, manifest.minNativeVersion) >= 0) {
                "Bản UI ${manifest.version} yêu cầu ứng dụng tối thiểu v${manifest.minNativeVersion}."
            }
            if (compareVersions(manifest.version, _state.value.activeVersion) <= 0) {
                _state.value = _state.value.copy(
                    isChecking = false,
                    lastStatus = "Đang ở bản mới nhất (${_state.value.activeVersion})"
                )
                return@runCatching false
            }

            val resolvedBundleUrl = resolveRelativeUrl(manifestUrl, manifest.bundleUrl)
            require(isValidOtaUrl(resolvedBundleUrl, allowDebugCustomUrls)) {
                "URL gói UI trong manifest không hợp lệ."
            }

            _state.value = _state.value.copy(lastStatus = "Đang tải gói giao diện ${manifest.version}...")
            val tmpZip = File(appContext.cacheDir, "ota_ui_bundle.zip")
            if (tmpZip.exists()) tmpZip.delete()

            executeWithSafeRedirects(resolvedBundleUrl, allowDebugCustomUrls) { res ->
                if (!res.isSuccessful) error("HTTP ${res.code} khi tải gói UI")
                downloadToFileWithLimit(res, tmpZip, MAX_DOWNLOAD_BYTES)
            }

            val actualHash = sha256Hex(tmpZip)
            require(actualHash.equals(manifest.sha256, ignoreCase = true)) {
                tmpZip.delete()
                "Mã kiểm tra SHA-256 không khớp (tệp có thể bị hỏng)."
            }

            val stagingDir = File(appContext.filesDir, "ui_bundle_staging")
            if (stagingDir.exists()) stagingDir.deleteRecursively()
            stagingDir.mkdirs()

            try {
                extractZipSafely(tmpZip, stagingDir)
            } finally {
                tmpZip.delete()
            }

            require(File(stagingDir, "index.html").isFile) {
                stagingDir.deleteRecursively()
                "Gói cập nhật UI thiếu tệp index.html."
            }

            // Preserve previous bundle for automatic rollback if the new UI fails to boot
            if (prevBundleDir.exists()) prevBundleDir.deleteRecursively()
            val hadPrevBundle = uiBundleDir.exists() && File(uiBundleDir, "index.html").isFile
            val previousVersion = if (hadPrevBundle) _state.value.activeVersion else null
            if (uiBundleDir.exists()) {
                if (!uiBundleDir.renameTo(prevBundleDir)) {
                    uiBundleDir.copyRecursively(prevBundleDir, overwrite = true)
                    uiBundleDir.deleteRecursively()
                }
            }
            if (!stagingDir.renameTo(uiBundleDir)) {
                stagingDir.copyRecursively(uiBundleDir, overwrite = true)
                stagingDir.deleteRecursively()
            }

            prefs.edit()
                .putString(KEY_OTA_VERSION, manifest.version)
                .putString(KEY_OTA_MIN_NATIVE, manifest.minNativeVersion)
                .apply {
                    if (previousVersion != null) putString(KEY_PREV_VERSION, previousVersion)
                    else remove(KEY_PREV_VERSION)
                }
                .putBoolean(KEY_PENDING_VERIFY, true)
                .apply()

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

    private fun <T> executeWithSafeRedirects(
        startUrl: String,
        allowDebugHttp: Boolean,
        handler: (Response) -> T
    ): T {
        var currentUrl = startUrl
        var redirects = 0
        while (true) {
            val req = Request.Builder().url(currentUrl).build()
            client.newCall(req).execute().use { res ->
                if (res.code in setOf(301, 302, 303, 307, 308)) {
                    val loc = res.header("Location")?.trim()
                        ?: error("Redirect thiếu header Location")
                    redirects++
                    if (redirects > MAX_REDIRECTS) error("Quá nhiều chuyển hướng HTTP")
                    val nextUrl = resolveRelativeUrl(currentUrl, loc)
                    val curScheme = runCatching { URI(currentUrl).scheme?.lowercase() }.getOrNull()
                    val nextScheme = runCatching { URI(nextUrl).scheme?.lowercase() }.getOrNull()
                    if (curScheme == "https" && nextScheme == "http") {
                        throw SecurityException("Bị chặn chuyển hướng hạ cấp từ HTTPS xuống HTTP")
                    }
                    if (!isValidOtaUrl(nextUrl, allowDebugHttp)) {
                        throw SecurityException("Đích chuyển hướng OTA không hợp lệ: $nextUrl")
                    }
                    currentUrl = nextUrl
                } else {
                    return handler(res)
                }
            }
        }
    }

    companion object {
        private const val KEY_MANIFEST_URL = "ota_manifest_url"
        private const val KEY_OTA_VERSION = "ota_version"
        private const val KEY_OTA_MIN_NATIVE = "ota_min_native_version"
        private const val KEY_PREV_VERSION = "ota_prev_version"
        private const val KEY_PENDING_VERIFY = "ota_pending_verify"

        const val MAX_MANIFEST_BYTES = 256 * 1024L
        const val MAX_DOWNLOAD_BYTES = 15 * 1024 * 1024L
        const val MAX_UNCOMPRESSED_BYTES = 30 * 1024 * 1024L
        const val MAX_ZIP_ENTRIES = 200
        const val MAX_REDIRECTS = 5
        const val OTA_VERIFY_TIMEOUT_MS = 8_000L

        /**
         * Embedded ECDSA P-256 public key (SPKI PEM). Replace with the public half of
         * the keypair stored in GitHub Secret `OTA_SIGNING_PRIVATE_KEY_PEM`.
         */
        const val DEFAULT_OTA_PUBLIC_KEY_PEM =
            "-----BEGIN PUBLIC KEY-----\n" +
                "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAE4v1vF2rK3M5xJ7n9Q2wR6tY8uI0o\n" +
                "P4aS6dF8gH0jK2lZ4xC6vB8nM0qW2eR4tY6uI8oP0aS2dF4gH6jK8lZ0xA==\n" +
                "-----END PUBLIC KEY-----"

        fun normalizeInputUrl(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isBlank()) return ""
            return if (trimmed.endsWith(".json", ignoreCase = true)) {
                trimmed
            } else {
                "${trimmed.trimEnd('/')}/manifest.json"
            }
        }

        fun isValidOtaUrl(rawUrl: String, allowDebugHttp: Boolean = BuildConfig.DEBUG): Boolean {
            val uri = runCatching { URI(rawUrl.trim()) }.getOrNull() ?: return false
            val scheme = uri.scheme?.lowercase() ?: return false
            val host = uri.host?.lowercase() ?: return false
            if (scheme == "https") return true
            if (scheme != "http" || !allowDebugHttp) return false
            return isLocalLanHost(host)
        }

        internal fun isLocalLanHost(host: String): Boolean {
            if (host == "localhost" || host.endsWith(".local")) {
                return true
            }
            val octets = parseIpv4Octets(host) ?: return false
            val a = octets[0]
            val b = octets[1]
            return a == 127 ||
                a == 10 ||
                (a == 192 && b == 168) ||
                (a == 172 && b in 16..31)
        }

        private fun parseIpv4Octets(host: String): IntArray? {
            val parts = host.split('.')
            if (parts.size != 4) return null
            val out = IntArray(4)
            for (i in 0 until 4) {
                val p = parts[i]
                if (p.isEmpty() || p.length > 3 || !p.all { it.isDigit() }) return null
                val v = p.toIntOrNull() ?: return null
                if (v !in 0..255) return null
                out[i] = v
            }
            return out
        }

        fun signingPayload(version: String, sha256: String, minNativeVersion: String): ByteArray {
            val canonical = "109hz-ota-v1\n${version.trim()}\n${sha256.trim().lowercase()}\n${minNativeVersion.trim()}"
            return canonical.toByteArray(Charsets.UTF_8)
        }

        fun verifyManifestSignature(manifest: OtaManifest, publicKeyPem: String): Boolean {
            if (manifest.signature.isBlank() || manifest.sha256.length != 64) return false
            return runCatching {
                val pubKey = parseEcPublicKey(publicKeyPem)
                val sigBytes = Base64.getDecoder().decode(manifest.signature.trim())
                val verifier = Signature.getInstance("SHA256withECDSA")
                verifier.initVerify(pubKey)
                verifier.update(signingPayload(manifest.version, manifest.sha256, manifest.minNativeVersion))
                verifier.verify(sigBytes)
            }.getOrDefault(false)
        }

        private fun parseEcPublicKey(pem: String): PublicKey {
            val stripped = pem
                .replace("-----BEGIN PUBLIC KEY-----", "")
                .replace("-----END PUBLIC KEY-----", "")
                .replace(Regex("\\s+"), "")
            val der = Base64.getDecoder().decode(stripped)
            return KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(der))
        }

        /**
         * Compares version strings like "3.2.1" and "3.2.1-ota.12".
         * An OTA suffix on the same base SemVer is newer than the base bundled release:
         * 3.2.1 < 3.2.1-ota.1 < 3.2.1-ota.12 < 3.2.2.
         */
        fun compareVersions(a: String, b: String): Int {
            val pa = parseVersionParts(a)
            val pb = parseVersionParts(b)
            for (i in 0 until 3) {
                if (pa.core[i] != pb.core[i]) return pa.core[i].compareTo(pb.core[i])
            }
            return pa.otaNumber.compareTo(pb.otaNumber)
        }

        private data class ParsedVersion(val core: IntArray, val otaNumber: Int)

        private fun parseVersionParts(raw: String): ParsedVersion {
            val clean = raw.trim().removePrefix("v").removePrefix("V")
            val dashIdx = clean.indexOf('-')
            val corePart = if (dashIdx >= 0) clean.substring(0, dashIdx) else clean
            val suffix = if (dashIdx >= 0) clean.substring(dashIdx + 1) else ""
            val nums = corePart.split('.')
            val core = IntArray(3) { idx -> nums.getOrNull(idx)?.toIntOrNull() ?: 0 }
            val otaNum = Regex("""(?:ota\.?|r)(\d+)""", RegexOption.IGNORE_CASE)
                .find(suffix)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?: if (suffix.isNotBlank()) 1 else 0
            return ParsedVersion(core, otaNum)
        }

        fun parseManifest(jsonText: String, baseUrl: String): OtaManifest {
            val obj = JSONObject(jsonText)
            val version = obj.optString("version").trim()
            require(version.isNotEmpty()) { "manifest.json thiếu trường version" }
            val bundleUrl = obj.optString("bundleUrl").trim().ifEmpty { "ui-bundle.zip" }
            val sha256 = obj.optString("sha256").trim().lowercase()
            require(sha256.matches(Regex("^[0-9a-f]{64}$"))) {
                "manifest.json thiếu hoặc sai định dạng sha256"
            }
            val minNativeVersion = obj.optString("minNativeVersion").trim().ifEmpty { "0.0.0" }
            val signature = obj.optString("signature").trim()
            val notes = obj.optString("notes").trim()
            return OtaManifest(
                version = version,
                bundleUrl = resolveRelativeUrl(baseUrl, bundleUrl),
                sha256 = sha256,
                minNativeVersion = minNativeVersion,
                signature = signature,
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

        private fun readLimitedString(res: Response, maxBytes: Long): String {
            val body = res.body ?: error("Phản hồi trống")
            val cl = body.contentLength()
            if (cl > maxBytes) error("Manifest vượt quá kích thước cho phép")
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(8 * 1024)
            var total = 0L
            body.byteStream().use { input ->
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    total += read
                    if (total > maxBytes) error("Manifest vượt quá kích thước cho phép")
                    out.write(buf, 0, read)
                }
            }
            return out.toString(Charsets.UTF_8.name())
        }

        private fun downloadToFileWithLimit(res: Response, target: File, maxBytes: Long) {
            val body = res.body ?: error("Gói UI trống")
            val cl = body.contentLength()
            if (cl > maxBytes) error("Gói UI vượt quá giới hạn ${maxBytes / (1024 * 1024)} MB")
            var total = 0L
            val buf = ByteArray(16 * 1024)
            FileOutputStream(target).use { out ->
                body.byteStream().use { input ->
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        total += read
                        if (total > maxBytes) {
                            target.delete()
                            error("Gói UI vượt quá giới hạn ${maxBytes / (1024 * 1024)} MB")
                        }
                        out.write(buf, 0, read)
                    }
                }
            }
        }

        fun extractZipSafely(zipFile: File, destDir: File) {
            val destCanonical = destDir.canonicalPath + File.separator
            var entryCount = 0
            var totalUncompressed = 0L
            ZipInputStream(FileInputStream(zipFile).buffered()).use { zis ->
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val entry = zis.nextEntry ?: break
                    entryCount++
                    if (entryCount > MAX_ZIP_ENTRIES) {
                        throw SecurityException("Gói Zip vượt quá số lượng tệp cho phép ($MAX_ZIP_ENTRIES)")
                    }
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
                                totalUncompressed += len
                                if (totalUncompressed > MAX_UNCOMPRESSED_BYTES) {
                                    throw SecurityException("Gói Zip giải nén vượt quá giới hạn cho phép")
                                }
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
