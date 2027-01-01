package com.ytaudio.offline.bridge

import com.ytaudio.offline.audio.DspState
import com.ytaudio.offline.data.model.CacheState
import com.ytaudio.offline.data.model.PlaylistEntity
import com.ytaudio.offline.data.model.TrackEntity
import com.ytaudio.offline.data.network.AudioQualityPref
import com.ytaudio.offline.data.network.ResolvedPlaylist
import com.ytaudio.offline.data.network.ResolvedTrack
import com.ytaudio.offline.data.network.YouTubeExtractor
import com.ytaudio.offline.data.repository.MusicRepository
import com.ytaudio.offline.ota.OtaState
import com.ytaudio.offline.service.PlaybackSnapshot
import com.ytaudio.offline.service.SyncStatus
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

internal data class QueueSnapshot(
    val items: List<JSONObject>,
    val currentIndex: Int
)

internal class BridgeStateSerializer {
    private val thumbExistsCache = ConcurrentHashMap<String, Boolean>()

    fun clearThumbCache() {
        thumbExistsCache.clear()
    }

    fun thumbUrlFor(track: TrackEntity): String? {
        val rawPath = track.localThumbPath?.takeIf { it.isNotBlank() }
        if (rawPath != null) {
            val exists = thumbExistsCache.getOrPut(rawPath) {
                val f = File(rawPath)
                f.isFile && f.length() > 0L
            }
            if (exists) {
                return "https://appassets.androidplatform.net/thumbs/${File(rawPath).name}"
            }
        }
        return track.thumbnailUrl
    }

    fun exportLibraryBackupJson(
        playlists: List<PlaylistEntity>,
        tracks: List<TrackEntity>
    ): String = runCatching {
        JSONObject()
            .put("format", "109hz-library")
            .put("version", 1)
            .put("createdAt", System.currentTimeMillis())
            .apply {
                put("playlists", JSONArray().also { array ->
                    playlists.forEach { p ->
                        array.put(
                            JSONObject()
                                .put("id", p.id)
                                .put("sourceUrl", p.sourceUrl)
                                .put("title", p.title)
                                .put("uploader", p.uploader)
                                .put("thumbnailUrl", p.thumbnailUrl ?: JSONObject.NULL)
                                .put("trackCount", p.trackCount)
                                .put("createdAt", p.createdAt)
                        )
                    }
                })
                put("tracks", JSONArray().also { array ->
                    tracks.forEach { t ->
                        array.put(
                            JSONObject()
                                .put("id", t.id)
                                .put("playlistId", t.playlistId)
                                .put("videoId", t.videoId)
                                .put("sourceUrl", t.sourceUrl)
                                .put("title", t.title)
                                .put("artist", t.artist)
                                .put("durationSec", t.durationSec)
                                .put("thumbnailUrl", t.thumbnailUrl ?: JSONObject.NULL)
                                .put("localAudioPath", t.localAudioPath ?: JSONObject.NULL)
                                .put("localThumbPath", t.localThumbPath ?: JSONObject.NULL)
                                .put("codecInfo", t.codecInfo ?: JSONObject.NULL)
                                .put("bitrateKbps", t.bitrateKbps)
                                .put("fileSizeBytes", t.fileSizeBytes)
                                .put("cacheState", t.cacheState.name)
                                .put("sortOrder", t.sortOrder)
                                .put("isFavorite", t.isFavorite)
                                .put("lastPlayedAt", t.lastPlayedAt)
                                .put("playCount", t.playCount)
                                .put("lyricsSynced", t.lyricsSynced ?: JSONObject.NULL)
                                .put("lyricsPlain", t.lyricsPlain ?: JSONObject.NULL)
                        )
                    }
                })
            }.toString()
    }.getOrElse { "" }

    fun buildPlaybackJson(playback: PlaybackSnapshot, allTracks: List<TrackEntity>): String {
        val currentTrackEntity = playback.trackId?.let { tid -> allTracks.firstOrNull { it.id == tid } }
        val activeThumb = currentTrackEntity?.let { thumbUrlFor(it) } ?: playback.thumbUrl
        val curVideoId = currentTrackEntity?.videoId ?: playback.trackId?.removePrefix("online_")
        val isPlayerFav = currentTrackEntity?.isFavorite
            ?: (curVideoId != null && allTracks.any { it.videoId == curVideoId && it.isFavorite })
        return JSONObject()
            .put("trackId", playback.trackId ?: JSONObject.NULL)
            .put("playlistId", playback.playlistId ?: JSONObject.NULL)
            .put("title", playback.title)
            .put("artist", playback.artist)
            .put("thumbnail", activeThumb ?: JSONObject.NULL)
            .put("codecLabel", playback.codecLabel)
            .put("isOffline", playback.isOffline)
            .put("isFavorite", isPlayerFav)
            .put("isPlaying", playback.isPlaying)
            .put("positionMs", playback.positionMs)
            .put("durationMs", playback.durationMs)
            .put("smartShuffle", playback.smartShuffle)
            .put("repeatMode", playback.repeatMode)
            .put("speed", playback.speed.toDouble())
            .put("sleepMode", playback.sleepMode)
            .put("sleepRemainingSec", playback.sleepRemainingSec)
            .put("crossfadeSec", playback.crossfadeSec)
            .toString()
    }

    fun buildStateJson(
        playlists: List<PlaylistEntity>,
        allTracks: List<TrackEntity>,
        selPlId: String?,
        sync: SyncStatus,
        playback: PlaybackSnapshot,
        dsp: DspState,
        otaState: OtaState,
        importing: Boolean,
        toast: String?,
        quality: AudioQualityPref,
        cacheBytes: Long,
        sr: List<ResolvedTrack>,
        searching: Boolean,
        searchSuggestions: List<String> = emptyList(),
        queueSnapshot: QueueSnapshot = QueueSnapshot(emptyList(), -1),
        launcherPreset: String = "default",
        appUpdateJson: JSONObject? = null,
        pendingImport: ResolvedPlaylist? = null
    ): String {
        val visiblePlaylists = playlists.filter {
            it.id != MusicRepository.OFFLINE_DOWNLOADS_PLAYLIST_ID &&
                it.id != MusicRepository.REMOVED_OFFLINE_PLAYLIST_ID
        }
        val activePlaylistId = selPlId?.takeIf { id -> visiblePlaylists.any { it.id == id } }
            ?: visiblePlaylists.firstOrNull()?.id

        val root = JSONObject()
        root.put("activePlaylistId", activePlaylistId ?: JSONObject.NULL)
        root.put("isImporting", importing)
        root.put("toast", toast ?: JSONObject.NULL)
        root.put("audioQuality", quality.name)
        root.put("cacheBytes", cacheBytes)
        root.put("launcherPreset", launcherPreset)
        root.put("appUpdate", appUpdateJson ?: JSONObject.NULL)
        if (pendingImport != null) {
            val cachedVideoIds = allTracks
                .filter { it.cacheState == CacheState.CACHED }
                .mapTo(mutableSetOf()) { it.videoId }
            val itemsArr = JSONArray()
            pendingImport.tracks.forEach { tr ->
                itemsArr.put(
                    JSONObject()
                        .put("videoId", tr.videoId)
                        .put("title", tr.title)
                        .put("artist", tr.artist)
                        .put("durationSec", tr.durationSec)
                        .put("durationText", YouTubeExtractor.formatDuration(tr.durationSec))
                        .put("thumbnail", tr.thumbnailUrl ?: JSONObject.NULL)
                        .put("isCached", tr.videoId in cachedVideoIds)
                )
            }
            root.put(
                "pendingImport",
                JSONObject()
                    .put("playlistId", pendingImport.playlistId)
                    .put("sourceUrl", pendingImport.sourceUrl)
                    .put("title", pendingImport.title)
                    .put("uploader", pendingImport.uploader)
                    .put("thumbnail", pendingImport.thumbnailUrl ?: JSONObject.NULL)
                    .put("tracks", itemsArr)
            )
        } else {
            root.put("pendingImport", JSONObject.NULL)
        }

        val plArr = JSONArray()
        visiblePlaylists.forEach { pl ->
            val plTracks = allTracks.filter { it.playlistId == pl.id }
            val cachedCount = plTracks.count { it.cacheState == CacheState.CACHED }
            val failedCount = plTracks.count { it.cacheState == CacheState.FAILED }
            val cover = plTracks.firstOrNull { !it.localThumbPath.isNullOrBlank() }?.let { thumbUrlFor(it) }
                ?: pl.thumbnailUrl
            plArr.put(
                JSONObject()
                    .put("id", pl.id)
                    .put("title", pl.title)
                    .put("uploader", pl.uploader)
                    .put("sourceUrl", pl.sourceUrl)
                    .put("thumbnail", cover ?: JSONObject.NULL)
                    .put("trackCount", plTracks.size)
                    .put("cachedCount", cachedCount)
                    .put("failedCount", failedCount)
            )
        }
        root.put("playlists", plArr)

        val trArr = JSONArray()
        if (activePlaylistId != null) {
            allTracks.filter { it.playlistId == activePlaylistId }.forEach { tr ->
                trArr.put(trackToJson(tr))
            }
        }
        root.put("tracks", trArr)

        val downloadedArr = JSONArray()
        allTracks
            .filter { it.cacheState == CacheState.CACHED }
            .groupBy { it.videoId }
            .map { (_, rows) ->
                rows.firstOrNull { !it.localAudioPath.isNullOrBlank() && File(it.localAudioPath).let { f -> f.isFile && f.length() >= 1024L } }
                    ?: rows.firstOrNull { !it.localAudioPath.isNullOrBlank() }
                    ?: rows.first()
            }
            .forEach { tr -> downloadedArr.put(trackToJson(tr)) }
        root.put("downloadedTracks", downloadedArr)

        val removedArr = JSONArray()
        allTracks
            .filter { it.playlistId == MusicRepository.REMOVED_OFFLINE_PLAYLIST_ID }
            .forEach { tr -> removedArr.put(trackToJson(tr)) }
        root.put("removedOfflineTracks", removedArr)

        val favArr = JSONArray()
        allTracks.filter { it.isFavorite }
            .groupBy { it.videoId }
            .map { (_, rows) -> rows.firstOrNull { it.cacheState == CacheState.CACHED } ?: rows.first() }
            .forEach { tr -> favArr.put(trackToJson(tr)) }
        root.put("favorites", favArr)

        val histArr = JSONArray()
        allTracks.filter { it.lastPlayedAt > 0L }
            .sortedByDescending { it.lastPlayedAt }
            .groupBy { it.videoId }
            .map { (_, rows) -> rows.firstOrNull { it.cacheState == CacheState.CACHED } ?: rows.first() }
            .take(40)
            .forEach { tr -> histArr.put(trackToJson(tr)) }
        root.put("history", histArr)

        val queueArr = JSONArray()
        queueSnapshot.items.forEach { queueArr.put(it) }
        root.put("queue", queueArr)
        root.put("currentQueueIndex", queueSnapshot.currentIndex)

        root.put(
            "sync",
            JSONObject()
                .put("isRunning", sync.isRunning)
                .put("isPaused", sync.isPaused)
                .put("playlistId", sync.playlistId ?: JSONObject.NULL)
                .put("completedCount", sync.completedCount)
                .put("totalCount", sync.totalCount)
                .put("currentTitle", sync.currentTitle)
        )

        val currentTrackEntity = playback.trackId?.let { tid -> allTracks.firstOrNull { it.id == tid } }
        val activeThumb = currentTrackEntity?.let { thumbUrlFor(it) } ?: playback.thumbUrl
        val curVideoId = currentTrackEntity?.videoId ?: playback.trackId?.removePrefix("online_")
        val isPlayerFav = currentTrackEntity?.isFavorite
            ?: (curVideoId != null && allTracks.any { it.videoId == curVideoId && it.isFavorite })

        root.put(
            "player",
            JSONObject()
                .put("trackId", playback.trackId ?: JSONObject.NULL)
                .put("playlistId", playback.playlistId ?: JSONObject.NULL)
                .put("title", playback.title)
                .put("artist", playback.artist)
                .put("thumbnail", activeThumb ?: JSONObject.NULL)
                .put("codecLabel", playback.codecLabel)
                .put("isOffline", playback.isOffline)
                .put("isFavorite", isPlayerFav)
                .put("isPlaying", playback.isPlaying)
                .put("positionMs", playback.positionMs)
                .put("durationMs", playback.durationMs)
                .put("smartShuffle", playback.smartShuffle)
                .put("repeatMode", playback.repeatMode)
                .put("speed", playback.speed.toDouble())
                .put("sleepMode", playback.sleepMode)
                .put("sleepRemainingSec", playback.sleepRemainingSec)
                .put("crossfadeSec", playback.crossfadeSec)
        )

        root.put("isSearching", searching)
        val searchArr = JSONArray()
        sr.forEach { item ->
            val cachedMatch = allTracks.firstOrNull { it.videoId == item.videoId && it.cacheState == CacheState.CACHED }
            val isFavMatch = allTracks.any { it.videoId == item.videoId && it.isFavorite }
            searchArr.put(
                JSONObject()
                    .put("videoId", item.videoId)
                    .put("title", item.title)
                    .put("artist", item.artist)
                    .put("durationSec", item.durationSec)
                    .put("durationText", YouTubeExtractor.formatDuration(item.durationSec))
                    .put("thumbnail", item.thumbnailUrl ?: JSONObject.NULL)
                    .put("isCached", cachedMatch != null)
                    .put("isFavorite", isFavMatch)
            )
        }
        root.put("searchResults", searchArr)

        val suggestArr = JSONArray()
        searchSuggestions.forEach { suggestArr.put(it) }
        root.put("searchSuggestions", suggestArr)

        val uniqueTracks = allTracks.distinctBy { it.videoId }
        val totalPlays = uniqueTracks.sumOf { it.playCount }
        val totalMinutes = uniqueTracks.sumOf { (it.playCount.toLong() * it.durationSec) } / 60L
        val topArtistsArr = JSONArray()
        uniqueTracks
            .filter { it.playCount > 0 || it.isFavorite }
            .groupBy { it.artist.ifBlank { "YouTube" } }
            .map { (artist, list) -> Triple(artist, list.sumOf { it.playCount }, list.firstOrNull()?.let { thumbUrlFor(it) }) }
            .sortedByDescending { it.second }
            .take(6)
            .forEach { (artist, plays, thumb) ->
                topArtistsArr.put(
                    JSONObject()
                        .put("artist", artist)
                        .put("plays", plays)
                        .put("thumbnail", thumb ?: JSONObject.NULL)
                )
            }
        val topTracksArr = JSONArray()
        uniqueTracks
            .filter { it.playCount > 0 }
            .sortedByDescending { it.playCount }
            .take(5)
            .forEach { tr -> topTracksArr.put(trackToJson(tr)) }
        root.put(
            "stats",
            JSONObject()
                .put("totalPlays", totalPlays)
                .put("totalMinutes", totalMinutes)
                .put("cachedCount", downloadedArr.length())
                .put("totalUniqueTracks", uniqueTracks.size)
                .put("favoriteCount", uniqueTracks.count { it.isFavorite })
                .put("topArtists", topArtistsArr)
                .put("topTracks", topTracksArr)
        )

        val bandsArr = JSONArray()
        dsp.bands.forEach { b ->
            bandsArr.put(
                JSONObject()
                    .put("index", b.index)
                    .put("freqHz", b.centerFreqHz)
                    .put("levelMb", b.levelMb)
                    .put("minMb", b.minMb)
                    .put("maxMb", b.maxMb)
            )
        }
        root.put(
            "dsp",
            JSONObject()
                .put("enabled", dsp.enabled)
                .put("presetId", dsp.presetId)
                .put("bassStrength", dsp.bassStrength)
                .put("loudnessGainMb", dsp.loudnessGainMb)
                .put("bands", bandsArr)
        )

        root.put(
            "ota",
            JSONObject()
                .put("manifestUrl", otaState.manifestUrl)
                .put("activeVersion", otaState.activeVersion)
                .put("availableVersion", otaState.availableVersion ?: JSONObject.NULL)
                .put("availableNotes", otaState.availableNotes)
                .put("isCustomBundleActive", otaState.isCustomBundleActive)
                .put("isChecking", otaState.isChecking)
                .put("lastStatus", otaState.lastStatus)
        )

        return root.toString()
    }

    private fun trackToJson(tr: TrackEntity): JSONObject =
        JSONObject()
            .put("id", tr.id)
            .put("playlistId", tr.playlistId)
            .put("videoId", tr.videoId)
            .put("title", tr.title)
            .put("artist", tr.artist)
            .put("durationSec", tr.durationSec)
            .put("durationText", YouTubeExtractor.formatDuration(tr.durationSec))
            .put("thumbnail", thumbUrlFor(tr) ?: JSONObject.NULL)
            .put("codec", tr.codecInfo ?: "")
            .put("bitrateKbps", tr.bitrateKbps)
            .put("fileSizeBytes", tr.fileSizeBytes)
            .put("cacheProgress", tr.cacheProgress)
            .put("cacheState", tr.cacheState.name)
            .put("isFavorite", tr.isFavorite)
            .put("lastPlayedAt", tr.lastPlayedAt)
            .put("playCount", tr.playCount)
            .put("error", tr.errorMessage ?: JSONObject.NULL)
}
