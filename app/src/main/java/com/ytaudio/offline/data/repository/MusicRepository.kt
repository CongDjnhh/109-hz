package com.ytaudio.offline.data.repository

import android.content.Context
import com.ytaudio.offline.data.cache.OfflineCacheManager
import com.ytaudio.offline.data.db.AppDatabase
import com.ytaudio.offline.data.model.CacheState
import com.ytaudio.offline.data.model.PlaylistEntity
import com.ytaudio.offline.data.model.TrackEntity
import com.ytaudio.offline.data.network.AudioQualityPref
import com.ytaudio.offline.data.network.YouTubeExtractor
import kotlinx.coroutines.flow.Flow
import java.io.File

class MusicRepository(
    context: Context,
    private val db: AppDatabase
) {
    private val playlistDao = db.playlistDao()
    private val trackDao = db.trackDao()
    private val prefs = context.getSharedPreferences("yt_offline_prefs", Context.MODE_PRIVATE)
    val cacheManager = OfflineCacheManager(context)

    fun getQualityPref(): AudioQualityPref {
        val raw = prefs.getString("audio_quality", AudioQualityPref.BEST_ORIGINAL.name)
        return runCatching { AudioQualityPref.valueOf(raw!!) }.getOrDefault(AudioQualityPref.BEST_ORIGINAL)
    }

    fun setQualityPref(pref: AudioQualityPref) {
        prefs.edit().putString("audio_quality", pref.name).apply()
    }

    fun observePlaylists(): Flow<List<PlaylistEntity>> = playlistDao.observePlaylists()

    fun observeTracksForPlaylist(playlistId: String): Flow<List<TrackEntity>> =
        trackDao.observeTracksForPlaylist(playlistId)

    fun observeAllTracks(): Flow<List<TrackEntity>> = trackDao.observeAllTracks()

    suspend fun getPlaylist(playlistId: String): PlaylistEntity? = playlistDao.getById(playlistId)

    suspend fun getTracksForPlaylist(playlistId: String): List<TrackEntity> =
        trackDao.getTracksForPlaylist(playlistId)

    suspend fun getPendingTracks(playlistId: String?): List<TrackEntity> =
        if (playlistId != null) trackDao.getPendingForPlaylist(playlistId)
        else trackDao.getPendingOrFailedTracks()

    suspend fun getTrackById(trackId: String): TrackEntity? = trackDao.getById(trackId)

    suspend fun importYouTubeLink(rawUrl: String): PlaylistEntity {
        val resolved = YouTubeExtractor.resolveUrl(rawUrl)
        val existingPlaylist = playlistDao.getById(resolved.playlistId)
        val existingTracks = trackDao.getTracksForPlaylist(resolved.playlistId).associateBy { it.videoId }

        val mergedTracks = resolved.tracks.mapIndexed { idx, item ->
            val trackId = "${resolved.playlistId}__${item.videoId}"
            val old = existingTracks[item.videoId]
            val cachedElsewhere = if (old?.cacheState == CacheState.CACHED) old
            else trackDao.findAnyCachedByVideoId(item.videoId)

            val validCachedFile = cachedElsewhere?.localAudioPath?.let { File(it) }?.takeIf { it.exists() && it.length() > 0L }

            TrackEntity(
                id = trackId,
                playlistId = resolved.playlistId,
                videoId = item.videoId,
                sourceUrl = item.url,
                title = item.title,
                artist = item.artist,
                durationSec = item.durationSec,
                thumbnailUrl = item.thumbnailUrl,
                localThumbPath = cachedElsewhere?.localThumbPath,
                localAudioPath = validCachedFile?.absolutePath,
                codecInfo = cachedElsewhere?.codecInfo,
                bitrateKbps = cachedElsewhere?.bitrateKbps ?: 0,
                fileSizeBytes = validCachedFile?.length() ?: 0L,
                cacheProgress = if (validCachedFile != null) 100 else 0,
                cacheState = if (validCachedFile != null) CacheState.CACHED else CacheState.PENDING,
                sortOrder = if (resolved.playlistId == YouTubeExtractor.SINGLE_TRACKS_PLAYLIST_ID) {
                    old?.sortOrder ?: (existingTracks.size + idx)
                } else {
                    idx
                },
                isFavorite = old?.isFavorite ?: cachedElsewhere?.isFavorite ?: false,
                lastPlayedAt = old?.lastPlayedAt ?: cachedElsewhere?.lastPlayedAt ?: 0L,
                playCount = old?.playCount ?: cachedElsewhere?.playCount ?: 0
            )
        }

        val finalTrackList = if (resolved.playlistId == YouTubeExtractor.SINGLE_TRACKS_PLAYLIST_ID) {
            val combined = existingTracks.toMutableMap()
            mergedTracks.forEach { combined[it.videoId] = it }
            combined.values.sortedBy { it.sortOrder }
        } else {
            mergedTracks
        }

        val playlist = PlaylistEntity(
            id = resolved.playlistId,
            sourceUrl = resolved.sourceUrl,
            title = if (resolved.playlistId == YouTubeExtractor.SINGLE_TRACKS_PLAYLIST_ID && existingPlaylist != null) {
                existingPlaylist.title
            } else {
                resolved.title
            },
            uploader = resolved.uploader,
            thumbnailUrl = resolved.thumbnailUrl ?: existingPlaylist?.thumbnailUrl,
            trackCount = finalTrackList.size,
            createdAt = existingPlaylist?.createdAt ?: System.currentTimeMillis()
        )

        playlistDao.upsert(playlist)
        trackDao.upsertAll(finalTrackList)
        return playlist
    }

    suspend fun cacheTrackOffline(track: TrackEntity) {
        val existing = track.localAudioPath?.let { File(it) }?.takeIf { it.exists() && it.length() > 0L }
        if (existing != null) {
            trackDao.markCached(
                id = track.id,
                audioPath = existing.absolutePath,
                thumbPath = track.localThumbPath,
                codecInfo = track.codecInfo ?: "AUDIO",
                bitrateKbps = track.bitrateKbps,
                fileSizeBytes = existing.length()
            )
            return
        }

        trackDao.updateCacheProgress(track.id, CacheState.CACHING, 1, null)
        try {
            val stream = YouTubeExtractor.fetchBestAudioStream(track.sourceUrl, getQualityPref())
            val audioFile = cacheManager.downloadAudioToPrivateCache(
                videoId = track.videoId,
                streamUrl = stream.streamUrl,
                extension = stream.extension
            ) { pct ->
                trackDao.updateCacheProgress(track.id, CacheState.CACHING, pct, null)
            }
            val thumbFile = cacheManager.downloadThumbToPrivateCache(track.videoId, track.thumbnailUrl)
            trackDao.markCached(
                id = track.id,
                audioPath = audioFile.absolutePath,
                thumbPath = thumbFile?.absolutePath,
                codecInfo = stream.codecInfo,
                bitrateKbps = stream.bitrateKbps,
                fileSizeBytes = audioFile.length()
            )
        } catch (t: Throwable) {
            trackDao.updateCacheProgress(
                id = track.id,
                state = CacheState.FAILED,
                progress = 0,
                error = t.message ?: "Không thể tải luồng âm thanh"
            )
            throw t
        }
    }

    suspend fun prepareTrackForRecache(trackId: String): TrackEntity? {
        val track = trackDao.getById(trackId) ?: return null
        val oldAudio = track.localAudioPath
        val oldThumb = track.localThumbPath
        trackDao.upsert(
            track.copy(
                localAudioPath = null,
                fileSizeBytes = 0L,
                cacheProgress = 0,
                cacheState = CacheState.PENDING,
                errorMessage = null
            )
        )
        val other = trackDao.findAnyCachedByVideoId(track.videoId)
        if (other == null) {
            cacheManager.deleteAudioIfUnreferenced(oldAudio, oldThumb)
        }
        return trackDao.getById(trackId)
    }

    suspend fun removeSingleTrackCache(trackId: String) {
        val track = trackDao.getById(trackId) ?: return
        val oldAudio = track.localAudioPath
        val oldThumb = track.localThumbPath
        trackDao.upsert(
            track.copy(
                localAudioPath = null,
                fileSizeBytes = 0L,
                cacheProgress = 0,
                cacheState = CacheState.PENDING,
                errorMessage = null
            )
        )
        val other = trackDao.findAnyCachedByVideoId(track.videoId)
        if (other == null) {
            cacheManager.deleteAudioIfUnreferenced(oldAudio, oldThumb)
        }
    }

    suspend fun resetFailedForRetry(playlistId: String) {
        val failed = trackDao.getTracksForPlaylist(playlistId).filter { it.cacheState == CacheState.FAILED }
        failed.forEach { trackDao.updateCacheProgress(it.id, CacheState.PENDING, 0, null) }
    }

    suspend fun toggleFavorite(trackId: String): Boolean {
        val direct = trackDao.getById(trackId)
        if (direct != null) {
            val next = !direct.isFavorite
            trackDao.setFavoriteByVideoId(direct.videoId, next)
            return next
        }
        val vid = trackId.removePrefix("online_").takeIf { trackId.startsWith("online_") && it.isNotBlank() }
            ?: return false
        val byVid = trackDao.findAnyByVideoId(vid) ?: return false
        val next = !byVid.isFavorite
        trackDao.setFavoriteByVideoId(vid, next)
        return next
    }

    suspend fun setFavoriteForOnlineTrack(
        videoId: String,
        title: String,
        artist: String,
        durationSec: Long,
        thumbnailUrl: String?
    ): Boolean {
        val existing = trackDao.findAnyByVideoId(videoId)
        if (existing != null) {
            val next = !existing.isFavorite
            trackDao.setFavoriteByVideoId(videoId, next)
            return next
        }
        val saved = saveOnlineTrackToPlaylist(
            videoId = videoId,
            title = title,
            artist = artist,
            durationSec = durationSec,
            thumbnailUrl = thumbnailUrl,
            targetPlaylistId = YouTubeExtractor.SINGLE_TRACKS_PLAYLIST_ID
        )
        trackDao.setFavoriteByVideoId(saved.videoId, true)
        return true
    }

    suspend fun recordTrackPlayed(trackId: String) {
        trackDao.recordPlay(trackId, System.currentTimeMillis())
    }

    suspend fun getFavoriteTracks(): List<TrackEntity> =
        trackDao.getAllFavoriteRows()
            .groupBy { it.videoId }
            .map { (_, rows) -> rows.firstOrNull { it.cacheState == CacheState.CACHED } ?: rows.first() }

    suspend fun getRecentlyPlayed(limit: Int = 40): List<TrackEntity> =
        trackDao.getAllRecentlyPlayedRows()
            .groupBy { it.videoId }
            .map { (_, rows) -> rows.firstOrNull { it.cacheState == CacheState.CACHED } ?: rows.first() }
            .take(limit)

    suspend fun createCustomPlaylist(title: String): PlaylistEntity {
        val clean = title.trim().ifBlank { "Playlist của tôi" }
        val id = "custom_${System.currentTimeMillis()}"
        val pl = PlaylistEntity(
            id = id,
            sourceUrl = "local://custom/$id",
            title = clean,
            uploader = "109 Hz Cá nhân",
            thumbnailUrl = null,
            trackCount = 0
        )
        playlistDao.upsert(pl)
        return pl
    }

    suspend fun renamePlaylist(playlistId: String, newTitle: String) {
        val clean = newTitle.trim()
        if (clean.isNotBlank()) {
            playlistDao.rename(playlistId, clean)
        }
    }

    suspend fun addTrackToPlaylist(sourceTrackId: String, targetPlaylistId: String): Boolean {
        val src = trackDao.getById(sourceTrackId) ?: return false
        val targetPl = playlistDao.getById(targetPlaylistId) ?: return false
        val newId = "${targetPlaylistId}_${src.videoId}"
        val existing = trackDao.getById(newId)
        if (existing != null) return false
        val nextOrder = trackDao.maxSortOrder(targetPlaylistId) + 1
        trackDao.upsert(
            src.copy(
                id = newId,
                playlistId = targetPlaylistId,
                sortOrder = nextOrder
            )
        )
        val count = trackDao.getTracksForPlaylist(targetPlaylistId).size
        playlistDao.updateTrackCount(targetPlaylistId, count)
        if (targetPl.thumbnailUrl.isNullOrBlank() && !src.thumbnailUrl.isNullOrBlank()) {
            playlistDao.upsert(targetPl.copy(thumbnailUrl = src.thumbnailUrl, trackCount = count))
        }
        return true
    }

    suspend fun removeTrackFromPlaylist(trackId: String) {
        val track = trackDao.getById(trackId) ?: return
        val oldAudio = track.localAudioPath
        val oldThumb = track.localThumbPath
        trackDao.deleteById(trackId)
        val count = trackDao.getTracksForPlaylist(track.playlistId).size
        playlistDao.updateTrackCount(track.playlistId, count)
        val other = trackDao.findAnyCachedByVideoId(track.videoId)
        if (other == null) {
            cacheManager.deleteAudioIfUnreferenced(oldAudio, oldThumb)
        }
    }

    suspend fun saveOnlineTrackToPlaylist(
        videoId: String,
        title: String,
        artist: String,
        durationSec: Long,
        thumbnailUrl: String?,
        targetPlaylistId: String?
    ): TrackEntity {
        val playlistId = targetPlaylistId?.takeIf { it.isNotBlank() && playlistDao.getById(it) != null }
            ?: YouTubeExtractor.SINGLE_TRACKS_PLAYLIST_ID
        if (playlistDao.getById(playlistId) == null) {
            playlistDao.upsert(
                PlaylistEntity(
                    id = playlistId,
                    sourceUrl = "https://www.youtube.com",
                    title = "Bài hát đã thêm",
                    uploader = "109 Hz",
                    thumbnailUrl = thumbnailUrl,
                    trackCount = 0
                )
            )
        }
        val trackId = "${playlistId}_$videoId"
        val existing = trackDao.getById(trackId)
        if (existing != null) return existing

        val reused = trackDao.findAnyCachedByVideoId(videoId)
        val nextOrder = trackDao.maxSortOrder(playlistId) + 1
        val entity = TrackEntity(
            id = trackId,
            playlistId = playlistId,
            videoId = videoId,
            sourceUrl = "https://www.youtube.com/watch?v=$videoId",
            title = title,
            artist = artist,
            durationSec = durationSec,
            thumbnailUrl = thumbnailUrl ?: "https://i.ytimg.com/vi/$videoId/hqdefault.jpg",
            localThumbPath = reused?.localThumbPath,
            localAudioPath = reused?.localAudioPath,
            codecInfo = reused?.codecInfo,
            bitrateKbps = reused?.bitrateKbps ?: 0,
            fileSizeBytes = reused?.fileSizeBytes ?: 0L,
            cacheProgress = if (reused != null) 100 else 0,
            cacheState = if (reused != null) CacheState.CACHED else CacheState.PENDING,
            sortOrder = nextOrder,
            isFavorite = reused?.isFavorite ?: false,
            lyricsSynced = reused?.lyricsSynced,
            lyricsPlain = reused?.lyricsPlain
        )
        trackDao.upsert(entity)
        val count = trackDao.getTracksForPlaylist(playlistId).size
        playlistDao.updateTrackCount(playlistId, count)
        return entity
    }

    suspend fun fetchAndSaveLyrics(trackId: String): com.ytaudio.offline.data.network.LyricsResult? {
        val track = trackDao.getById(trackId) ?: return null
        if (!track.lyricsSynced.isNullOrBlank() || !track.lyricsPlain.isNullOrBlank()) {
            return com.ytaudio.offline.data.network.LyricsResult(track.lyricsSynced, track.lyricsPlain)
        }
        val res = com.ytaudio.offline.data.network.LyricsClient.fetchLyrics(
            rawTitle = track.title,
            rawArtist = track.artist,
            durationSec = track.durationSec
        ) ?: return null
        trackDao.updateLyricsByVideoId(track.videoId, res.syncedLyrics, res.plainLyrics)
        return res
    }

    suspend fun deletePlaylistAndCache(playlistId: String) {
        val tracks = trackDao.getTracksForPlaylist(playlistId)
        playlistDao.deleteById(playlistId)
        val remaining = mutableSetOf<String>()
        tracks.forEach { tr ->
            val other = trackDao.findAnyCachedByVideoId(tr.videoId)
            if (other == null && tr.videoId !in remaining) {
                cacheManager.deleteAudioIfUnreferenced(tr.localAudioPath, tr.localThumbPath)
            } else {
                remaining.add(tr.videoId)
            }
        }
    }
}
