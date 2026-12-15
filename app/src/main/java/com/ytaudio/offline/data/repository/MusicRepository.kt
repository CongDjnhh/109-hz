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
        val track = trackDao.getById(trackId) ?: return false
        val next = !track.isFavorite
        trackDao.setFavoriteByVideoId(track.videoId, next)
        return next
    }

    suspend fun recordTrackPlayed(trackId: String) {
        trackDao.recordPlay(trackId, System.currentTimeMillis())
    }

    suspend fun getFavoriteTracks(): List<TrackEntity> = trackDao.getFavoriteTracks()

    suspend fun getRecentlyPlayed(limit: Int = 40): List<TrackEntity> = trackDao.getRecentlyPlayed(limit)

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
