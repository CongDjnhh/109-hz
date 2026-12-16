package com.ytaudio.offline.data.cache

import android.content.Context
import com.ytaudio.offline.data.network.OkHttpDownloader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap

class OfflineCacheManager(context: Context) {

    private val videoLocks = ConcurrentHashMap<String, Mutex>()

    private fun lockFor(safeId: String): Mutex =
        videoLocks.computeIfAbsent(safeId) { Mutex() }

    private val audioDir = File(context.filesDir, "offline_audio").apply {
        mkdirs()
        File(this, ".nomedia").apply { if (!exists()) createNewFile() }
    }

    private val thumbDir = File(context.filesDir, "offline_thumbs").apply {
        mkdirs()
        File(this, ".nomedia").apply { if (!exists()) createNewFile() }
    }

    suspend fun downloadAudioToPrivateCache(
        videoId: String,
        streamUrl: String,
        extension: String,
        onProgress: suspend (Int) -> Unit
    ): File = withContext(Dispatchers.IO) {
        val safeId = sanitizeId(videoId)
        val safeExt = extension.lowercase().replace(Regex("[^a-z0-9]"), "").ifBlank { "m4a" }
        lockFor("audio_$safeId").withLock {
            val finalFile = File(audioDir, "$safeId.$safeExt")
            if (finalFile.exists() && finalFile.length() > 0L) {
                onProgress(100)
                return@withLock finalFile
            }

            val partFile = File(audioDir, "$safeId.$safeExt.part")
            var offset = if (partFile.exists() && partFile.length() > 0L) partFile.length() else 0L
            val client = OkHttpDownloader.instance.client
            val chunkSize = 512L * 1024L
            var totalBytes = -1L
            var lastPct = -1
            var retriedFromZero = false

            try {
                var shouldContinue = true
                val buffer = ByteArray(32 * 1024)
                while (shouldContinue && (totalBytes < 0L || offset < totalBytes)) {
                    currentCoroutineContext().ensureActive()
                    val rangeEnd = if (totalBytes > 0L) {
                        minOf(offset + chunkSize - 1L, totalBytes - 1L)
                    } else {
                        offset + chunkSize - 1L
                    }
                    val request = Request.Builder()
                        .url(streamUrl)
                        .header("User-Agent", OkHttpDownloader.USER_AGENT)
                        .header("Range", "bytes=$offset-$rangeEnd")
                        .build()

                    val call = client.newCall(request)
                    call.execute().use { response ->
                        if (response.code == 416 && offset > 0L && !retriedFromZero) {
                            retriedFromZero = true
                            partFile.delete()
                            offset = 0L
                            totalBytes = -1L
                            return@use
                        }
                        if (!response.isSuccessful && response.code != 206) {
                            error("HTTP ${response.code} khi tải luồng âm thanh")
                        }
                        val body = response.body ?: error("Phản hồi luồng âm thanh trống")

                        val appendMode: Boolean
                        if (response.code == 206) {
                            val contentRange = response.header("Content-Range")
                            val parsedTotal = contentRange?.substringAfter('/')?.toLongOrNull()
                            if (parsedTotal != null && parsedTotal > 0L) {
                                totalBytes = parsedTotal
                            }
                            appendMode = offset > 0L
                        } else {
                            // Server ignored Range header and sent full stream from byte 0
                            offset = 0L
                            totalBytes = body.contentLength()
                            appendMode = false
                        }

                        var chunkCopied = 0L
                        FileOutputStream(partFile, appendMode).use { output ->
                            body.byteStream().use { input ->
                                while (true) {
                                    currentCoroutineContext().ensureActive()
                                    val read = input.read(buffer)
                                    if (read == -1) break
                                    output.write(buffer, 0, read)
                                    offset += read
                                    chunkCopied += read
                                    if (totalBytes > 0L) {
                                        val pct = ((offset * 100L) / totalBytes).toInt().coerceIn(0, 99)
                                        if (pct != lastPct) {
                                            lastPct = pct
                                            onProgress(pct)
                                        }
                                    }
                                }
                            }
                            output.flush()
                        }

                        if (response.code != 206 || chunkCopied == 0L) {
                            shouldContinue = false
                        }
                    }
                }
            } catch (ce: CancellationException) {
                // Keep .part file intact so a later Resume continues from the saved offset
                throw ce
            }

            if (totalBytes > 0L && offset < totalBytes) {
                error("Tải thiếu dữ liệu âm thanh ($offset/$totalBytes bytes)")
            }
            if (!partFile.exists() || partFile.length() < 1024L) {
                partFile.delete()
                error("Dữ liệu âm thanh tải về không hợp lệ")
            }

            if (!partFile.renameTo(finalFile)) {
                partFile.copyTo(finalFile, overwrite = true)
                partFile.delete()
            }
            invalidateSizeCache()
            onProgress(100)
            finalFile
        }
    }

    suspend fun downloadThumbToPrivateCache(videoId: String, thumbUrl: String?): File? =
        withContext(Dispatchers.IO) {
            if (thumbUrl.isNullOrBlank()) return@withContext null
            val safeId = sanitizeId(videoId)
            val target = File(thumbDir, "$safeId.jpg")
            if (target.exists() && target.length() > 0L) return@withContext target

            runCatching {
                val candidates = buildList {
                    // Try high-res YouTube artwork first to avoid low-res 4:3 letterboxed thumbnails
                    if (thumbUrl.contains("i.ytimg.com/vi/")) {
                        add("https://i.ytimg.com/vi/$safeId/maxresdefault.jpg")
                        add("https://i.ytimg.com/vi/$safeId/sddefault.jpg")
                    }
                    add(thumbUrl)
                }
                for (candidateUrl in candidates) {
                    val request = Request.Builder()
                        .url(candidateUrl)
                        .header("User-Agent", OkHttpDownloader.USER_AGENT)
                        .build()
                    val saved = OkHttpDownloader.instance.client.newCall(request).execute().use { res ->
                        if (!res.isSuccessful) return@use null
                        val bytes = res.body?.bytes() ?: return@use null
                        if (bytes.size < 2048) return@use null
                        target.writeBytes(bytes)
                        target
                    }
                    if (saved != null) return@runCatching saved
                }
                null
            }.getOrNull()
        }

    @Volatile
    private var cachedTotalBytes: Long = -1L

    fun invalidateSizeCache() {
        cachedTotalBytes = -1L
    }

    fun deleteAudioIfUnreferenced(audioPath: String?, thumbPath: String?) {
        audioPath?.let { File(it).takeIf { f -> f.exists() }?.delete() }
        thumbPath?.let { File(it).takeIf { f -> f.exists() }?.delete() }
        invalidateSizeCache()
    }

    fun cleanupOrphanedFiles(
        referencedAudioPaths: Set<String>,
        referencedThumbPaths: Set<String>
    ): Int {
        val canonicalAudio = referencedAudioPaths.mapNotNull {
            runCatching { File(it).canonicalPath }.getOrNull()
        }.toSet()
        val canonicalThumb = referencedThumbPaths.mapNotNull {
            runCatching { File(it).canonicalPath }.getOrNull()
        }.toSet()

        var removed = 0
        audioDir.listFiles()?.forEach { file ->
            if (!file.isFile || file.name == ".nomedia" || file.name.endsWith(".part")) return@forEach
            val cp = runCatching { file.canonicalPath }.getOrNull() ?: return@forEach
            if (cp !in canonicalAudio && file.delete()) {
                removed++
            }
        }
        thumbDir.listFiles()?.forEach { file ->
            if (!file.isFile || file.name == ".nomedia") return@forEach
            val cp = runCatching { file.canonicalPath }.getOrNull() ?: return@forEach
            if (cp !in canonicalThumb && file.delete()) {
                removed++
            }
        }
        if (removed > 0) invalidateSizeCache()
        return removed
    }

    fun totalCacheBytes(): Long {
        val cached = cachedTotalBytes
        if (cached >= 0L) return cached
        return refreshTotalCacheBytes()
    }

    fun refreshTotalCacheBytes(): Long {
        val audioBytes = audioDir.listFiles()?.sumOf { it.length() } ?: 0L
        val thumbBytes = thumbDir.listFiles()?.sumOf { it.length() } ?: 0L
        val total = audioBytes + thumbBytes
        cachedTotalBytes = total
        return total
    }

    fun clearAllCacheFiles() {
        audioDir.listFiles()?.forEach { if (it.name != ".nomedia") it.delete() }
        thumbDir.listFiles()?.forEach { if (it.name != ".nomedia") it.delete() }
    }

    private fun sanitizeId(raw: String): String =
        raw.replace(Regex("[^A-Za-z0-9_-]"), "_").ifBlank { "track" }
}
