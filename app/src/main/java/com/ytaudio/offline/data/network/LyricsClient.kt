package com.ytaudio.offline.data.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

data class LyricsResult(
    val syncedLyrics: String?,
    val plainLyrics: String?
)

/**
 * Fetches time-synced (.lrc) and plain lyrics from the public LRCLIB API.
 * Cleans typical YouTube video title decorations (e.g. "[Official MV]", "(Lyrics)")
 * to maximize match accuracy.
 */
object LyricsClient {

    private val BRACKET_NOISE = Regex(
        """[\(\[\{][^)\]\}]*(official|mv|music\s*video|lyric|lyrics|audio|hd|4k|prod\.|visualizer|live|cover|remix|sped\s*up|slowed|topic)[^)\]\}]*[\)\]\}]""",
        RegexOption.IGNORE_CASE
    )
    private val TRAILING_NOISE = Regex("""\s*[-|•]\s*(official\s*m/?v|official\s*video|official\s*audio|lyrics).*$""", RegexOption.IGNORE_CASE)
    private val ARTIST_SUFFIX = Regex("""\s*-\s*Topic$""", RegexOption.IGNORE_CASE)

    fun cleanTrackQuery(rawTitle: String, rawArtist: String): Pair<String, String> {
        var title = rawTitle
            .replace(BRACKET_NOISE, " ")
            .replace(TRAILING_NOISE, "")
            .replace(Regex("""\s+"""), " ")
            .trim()
        var artist = rawArtist
            .replace(ARTIST_SUFFIX, "")
            .replace("Official", "", ignoreCase = true)
            .replace(Regex("""\s+"""), " ")
            .trim()

        // If YouTube title has "Artist - Song Title", split for cleaner search
        val dashIdx = title.indexOf(" - ")
        if (dashIdx in 2..(title.length - 3)) {
            val left = title.substring(0, dashIdx).trim()
            val right = title.substring(dashIdx + 3).trim()
            if (right.length >= 2) {
                artist = left
                title = right
            }
        }
        return title to artist
    }

    suspend fun fetchLyrics(rawTitle: String, rawArtist: String, durationSec: Long): LyricsResult? =
        withContext(Dispatchers.IO) {
            val (cleanTitle, cleanArtist) = cleanTrackQuery(rawTitle, rawArtist)
            if (cleanTitle.isBlank()) return@withContext null

            // 1. Try exact match endpoint first
            val exactUrl = "https://lrclib.net/api/get".toHttpUrl().newBuilder()
                .addQueryParameter("track_name", cleanTitle)
                .apply {
                    if (cleanArtist.isNotBlank()) addQueryParameter("artist_name", cleanArtist)
                    if (durationSec > 0L) addQueryParameter("duration", durationSec.toString())
                }
                .build()
            requestJsonObject(exactUrl)?.let { obj ->
                parseLyricsObj(obj)?.let { return@withContext it }
            }

            // 2. Fallback to fuzzy search
            val searchUrl = "https://lrclib.net/api/search".toHttpUrl().newBuilder()
                .addQueryParameter("q", "$cleanTitle $cleanArtist".trim())
                .build()
            requestJsonArray(searchUrl)?.let { arr ->
                var bestPlain: LyricsResult? = null
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val parsed = parseLyricsObj(item) ?: continue
                    if (!parsed.syncedLyrics.isNullOrBlank()) return@withContext parsed
                    if (bestPlain == null) bestPlain = parsed
                }
                if (bestPlain != null) return@withContext bestPlain
            }
            null
        }

    private fun parseLyricsObj(obj: JSONObject): LyricsResult? {
        val synced = obj.optString("syncedLyrics", "").takeIf { it.isNotBlank() && it != "null" }
        val plain = obj.optString("plainLyrics", "").takeIf { it.isNotBlank() && it != "null" }
        if (synced == null && plain == null) return null
        return LyricsResult(synced, plain)
    }

    private fun requestJsonObject(url: okhttp3.HttpUrl): JSONObject? {
        return runCatching {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "109Hz-Android/3.0.0 (https://github.com/CongDjnhh/109-hz)")
                .build()
            OkHttpDownloader.instance.client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body?.string() ?: return null
                JSONObject(body)
            }
        }.getOrNull()
    }

    private fun requestJsonArray(url: okhttp3.HttpUrl): JSONArray? {
        return runCatching {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "109Hz-Android/3.0.0 (https://github.com/CongDjnhh/109-hz)")
                .build()
            OkHttpDownloader.instance.client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body?.string() ?: return null
                JSONArray(body)
            }
        }.getOrNull()
    }
}
