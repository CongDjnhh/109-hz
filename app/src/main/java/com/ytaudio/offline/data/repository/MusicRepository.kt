package com.ytaudio.offline.data.repository

import android.content.Context
import androidx.room.withTransaction
import com.ytaudio.offline.data.cache.OfflineCacheManager
import com.ytaudio.offline.data.db.AppDatabase
import com.ytaudio.offline.data.model.CacheState
import com.ytaudio.offline.data.model.PlaylistEntity
import com.ytaudio.offline.data.model.TrackEntity
import com.ytaudio.offline.data.network.AudioQualityPref
import com.ytaudio.offline.data.network.ResolvedPlaylist
import com.ytaudio.offline.data.network.YouTubeExtractor
import kotlinx.coroutines.flow.Flow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class MusicRepository(
    context: Context,
    private val db: AppDatabase
) {
    private val appContext = context.applicationContext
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
        else trackDao.getPendingOrFailedTracks().filter { it.playlistId != REMOVED_OFFLINE_PLAYLIST_ID }

    suspend fun getTrackById(trackId: String): TrackEntity? = trackDao.getById(trackId)

    suspend fun getDownloadedTracks(): List<TrackEntity> =
        trackDao.getAllCachedTracks()
            .groupBy { it.videoId }
            .map { (_, rows) -> selectPreferredCachedRow(rows) }

    suspend fun previewYouTubeLink(rawUrl: String): ResolvedPlaylist =
        YouTubeExtractor.resolveUrl(rawUrl)

    suspend fun importYouTubeLink(rawUrl: String): PlaylistEntity {
        val resolved = YouTubeExtractor.resolveUrl(rawUrl)
        return importResolvedPlaylist(resolved)
    }

    suspend fun importResolvedPlaylist(resolved: ResolvedPlaylist): PlaylistEntity = db.withTransaction {
        val existingPlaylist = playlistDao.getById(resolved.playlistId)
        val existingList = trackDao.getTracksForPlaylist(resolved.playlistId)
        val existingByVideoId = existingList.associateBy { it.videoId }

        val mergedTracks = resolved.tracks.mapIndexed { idx, item ->
            val old = existingByVideoId[item.videoId]
            val trackId = old?.id ?: "${resolved.playlistId}__${item.videoId}"
            val cachedElsewhere = if (old?.cacheState == CacheState.CACHED) old
            else trackDao.findAnyCachedByVideoId(item.videoId)
            val anyElsewhere = old ?: cachedElsewhere ?: trackDao.findAnyByVideoId(item.videoId)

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
                localThumbPath = old?.localThumbPath ?: cachedElsewhere?.localThumbPath,
                localAudioPath = validCachedFile?.absolutePath,
                codecInfo = cachedElsewhere?.codecInfo,
                bitrateKbps = cachedElsewhere?.bitrateKbps ?: 0,
                fileSizeBytes = validCachedFile?.length() ?: 0L,
                cacheProgress = if (validCachedFile != null) 100 else 0,
                cacheState = if (validCachedFile != null) CacheState.CACHED else CacheState.PENDING,
                sortOrder = if (resolved.playlistId == YouTubeExtractor.SINGLE_TRACKS_PLAYLIST_ID) {
                    old?.sortOrder ?: (existingByVideoId.size + idx)
                } else {
                    idx
                },
                isFavorite = old?.isFavorite ?: anyElsewhere?.isFavorite ?: false,
                lastPlayedAt = maxOf(old?.lastPlayedAt ?: 0L, anyElsewhere?.lastPlayedAt ?: 0L),
                playCount = maxOf(old?.playCount ?: 0, anyElsewhere?.playCount ?: 0),
                lyricsSynced = old?.lyricsSynced ?: anyElsewhere?.lyricsSynced,
                lyricsPlain = old?.lyricsPlain ?: anyElsewhere?.lyricsPlain
            )
        }

        val resolvedVideoIds = resolved.tracks.mapTo(mutableSetOf()) { it.videoId }
        val finalTrackList = if (resolved.playlistId == YouTubeExtractor.SINGLE_TRACKS_PLAYLIST_ID) {
            val combined = existingByVideoId.toMutableMap()
            mergedTracks.forEach { combined[it.videoId] = it }
            combined.values.sortedBy { it.sortOrder }
        } else {
            // Preserve tracks the user manually added to this playlist
            val preservedUserTracks = existingList
                .filter { it.videoId !in resolvedVideoIds }
                .mapIndexed { extraIdx, tr -> tr.copy(sortOrder = mergedTracks.size + extraIdx) }
            mergedTracks + preservedUserTracks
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
        playlist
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
        } catch (ce: kotlinx.coroutines.CancellationException) {
            // Paused or cancelled sync must leave the track PENDING, never FAILED
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                trackDao.updateCacheProgress(
                    id = track.id,
                    state = CacheState.PENDING,
                    progress = 0,
                    error = null
                )
            }
            throw ce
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
        deleteDownloadedTracks(listOf(track.videoId))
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

    suspend fun addTrackToPlaylist(sourceTrackId: String, targetPlaylistId: String): Boolean = db.withTransaction {
        val src = trackDao.getById(sourceTrackId) ?: return@withTransaction false
        val targetPl = playlistDao.getById(targetPlaylistId) ?: return@withTransaction false
        val newId = "${targetPlaylistId}_${src.videoId}"
        val existing = trackDao.getById(newId)
        if (existing != null) return@withTransaction false
        val nextOrder = trackDao.maxSortOrder(targetPlaylistId) + 1
        trackDao.upsert(
            src.copy(
                id = newId,
                playlistId = targetPlaylistId,
                sortOrder = nextOrder
            )
        )
        val count = trackDao.getTracksForPlaylist(targetPlaylistId).size
        if (targetPl.thumbnailUrl.isNullOrBlank() && !src.thumbnailUrl.isNullOrBlank()) {
            playlistDao.upsert(targetPl.copy(thumbnailUrl = src.thumbnailUrl, trackCount = count))
        } else {
            playlistDao.updateTrackCount(targetPlaylistId, count)
        }
        true
    }

    suspend fun moveTrackInPlaylist(playlistId: String, fromIndex: Int, toIndex: Int): Boolean =
        db.withTransaction {
            val tracks = trackDao.getTracksForPlaylist(playlistId).toMutableList()
            if (fromIndex !in tracks.indices || toIndex !in tracks.indices || fromIndex == toIndex) {
                return@withTransaction false
            }
            val moved = tracks.removeAt(fromIndex)
            tracks.add(toIndex, moved)
            val reindexed = tracks.mapIndexed { index, track ->
                if (track.sortOrder == index) track else track.copy(sortOrder = index)
            }
            trackDao.upsertAll(reindexed)
            true
        }

    suspend fun removeTrackFromPlaylist(trackId: String) {
        removeTracksFromPlaylist(listOf(trackId))
    }

    suspend fun removeTracksFromPlaylist(trackIds: List<String>): Int {
        val uniqueIds = trackIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (uniqueIds.isEmpty()) return 0

        var removedCount = 0
        val filesToMaybeDelete = mutableListOf<Triple<String, String?, String?>>()
        val affectedPlaylists = mutableSetOf<String>()

        db.withTransaction {
            for (tid in uniqueIds) {
                val track = trackDao.getById(tid) ?: continue
                trackDao.deleteById(tid)
                removedCount++
                affectedPlaylists.add(track.playlistId)

                if (track.playlistId == OFFLINE_DOWNLOADS_PLAYLIST_ID) {
                    filesToMaybeDelete.add(Triple(track.videoId, track.localAudioPath, track.localThumbPath))
                } else if (track.cacheState == CacheState.CACHED && !track.localAudioPath.isNullOrBlank()) {
                    val remainingCached = trackDao.findAnyCachedByVideoId(track.videoId)
                    if (remainingCached == null) {
                        ensureOfflineDownloadsPlaylist()
                        val preservedId = "${OFFLINE_DOWNLOADS_PLAYLIST_ID}_${track.videoId}"
                        val nextOrder = trackDao.maxSortOrder(OFFLINE_DOWNLOADS_PLAYLIST_ID) + 1
                        trackDao.upsert(
                            track.copy(
                                id = preservedId,
                                playlistId = OFFLINE_DOWNLOADS_PLAYLIST_ID,
                                sortOrder = nextOrder
                            )
                        )
                        affectedPlaylists.add(OFFLINE_DOWNLOADS_PLAYLIST_ID)
                    }
                }
            }

            affectedPlaylists.forEach { pid ->
                if (playlistDao.getById(pid) != null) {
                    playlistDao.updateTrackCount(pid, trackDao.getTracksForPlaylist(pid).size)
                }
            }
        }

        if (filesToMaybeDelete.isNotEmpty()) {
            filesToMaybeDelete.forEach { (videoId, audioPath, thumbPath) ->
                if (trackDao.findAnyCachedByVideoId(videoId) == null) {
                    cacheManager.deleteAudioIfUnreferenced(audioPath, thumbPath)
                }
            }
            cleanupOrphanedCacheFiles()
        }
        return removedCount
    }

    suspend fun deleteDownloadedTracks(videoIds: List<String>): Int {
        val uniqueVideoIds = videoIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (uniqueVideoIds.isEmpty()) return 0

        var deletedCount = 0
        val audioPathsToDelete = linkedSetOf<String>()
        val thumbPathsToDelete = linkedSetOf<String>()
        val affectedPlaylists = linkedSetOf<String>()

        db.withTransaction {
            ensureRemovedOfflinePlaylist()
            for (videoId in uniqueVideoIds) {
                val rows = trackDao.getTracksByVideoId(videoId)
                if (rows.isEmpty()) continue

                val template = rows.firstOrNull { it.playlistId != REMOVED_OFFLINE_PLAYLIST_ID } ?: rows.first()
                val hadOfflineCopy = rows.any {
                    it.playlistId != REMOVED_OFFLINE_PLAYLIST_ID && (
                        it.playlistId == OFFLINE_DOWNLOADS_PLAYLIST_ID ||
                            it.cacheState == CacheState.CACHED ||
                            !it.localAudioPath.isNullOrBlank() ||
                            !it.localThumbPath.isNullOrBlank()
                        )
                }
                rows.forEach { row ->
                    row.localAudioPath?.takeIf { it.isNotBlank() }?.let { audioPathsToDelete.add(it) }
                    row.localThumbPath?.takeIf { it.isNotBlank() }?.let { thumbPathsToDelete.add(it) }
                    if (row.playlistId != REMOVED_OFFLINE_PLAYLIST_ID) {
                        affectedPlaylists.add(row.playlistId)
                        trackDao.deleteById(row.id)
                    }
                }

                // Move metadata into dedicated hidden bucket so user playlists stay clean (no stuck sync banner)
                val removedId = "${REMOVED_OFFLINE_PLAYLIST_ID}_${videoId}"
                val nextOrder = trackDao.maxSortOrder(REMOVED_OFFLINE_PLAYLIST_ID) + 1
                trackDao.upsert(
                    template.copy(
                        id = removedId,
                        playlistId = REMOVED_OFFLINE_PLAYLIST_ID,
                        localAudioPath = null,
                        localThumbPath = null,
                        codecInfo = null,
                        bitrateKbps = 0,
                        fileSizeBytes = 0L,
                        cacheProgress = 0,
                        cacheState = CacheState.PENDING,
                        errorMessage = null,
                        sortOrder = nextOrder
                    )
                )
                affectedPlaylists.add(REMOVED_OFFLINE_PLAYLIST_ID)
                if (hadOfflineCopy || rows.any { it.playlistId != REMOVED_OFFLINE_PLAYLIST_ID }) {
                    deletedCount++
                }
            }

            affectedPlaylists.forEach { plId ->
                if (playlistDao.getById(plId) != null) {
                    playlistDao.updateTrackCount(plId, trackDao.getTracksForPlaylist(plId).size)
                }
            }
        }

        audioPathsToDelete.forEach { audioPath ->
            cacheManager.deleteAudioIfUnreferenced(audioPath, null)
        }
        thumbPathsToDelete.forEach { thumbPath ->
            cacheManager.deleteAudioIfUnreferenced(null, thumbPath)
        }
        cleanupOrphanedCacheFiles()
        return deletedCount
    }

    suspend fun restoreRemovedOfflineTracks(trackIds: List<String>): List<String> {
        val uniqueIds = trackIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (uniqueIds.isEmpty()) return emptyList()

        val restoredIds = mutableListOf<String>()
        db.withTransaction {
            ensureOfflineDownloadsPlaylist()
            for (id in uniqueIds) {
                val track = trackDao.getById(id) ?: continue
                val targetId = "${OFFLINE_DOWNLOADS_PLAYLIST_ID}_${track.videoId}"
                val nextOrder = trackDao.maxSortOrder(OFFLINE_DOWNLOADS_PLAYLIST_ID) + 1
                trackDao.upsert(
                    track.copy(
                        id = targetId,
                        playlistId = OFFLINE_DOWNLOADS_PLAYLIST_ID,
                        localAudioPath = null,
                        localThumbPath = null,
                        fileSizeBytes = 0L,
                        cacheProgress = 0,
                        cacheState = CacheState.PENDING,
                        errorMessage = null,
                        sortOrder = nextOrder
                    )
                )
                if (track.id != targetId) {
                    trackDao.deleteById(track.id)
                }
                restoredIds.add(targetId)
            }
            if (playlistDao.getById(OFFLINE_DOWNLOADS_PLAYLIST_ID) != null) {
                playlistDao.updateTrackCount(
                    OFFLINE_DOWNLOADS_PLAYLIST_ID,
                    trackDao.getTracksForPlaylist(OFFLINE_DOWNLOADS_PLAYLIST_ID).size
                )
            }
            if (playlistDao.getById(REMOVED_OFFLINE_PLAYLIST_ID) != null) {
                playlistDao.updateTrackCount(
                    REMOVED_OFFLINE_PLAYLIST_ID,
                    trackDao.getTracksForPlaylist(REMOVED_OFFLINE_PLAYLIST_ID).size
                )
            }
        }
        return restoredIds
    }

    suspend fun permanentlyDeleteRemovedOffline(trackIds: List<String>): Int {
        val uniqueIds = trackIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (uniqueIds.isEmpty()) return 0
        var removed = 0
        db.withTransaction {
            for (id in uniqueIds) {
                val tr = trackDao.getById(id) ?: continue
                if (tr.playlistId == REMOVED_OFFLINE_PLAYLIST_ID) {
                    trackDao.deleteById(tr.id)
                    removed++
                }
            }
            if (playlistDao.getById(REMOVED_OFFLINE_PLAYLIST_ID) != null) {
                playlistDao.updateTrackCount(
                    REMOVED_OFFLINE_PLAYLIST_ID,
                    trackDao.getTracksForPlaylist(REMOVED_OFFLINE_PLAYLIST_ID).size
                )
            }
        }
        return removed
    }

    private suspend fun ensureRemovedOfflinePlaylist() {
        if (playlistDao.getById(REMOVED_OFFLINE_PLAYLIST_ID) == null) {
            playlistDao.upsert(
                PlaylistEntity(
                    id = REMOVED_OFFLINE_PLAYLIST_ID,
                    sourceUrl = "local://removed-offline",
                    title = "Đã xóa offline",
                    uploader = "109 Hz",
                    thumbnailUrl = null,
                    trackCount = 0
                )
            )
        }
    }

    suspend fun removeTracksCache(trackIds: List<String>): Int {
        val uniqueIds = trackIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (uniqueIds.isEmpty()) return 0
        val videoIds = uniqueIds.mapNotNull { trackDao.getById(it)?.videoId }.distinct()
        if (videoIds.isEmpty()) return 0
        return deleteDownloadedTracks(videoIds)
    }

    private suspend fun ensureOfflineDownloadsPlaylist() {
        if (playlistDao.getById(OFFLINE_DOWNLOADS_PLAYLIST_ID) == null) {
            playlistDao.upsert(
                PlaylistEntity(
                    id = OFFLINE_DOWNLOADS_PLAYLIST_ID,
                    sourceUrl = "local://offline-downloads",
                    title = "Các nhạc đã tải",
                    uploader = "109 Hz",
                    thumbnailUrl = null,
                    trackCount = 0
                )
            )
        }
    }

    private fun selectPreferredCachedRow(rows: List<TrackEntity>): TrackEntity {
        return rows.firstOrNull { isPlayableLocalFile(it.localAudioPath) }
            ?: rows.firstOrNull { !it.localAudioPath.isNullOrBlank() && File(it.localAudioPath).let { f -> f.isFile && f.length() > 0L } }
            ?: rows.firstOrNull { !it.localAudioPath.isNullOrBlank() }
            ?: rows.first()
    }

    private fun isPlayableLocalFile(path: String?): Boolean {
        if (path.isNullOrBlank()) return false
        val f = File(path)
        return f.isFile && f.length() >= 1024L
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

    suspend fun restoreLibraryBackup(raw: String): Pair<Int, Int> {
        require(raw.length <= 10_000_000) { "File sao lưu quá lớn." }
        val root = JSONObject(raw)
        require(root.optString("format") == "109hz-library" && root.optInt("version") == 1) {
            "File sao lưu không đúng định dạng."
        }
        val playlists = root.optJSONArray("playlists") ?: JSONArray()
        val tracks = root.optJSONArray("tracks") ?: JSONArray()
        require(playlists.length() <= 500 && tracks.length() <= 20_000) {
            "File sao lưu vượt giới hạn."
        }

        // Validate all playlist and track entries before writing anything to Room
        val playlistItems = (0 until playlists.length()).map { i ->
            val o = playlists.getJSONObject(i)
            val id = o.getString("id").trim()
            require(id.isNotEmpty()) { "Playlist thiếu id hợp lệ." }
            PlaylistEntity(
                id = id,
                sourceUrl = o.optString("sourceUrl"),
                title = o.optString("title", "Playlist"),
                uploader = o.optString("uploader"),
                thumbnailUrl = o.optString("thumbnailUrl").takeIf { it.isNotBlank() && it != "null" },
                trackCount = o.optInt("trackCount").coerceAtLeast(0),
                createdAt = o.optLong("createdAt", System.currentTimeMillis())
            )
        }
        val backupPlaylistIds = playlistItems.mapTo(mutableSetOf()) { it.id }

        val audioRoot = File(appContext.filesDir, "offline_audio").canonicalFile
        val thumbRoot = File(appContext.filesDir, "offline_thumbs").canonicalFile
        val parsedTracks = (0 until tracks.length()).map { i ->
            val o = tracks.getJSONObject(i)
            val id = o.getString("id").trim()
            val playlistId = o.getString("playlistId").trim()
            val videoId = o.getString("videoId").trim()
            require(id.isNotEmpty() && playlistId.isNotEmpty() && videoId.isNotEmpty()) {
                "Bài hát thứ $i thiếu định danh hợp lệ."
            }
            val path = o.optString("localAudioPath").takeIf { it.isNotBlank() && it != "null" }
            val file = path?.let { runCatching { File(it).canonicalFile }.getOrNull() }
            val validFile = file?.takeIf {
                it.path.startsWith(audioRoot.path + File.separator) && it.isFile && it.length() >= 1024L
            }
            val thumbPath = o.optString("localThumbPath").takeIf { it.isNotBlank() && it != "null" }
            val thumbFile = thumbPath?.let { runCatching { File(it).canonicalFile }.getOrNull() }
            val validThumb = thumbFile?.takeIf {
                it.path.startsWith(thumbRoot.path + File.separator) && it.isFile && it.length() > 0L
            }
            TrackEntity(
                id = id,
                playlistId = playlistId,
                videoId = videoId,
                sourceUrl = o.optString("sourceUrl"),
                title = o.optString("title", "Bài hát"),
                artist = o.optString("artist"),
                durationSec = o.optLong("durationSec").coerceAtLeast(0L),
                thumbnailUrl = o.optString("thumbnailUrl").takeIf { it.isNotBlank() && it != "null" },
                localThumbPath = validThumb?.path,
                localAudioPath = validFile?.path,
                codecInfo = o.optString("codecInfo").takeIf { it.isNotBlank() && it != "null" },
                bitrateKbps = o.optInt("bitrateKbps").coerceAtLeast(0),
                fileSizeBytes = validFile?.length() ?: 0L,
                cacheProgress = if (validFile != null) 100 else 0,
                cacheState = if (validFile != null) CacheState.CACHED else CacheState.PENDING,
                sortOrder = o.optInt("sortOrder"),
                isFavorite = o.optBoolean("isFavorite"),
                lastPlayedAt = o.optLong("lastPlayedAt").coerceAtLeast(0L),
                playCount = o.optInt("playCount").coerceAtLeast(0),
                lyricsSynced = o.optString("lyricsSynced").takeIf { it.isNotBlank() && it != "null" },
                lyricsPlain = o.optString("lyricsPlain").takeIf { it.isNotBlank() && it != "null" }
            )
        }

        db.withTransaction {
            for (tr in parsedTracks) {
                require(tr.playlistId in backupPlaylistIds || playlistDao.getById(tr.playlistId) != null) {
                    "Bài hát '${tr.title}' tham chiếu playlist không tồn tại (${tr.playlistId})."
                }
            }
            playlistItems.forEach { playlistDao.upsert(it) }
            val mergedTracks = parsedTracks.map { tr ->
                val existing = trackDao.getById(tr.id)
                tr.copy(
                    lyricsSynced = tr.lyricsSynced ?: existing?.lyricsSynced,
                    lyricsPlain = tr.lyricsPlain ?: existing?.lyricsPlain
                )
            }
            trackDao.upsertAll(mergedTracks)
            val affectedPlaylists = (backupPlaylistIds + mergedTracks.map { it.playlistId }).toSet()
            affectedPlaylists.forEach { pid ->
                playlistDao.updateTrackCount(pid, trackDao.getTracksForPlaylist(pid).size)
            }
        }
        return playlistItems.size to parsedTracks.size
    }

    suspend fun cleanupOrphanedCacheFiles(): Int {
        val referencedAudio = trackDao.getAllReferencedAudioPaths().toSet()
        val referencedThumbs = trackDao.getAllReferencedThumbPaths().toSet()
        return cacheManager.cleanupOrphanedFiles(referencedAudio, referencedThumbs)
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
        cleanupOrphanedCacheFiles()
    }

    companion object {
        const val OFFLINE_DOWNLOADS_PLAYLIST_ID = "__offline_downloads__"
        const val REMOVED_OFFLINE_PLAYLIST_ID = "__removed_offline__"
    }
}
