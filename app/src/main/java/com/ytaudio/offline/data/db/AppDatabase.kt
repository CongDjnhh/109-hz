package com.ytaudio.offline.data.db

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverter
import androidx.room.TypeConverters
import com.ytaudio.offline.data.model.CacheState
import com.ytaudio.offline.data.model.PlaylistEntity
import com.ytaudio.offline.data.model.TrackEntity
import kotlinx.coroutines.flow.Flow

class Converters {
    @TypeConverter
    fun fromCacheState(value: CacheState): String = value.name

    @TypeConverter
    fun toCacheState(value: String): CacheState =
        runCatching { CacheState.valueOf(value) }.getOrDefault(CacheState.PENDING)
}

@Dao
interface PlaylistDao {
    @Query("SELECT * FROM playlists ORDER BY createdAt DESC")
    fun observePlaylists(): Flow<List<PlaylistEntity>>

    @Query("SELECT * FROM playlists WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): PlaylistEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(playlist: PlaylistEntity)

    @Query("DELETE FROM playlists WHERE id = :id")
    suspend fun deleteById(id: String)
}

@Dao
interface TrackDao {
    @Query("SELECT * FROM tracks WHERE playlistId = :playlistId ORDER BY sortOrder ASC")
    fun observeTracksForPlaylist(playlistId: String): Flow<List<TrackEntity>>

    @Query("SELECT * FROM tracks ORDER BY sortOrder ASC")
    fun observeAllTracks(): Flow<List<TrackEntity>>

    @Query("SELECT * FROM tracks WHERE playlistId = :playlistId ORDER BY sortOrder ASC")
    suspend fun getTracksForPlaylist(playlistId: String): List<TrackEntity>

    @Query("SELECT * FROM tracks WHERE cacheState IN ('PENDING', 'FAILED', 'CACHING') ORDER BY sortOrder ASC")
    suspend fun getPendingOrFailedTracks(): List<TrackEntity>

    @Query("SELECT * FROM tracks WHERE playlistId = :playlistId AND cacheState IN ('PENDING', 'FAILED', 'CACHING') ORDER BY sortOrder ASC")
    suspend fun getPendingForPlaylist(playlistId: String): List<TrackEntity>

    @Query("SELECT * FROM tracks WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): TrackEntity?

    @Query("SELECT * FROM tracks WHERE videoId = :videoId AND cacheState = 'CACHED' AND localAudioPath IS NOT NULL LIMIT 1")
    suspend fun findAnyCachedByVideoId(videoId: String): TrackEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(tracks: List<TrackEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(track: TrackEntity)

    @Query(
        "UPDATE tracks SET cacheState = :state, cacheProgress = :progress, errorMessage = :error WHERE id = :id"
    )
    suspend fun updateCacheProgress(id: String, state: CacheState, progress: Int, error: String? = null)

    @Query(
        "UPDATE tracks SET cacheState = 'CACHED', cacheProgress = 100, localAudioPath = :audioPath, localThumbPath = :thumbPath, codecInfo = :codecInfo, bitrateKbps = :bitrateKbps, fileSizeBytes = :fileSizeBytes, errorMessage = NULL WHERE id = :id"
    )
    suspend fun markCached(
        id: String,
        audioPath: String,
        thumbPath: String?,
        codecInfo: String,
        bitrateKbps: Int,
        fileSizeBytes: Long
    )
}

@Database(entities = [PlaylistEntity::class, TrackEntity::class], version = 1, exportSchema = false)
@TypeConverters(Converters::class)
abstract class AppDatabase : RoomDatabase() {
    abstract fun playlistDao(): PlaylistDao
    abstract fun trackDao(): TrackDao

    companion object {
        @Volatile
        private var INSTANCE: AppDatabase? = null

        fun getInstance(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "yt_offline_music.db"
                ).build().also { INSTANCE = it }
            }
        }
    }
}
