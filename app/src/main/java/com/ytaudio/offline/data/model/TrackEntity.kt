package com.ytaudio.offline.data.model

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

enum class CacheState {
    PENDING,
    CACHING,
    CACHED,
    FAILED
}

@Entity(tableName = "playlists")
data class PlaylistEntity(
    @PrimaryKey val id: String,
    val sourceUrl: String,
    val title: String,
    val uploader: String,
    val thumbnailUrl: String?,
    val trackCount: Int,
    val createdAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "tracks",
    foreignKeys = [
        ForeignKey(
            entity = PlaylistEntity::class,
            parentColumns = ["id"],
            childColumns = ["playlistId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index("playlistId"), Index("videoId")]
)
data class TrackEntity(
    @PrimaryKey val id: String,
    val playlistId: String,
    val videoId: String,
    val sourceUrl: String,
    val title: String,
    val artist: String,
    val durationSec: Long,
    val thumbnailUrl: String?,
    val localThumbPath: String? = null,
    val localAudioPath: String? = null,
    val codecInfo: String? = null,
    val bitrateKbps: Int = 0,
    val fileSizeBytes: Long = 0L,
    val cacheProgress: Int = 0,
    val cacheState: CacheState = CacheState.PENDING,
    val errorMessage: String? = null,
    val sortOrder: Int = 0,
    val isFavorite: Boolean = false,
    val lastPlayedAt: Long = 0L,
    val playCount: Int = 0,
    val lyricsSynced: String? = null,
    val lyricsPlain: String? = null
)
