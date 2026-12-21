package com.ytaudio.offline.data.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.playlist.PlaylistInfo
import org.schabi.newpipe.extractor.search.SearchInfo
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import java.net.URI

data class ResolvedTrack(
    val videoId: String,
    val url: String,
    val title: String,
    val artist: String,
    val durationSec: Long,
    val thumbnailUrl: String?
)

data class ResolvedPlaylist(
    val playlistId: String,
    val sourceUrl: String,
    val title: String,
    val uploader: String,
    val thumbnailUrl: String?,
    val tracks: List<ResolvedTrack>
)

enum class AudioQualityPref {
    BEST_ORIGINAL,
    DATA_SAVER
}

data class SelectedAudioStream(
    val streamUrl: String,
    val extension: String,
    val codecInfo: String,
    val bitrateKbps: Int
)

object YouTubeExtractor {

    private val allowedHosts = setOf(
        "youtube.com",
        "www.youtube.com",
        "m.youtube.com",
        "music.youtube.com",
        "youtu.be",
        "www.youtu.be"
    )

    fun isSupportedYouTubeUrl(rawUrl: String): Boolean {
        val trimmed = rawUrl.trim()
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase() ?: return false
        val host = uri.host?.lowercase() ?: return false
        return (scheme == "http" || scheme == "https") && host in allowedHosts
    }

    fun isPlaylistUrl(rawUrl: String): Boolean {
        val uri = runCatching { URI(rawUrl.trim()) }.getOrNull() ?: return false
        val path = uri.path.orEmpty().lowercase()
        val query = uri.rawQuery.orEmpty()
        val listParam = extractQueryParam(query, "list")
        if (listParam.isNullOrBlank()) return false
        if (path.contains("/playlist")) return true
        return !listParam.startsWith("RD")
    }

    fun extractPlaylistId(rawUrl: String): String? {
        val uri = runCatching { URI(rawUrl.trim()) }.getOrNull() ?: return null
        return extractQueryParam(uri.rawQuery.orEmpty(), "list")?.takeIf { it.isNotBlank() }
    }

    fun extractVideoId(rawUrl: String): String? {
        val uri = runCatching { URI(rawUrl.trim()) }.getOrNull() ?: return null
        val host = uri.host?.lowercase().orEmpty()
        val path = uri.path.orEmpty().trim('/')
        if (host.contains("youtu.be")) {
            return path.substringBefore('/').takeIf { it.isNotBlank() }
        }
        val v = extractQueryParam(uri.rawQuery.orEmpty(), "v")
        if (!v.isNullOrBlank()) return v
        if (path.startsWith("shorts/")) {
            return path.removePrefix("shorts/").substringBefore('/').takeIf { it.isNotBlank() }
        }
        if (path.startsWith("live/")) {
            return path.removePrefix("live/").substringBefore('/').takeIf { it.isNotBlank() }
        }
        return null
    }

    private fun extractQueryParam(rawQuery: String, key: String): String? {
        if (rawQuery.isBlank()) return null
        for (pair in rawQuery.split('&')) {
            val idx = pair.indexOf('=')
            val k = if (idx >= 0) pair.substring(0, idx) else pair
            if (k == key && idx >= 0) {
                return pair.substring(idx + 1)
            }
        }
        return null
    }

    fun selectBestAudioStream(
        streams: List<AudioStream>,
        qualityPref: AudioQualityPref = AudioQualityPref.BEST_ORIGINAL
    ): SelectedAudioStream? {
        val candidates = streams.filter {
            it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP && it.content.isNotBlank()
        }
        if (candidates.isEmpty()) return null

        val best = when (qualityPref) {
            AudioQualityPref.BEST_ORIGINAL -> candidates.maxWithOrNull(
                compareBy<AudioStream> {
                    when (it.format) {
                        MediaFormat.WEBMA_OPUS, MediaFormat.OPUS -> 2
                        MediaFormat.M4A -> 2
                        MediaFormat.MP3 -> 1
                        else -> 0
                    }
                }.thenBy { if (it.averageBitrate > 0) it.averageBitrate else it.bitrate / 1000 }
            )
            AudioQualityPref.DATA_SAVER -> {
                val sorted = candidates.sortedWith(
                    compareBy<AudioStream> {
                        val br = if (it.averageBitrate > 0) it.averageBitrate else it.bitrate / 1000
                        if (br in 40..85) 0 else 1
                    }.thenBy {
                        if (it.averageBitrate > 0) it.averageBitrate else it.bitrate / 1000
                    }
                )
                sorted.firstOrNull()
            }
        } ?: return null

        val fmt = best.format
        val ext = when (fmt) {
            MediaFormat.M4A -> "m4a"
            MediaFormat.WEBMA_OPUS, MediaFormat.WEBMA -> "webm"
            MediaFormat.OPUS -> "opus"
            MediaFormat.MP3 -> "mp3"
            else -> fmt?.suffix?.takeIf { it.isNotBlank() } ?: "m4a"
        }
        val bitrate = if (best.averageBitrate > 0) best.averageBitrate else (best.bitrate / 1000).coerceAtLeast(0)
        val codecLabel = best.codec?.takeIf { it.isNotBlank() }
            ?: fmt?.name
            ?: ext.uppercase()

        return SelectedAudioStream(
            streamUrl = best.content,
            extension = ext,
            codecInfo = codecLabel,
            bitrateKbps = bitrate
        )
    }

    suspend fun resolveUrl(rawUrl: String): ResolvedPlaylist = withContext(Dispatchers.IO) {
        val url = rawUrl.trim()
        require(isSupportedYouTubeUrl(url)) {
            "Đường link không phải YouTube hợp lệ."
        }

        if (isPlaylistUrl(url)) {
            val playlistId = extractPlaylistId(url) ?: "pl_${url.hashCode().toUInt().toString(16)}"
            val canonicalPlaylistUrl = "https://www.youtube.com/playlist?list=$playlistId"
            val info = PlaylistInfo.getInfo(ServiceList.YouTube, canonicalPlaylistUrl)
            val allItems = info.relatedItems.toMutableList()
            var nextPage = info.nextPage
            var hasNext = info.hasNextPage()
            var guard = 0
            while (hasNext && nextPage != null && guard < 20) {
                val more = PlaylistInfo.getMoreItems(ServiceList.YouTube, canonicalPlaylistUrl, nextPage)
                allItems.addAll(more.items)
                hasNext = more.hasNextPage()
                nextPage = more.nextPage
                guard++
            }

            val tracks = allItems.mapNotNull { item ->
                val itemUrl = item.url?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val vid = extractVideoId(itemUrl) ?: itemUrl.hashCode().toUInt().toString(16)
                val thumb = item.thumbnails.lastOrNull()?.url
                    ?: "https://i.ytimg.com/vi/$vid/hqdefault.jpg"
                ResolvedTrack(
                    videoId = vid,
                    url = itemUrl,
                    title = item.name?.takeIf { it.isNotBlank() } ?: "Bài hát YouTube",
                    artist = item.uploaderName?.takeIf { it.isNotBlank() } ?: "YouTube",
                    durationSec = item.duration.coerceAtLeast(0L),
                    thumbnailUrl = thumb
                )
            }

            val cover = info.thumbnails.lastOrNull()?.url ?: tracks.firstOrNull()?.thumbnailUrl

            ResolvedPlaylist(
                playlistId = playlistId,
                sourceUrl = canonicalPlaylistUrl,
                title = info.name?.takeIf { it.isNotBlank() } ?: "Danh sách phát YouTube",
                uploader = info.uploaderName?.takeIf { it.isNotBlank() } ?: "YouTube",
                thumbnailUrl = cover,
                tracks = tracks
            )
        } else {
            val info = StreamInfo.getInfo(ServiceList.YouTube, url)
            val vid = extractVideoId(url) ?: info.id?.takeIf { it.isNotBlank() }
                ?: url.hashCode().toUInt().toString(16)
            val thumb = info.thumbnails.lastOrNull()?.url
                ?: "https://i.ytimg.com/vi/$vid/hqdefault.jpg"
            val track = ResolvedTrack(
                videoId = vid,
                url = url,
                title = info.name?.takeIf { it.isNotBlank() } ?: "Video YouTube",
                artist = info.uploaderName?.takeIf { it.isNotBlank() } ?: "YouTube",
                durationSec = info.duration.coerceAtLeast(0L),
                thumbnailUrl = thumb
            )
            ResolvedPlaylist(
                playlistId = SINGLE_TRACKS_PLAYLIST_ID,
                sourceUrl = "https://www.youtube.com",
                title = "Bài hát đã thêm",
                uploader = "YouTube",
                thumbnailUrl = thumb,
                tracks = listOf(track)
            )
        }
    }

    suspend fun fetchBestAudioStream(
        videoUrl: String,
        qualityPref: AudioQualityPref = AudioQualityPref.BEST_ORIGINAL
    ): SelectedAudioStream = withContext(Dispatchers.IO) {
        val info = StreamInfo.getInfo(ServiceList.YouTube, videoUrl)
        selectBestAudioStream(info.audioStreams, qualityPref)
            ?: error("Không tìm thấy luồng âm thanh phù hợp cho video này.")
    }

    suspend fun fetchSearchSuggestions(query: String, limit: Int = 10): List<String> =
        withContext(Dispatchers.IO) {
            val clean = query.trim()
            if (clean.isBlank()) return@withContext emptyList()
            runCatching {
                val encoded = java.net.URLEncoder.encode(clean, "UTF-8")
                val req = Request.Builder()
                    .url("https://suggestqueries.google.com/complete/search?client=firefox&ds=yt&hl=vi&q=$encoded")
                    .header("User-Agent", OkHttpDownloader.USER_AGENT)
                    .build()
                OkHttpDownloader.instance.client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use emptyList()
                    val body = resp.body?.string().orEmpty()
                    val root = org.json.JSONArray(body)
                    val arr = root.optJSONArray(1) ?: return@use emptyList()
                    val out = mutableListOf<String>()
                    for (i in 0 until arr.length()) {
                        val s = arr.optString(i).trim()
                        if (s.isNotBlank() && s !in out) out.add(s)
                        if (out.size >= limit) break
                    }
                    out
                }
            }.getOrDefault(emptyList())
        }

    suspend fun searchYouTube(query: String, limit: Int = 20): List<ResolvedTrack> =
        withContext(Dispatchers.IO) {
            val clean = query.trim()
            if (clean.isBlank()) return@withContext emptyList()

            // Primary: NewPipeExtractor search with explicit "videos" content filter
            val newPipeResults = runCatching {
                val qh = ServiceList.YouTube.searchQHFactory.fromQuery(clean, listOf("videos"), "")
                val info = SearchInfo.getInfo(ServiceList.YouTube, qh)
                info.relatedItems
                    .filterIsInstance<StreamInfoItem>()
                    .filter { !it.url.isNullOrBlank() && it.duration != 0L }
                    .take(limit)
                    .mapNotNull { item ->
                        val itemUrl = item.url?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                        val vid = extractVideoId(itemUrl) ?: return@mapNotNull null
                        val thumb = item.thumbnails.lastOrNull()?.url
                            ?: "https://i.ytimg.com/vi/$vid/hqdefault.jpg"
                        ResolvedTrack(
                            videoId = vid,
                            url = "https://www.youtube.com/watch?v=$vid",
                            title = item.name?.takeIf { it.isNotBlank() } ?: "Bài hát YouTube",
                            artist = item.uploaderName?.takeIf { it.isNotBlank() } ?: "YouTube",
                            durationSec = item.duration.coerceAtLeast(0L),
                            thumbnailUrl = thumb
                        )
                    }
            }.getOrNull().orEmpty()

            if (newPipeResults.isNotEmpty()) return@withContext newPipeResults

            // Reliable fallback: YouTube Innertube JSON search
            searchViaInnertube(clean, limit)
        }

    private fun searchViaInnertube(query: String, limit: Int): List<ResolvedTrack> {
        val bodyJson = JSONObject()
            .put("query", query)
            .put("params", "EgIQAQ%3D%3D")
            .put(
                "context",
                JSONObject().put(
                    "client",
                    JSONObject()
                        .put("clientName", "WEB")
                        .put("clientVersion", "2.20250101.00.00")
                        .put("hl", "vi")
                        .put("gl", "VN")
                )
            )
            .toString()

        val req = Request.Builder()
            .url("https://www.youtube.com/youtubei/v1/search?prettyPrint=false")
            .header("User-Agent", OkHttpDownloader.USER_AGENT)
            .header("Content-Type", "application/json")
            .post(bodyJson.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        val respBody = OkHttpDownloader.instance.client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("YouTube Search HTTP ${resp.code}")
            resp.body?.string().orEmpty()
        }
        val out = mutableListOf<ResolvedTrack>()
        val seen = mutableSetOf<String>()
        collectInnertubeVideos(JSONObject(respBody), out, seen, limit)
        return out
    }

    private fun collectInnertubeVideos(
        node: Any?,
        out: MutableList<ResolvedTrack>,
        seen: MutableSet<String>,
        limit: Int
    ) {
        if (out.size >= limit || node == null) return
        when (node) {
            is JSONObject -> {
                val renderer = node.optJSONObject("videoRenderer")
                if (renderer != null) {
                    val vid = renderer.optString("videoId", "")
                    if (vid.isNotBlank() && seen.add(vid)) {
                        val title = extractInnertubeText(renderer.optJSONObject("title")) ?: "Bài hát YouTube"
                        val artist = extractInnertubeText(renderer.optJSONObject("ownerText"))
                            ?: extractInnertubeText(renderer.optJSONObject("shortBylineText"))
                            ?: "YouTube"
                        val durText = extractInnertubeText(renderer.optJSONObject("lengthText")).orEmpty()
                        val durSec = parseDurationText(durText)
                        val thumbs = renderer.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
                        val thumb = thumbs?.optJSONObject(thumbs.length() - 1)?.optString("url")
                            ?.takeIf { it.isNotBlank() }
                            ?: "https://i.ytimg.com/vi/$vid/hqdefault.jpg"
                        if (durSec > 0L) {
                            out.add(
                                ResolvedTrack(
                                    videoId = vid,
                                    url = "https://www.youtube.com/watch?v=$vid",
                                    title = title,
                                    artist = artist,
                                    durationSec = durSec,
                                    thumbnailUrl = thumb
                                )
                            )
                        }
                    }
                    return
                }
                val keys = node.keys()
                while (keys.hasNext() && out.size < limit) {
                    collectInnertubeVideos(node.opt(keys.next()), out, seen, limit)
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    if (out.size >= limit) break
                    collectInnertubeVideos(node.opt(i), out, seen, limit)
                }
            }
        }
    }

    private fun extractInnertubeText(obj: JSONObject?): String? {
        if (obj == null) return null
        val simple = obj.optString("simpleText", "")
        if (simple.isNotBlank()) return simple
        val runs = obj.optJSONArray("runs") ?: return null
        val sb = StringBuilder()
        for (i in 0 until runs.length()) {
            sb.append(runs.optJSONObject(i)?.optString("text", "").orEmpty())
        }
        return sb.toString().takeIf { it.isNotBlank() }
    }

    private fun parseDurationText(text: String): Long {
        val parts = text.trim().split(':').mapNotNull { it.toLongOrNull() }
        return when (parts.size) {
            2 -> parts[0] * 60L + parts[1]
            3 -> parts[0] * 3600L + parts[1] * 60L + parts[2]
            else -> 0L
        }
    }

    fun formatDuration(seconds: Long): String {
        if (seconds <= 0) return "--:--"
        val hrs = seconds / 3600
        val mins = (seconds % 3600) / 60
        val secs = seconds % 60
        return if (hrs > 0) {
            "%d:%02d:%02d".format(hrs, mins, secs)
        } else {
            "%d:%02d".format(mins, secs)
        }
    }

    const val SINGLE_TRACKS_PLAYLIST_ID = "singles_collection"
}
