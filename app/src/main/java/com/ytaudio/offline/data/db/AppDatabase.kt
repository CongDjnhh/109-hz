package com.ytaudio.offline.data.db

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverter
import androidx.room.TypeConverters
import androidx.room.Upsert
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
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

    @Upsert
    suspend fun upsert(playlist: PlaylistEntity)

    @Query("DELETE FROM playlists WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("UPDATE playlists SET title = :title WHERE id = :id")
    suspend fun rename(id: String, title: String)

    @Query("UPDATE playlists SET trackCount = :count WHERE id = :id")
    suspend fun updateTrackCount(id: String, count: Int)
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

    @Upsert
    suspend fun upsertAll(tracks: List<TrackEntity>)

    @Upsert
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

    @Query("UPDATE tracks SET isFavorite = :favorite WHERE videoId = :videoId")
    suspend fun setFavoriteByVideoId(videoId: String, favorite: Boolean)

    @Query("UPDATE tracks SET lastPlayedAt = :playedAt, playCount = playCount + 1 WHERE id = :id")
    suspend fun recordPlay(id: String, playedAt: Long)

    @Query("SELECT * FROM tracks WHERE videoId = :videoId LIMIT 1")
    suspend fun findAnyByVideoId(videoId: String): TrackEntity?

    @Query("SELECT * FROM tracks WHERE videoId = :videoId")
    suspend fun getTracksByVideoId(videoId: String): List<TrackEntity>

    @Query("SELECT * FROM tracks WHERE cacheState = 'CACHED' ORDER BY sortOrder ASC")
    suspend fun getAllCachedTracks(): List<TrackEntity>

    @Query("DELETE FROM tracks WHERE playlistId = :playlistId AND videoId = :videoId")
    suspend fun deleteByPlaylistAndVideoId(playlistId: String, videoId: String)

    @Query(
        "UPDATE tracks SET cacheState = 'PENDING', cacheProgress = 0, localAudioPath = NULL, localThumbPath = NULL, fileSizeBytes = 0, errorMessage = NULL WHERE videoId = :videoId"
    )
    suspend fun clearCacheByVideoId(videoId: String)

    @Query("SELECT * FROM tracks WHERE isFavorite = 1 ORDER BY CASE WHEN cacheState = 'CACHED' THEN 0 ELSE 1 END, sortOrder ASC")
    suspend fun getAllFavoriteRows(): List<TrackEntity>

    @Query("SELECT * FROM tracks WHERE lastPlayedAt > 0 ORDER BY lastPlayedAt DESC")
    suspend fun getAllRecentlyPlayedRows(): List<TrackEntity>

    @Query("SELECT * FROM tracks WHERE isFavorite = 1 GROUP BY videoId ORDER BY sortOrder ASC")
    suspend fun getFavoriteTracks(): List<TrackEntity>

    @Query("SELECT * FROM tracks WHERE lastPlayedAt > 0 GROUP BY videoId ORDER BY lastPlayedAt DESC LIMIT :limit")
    suspend fun getRecentlyPlayed(limit: Int = 40): List<TrackEntity>

    @Query("UPDATE tracks SET lyricsSynced = :synced, lyricsPlain = :plain WHERE videoId = :videoId")
    suspend fun updateLyricsByVideoId(videoId: String, synced: String?, plain: String?)

    @Query("DELETE FROM tracks WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("SELECT COALESCE(MAX(sortOrder), -1) FROM tracks WHERE playlistId = :playlistId")
    suspend fun maxSortOrder(playlistId: String): Int

    @Query("SELECT localAudioPath FROM tracks WHERE localAudioPath IS NOT NULL AND localAudioPath != ''")
    suspend fun getAllReferencedAudioPaths(): List<String>

    @Query("SELECT localThumbPath FROM tracks WHERE localThumbPath IS NOT NULL AND localThumbPath != ''")
    suspend fun getAllReferencedThumbPaths(): List<String>
}

@Database(entities = [PlaylistEntity::class, TrackEntity::class], version = 3, exportSchema = true)
@TypeConverters(Converters::class)
abstract class AppDatabase : RoomDatabase() {
    abstract fun playlistDao(): PlaylistDao
    abstract fun trackDao(): TrackDao

    companion object {
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE tracks ADD COLUMN isFavorite INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE tracks ADD COLUMN lastPlayedAt INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE tracks ADD COLUMN playCount INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE tracks ADD COLUMN lyricsSynced TEXT")
                db.execSQL("ALTER TABLE tracks ADD COLUMN lyricsPlain TEXT")
            }
        }

        @Volatile
        private var INSTANCE: AppDatabase? = null

        fun getInstance(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "yt_offline_music.db"
                ).addMigrations(MIGRATION_1_2, MIGRATION_2_3).build().also { INSTANCE = it }
            }
        }
    }
}
