package com.ytaudio.offline

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.ytaudio.offline.data.db.AppDatabase
import com.ytaudio.offline.data.model.CacheState
import com.ytaudio.offline.data.model.PlaylistEntity
import com.ytaudio.offline.data.model.TrackEntity
import com.ytaudio.offline.data.network.ResolvedPlaylist
import com.ytaudio.offline.data.network.ResolvedTrack
import com.ytaudio.offline.data.repository.MusicRepository
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(application = App::class, sdk = [34])
class DataSafetyRobolectricTest {

    private fun newInMemoryDb(): AppDatabase {
        val context = ApplicationProvider.getApplicationContext<App>()
        return Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @Test
    fun `addTrackToPlaylist into empty custom playlist without thumbnail keeps the added track`() {
        val context = ApplicationProvider.getApplicationContext<App>()
        val db = newInMemoryDb()
        try {
            val repo = MusicRepository(context, db)
            runBlocking {
                db.playlistDao().upsert(
                    PlaylistEntity(
                        id = "src_pl",
                        sourceUrl = "https://youtube.com/playlist?list=src_pl",
                        title = "Source",
                        uploader = "MCK",
                        thumbnailUrl = "https://i.ytimg.com/vi/v1/hqdefault.jpg",
                        trackCount = 1
                    )
                )
                db.trackDao().upsert(
                    TrackEntity(
                        id = "src_pl__v1",
                        playlistId = "src_pl",
                        videoId = "v1",
                        sourceUrl = "https://youtube.com/watch?v=v1",
                        title = "Elegie",
                        artist = "MCK",
                        durationSec = 200L,
                        thumbnailUrl = "https://i.ytimg.com/vi/v1/hqdefault.jpg",
                        cacheState = CacheState.CACHED,
                        cacheProgress = 100
                    )
                )

                val customPl = repo.createCustomPlaylist("My Empty Custom")
                assertTrue(repo.addTrackToPlaylist("src_pl__v1", customPl.id))

                val tracksInCustom = repo.getTracksForPlaylist(customPl.id)
                assertEquals(
                    "Adding a track with thumbnail to an empty custom playlist must not cascade-delete it",
                    1,
                    tracksInCustom.size
                )
                assertEquals("v1", tracksInCustom.first().videoId)
                assertEquals(
                    "https://i.ytimg.com/vi/v1/hqdefault.jpg",
                    repo.getPlaylist(customPl.id)?.thumbnailUrl
                )
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun `updating existing playlist metadata via upsert preserves existing tracks`() {
        val db = newInMemoryDb()
        try {
            runBlocking {
                val original = PlaylistEntity(
                    id = "pl_keep",
                    sourceUrl = "https://youtube.com/playlist?list=pl_keep",
                    title = "Original",
                    uploader = "109 Hz",
                    thumbnailUrl = null,
                    trackCount = 1
                )
                db.playlistDao().upsert(original)
                db.trackDao().upsert(
                    TrackEntity(
                        id = "pl_keep__v1",
                        playlistId = "pl_keep",
                        videoId = "v1",
                        sourceUrl = "https://youtube.com/watch?v=v1",
                        title = "Keep Me",
                        artist = "Artist",
                        durationSec = 180L,
                        thumbnailUrl = null,
                        lyricsSynced = "[00:01.00] Hello",
                        isFavorite = true,
                        playCount = 4
                    )
                )

                db.playlistDao().upsert(original.copy(title = "Renamed", thumbnailUrl = "https://example.com/a.jpg"))

                val remaining = db.trackDao().getTracksForPlaylist("pl_keep")
                assertEquals("Upserting playlist must not CASCADE-delete its tracks", 1, remaining.size)
                assertEquals("[00:01.00] Hello", remaining.first().lyricsSynced)
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun `re-importing existing playlist preserves lyrics, favorites, play history, and user-added tracks`() {
        val context = ApplicationProvider.getApplicationContext<App>()
        val db = newInMemoryDb()
        try {
            val repo = MusicRepository(context, db)
            runBlocking {
                val plId = "PL_REIMPORT"
                db.playlistDao().upsert(
                    PlaylistEntity(plId, "https://youtube.com/playlist?list=$plId", "Old Title", "Author", null, 2)
                )
                db.trackDao().upsertAll(
                    listOf(
                        TrackEntity(
                            id = "${plId}__v1",
                            playlistId = plId,
                            videoId = "v1",
                            sourceUrl = "https://youtube.com/watch?v=v1",
                            title = "Track One",
                            artist = "MCK",
                            durationSec = 190L,
                            thumbnailUrl = null,
                            isFavorite = true,
                            lastPlayedAt = 1_700_000_000_000L,
                            playCount = 7,
                            lyricsSynced = "[00:05.00] Synced lyric",
                            lyricsPlain = "Plain lyric",
                            sortOrder = 0
                        ),
                        TrackEntity(
                            id = "${plId}_user_added",
                            playlistId = plId,
                            videoId = "user_added",
                            sourceUrl = "https://youtube.com/watch?v=user_added",
                            title = "User Added Track",
                            artist = "Custom Artist",
                            durationSec = 210L,
                            thumbnailUrl = null,
                            isFavorite = true,
                            sortOrder = 1
                        )
                    )
                )

                val resolved = ResolvedPlaylist(
                    playlistId = plId,
                    sourceUrl = "https://youtube.com/playlist?list=$plId",
                    title = "Updated Title",
                    uploader = "Author",
                    thumbnailUrl = "https://i.ytimg.com/vi/v1/hqdefault.jpg",
                    tracks = listOf(
                        ResolvedTrack("v1", "https://youtube.com/watch?v=v1", "Track One (Remastered)", "MCK", 190L, null),
                        ResolvedTrack("v2", "https://youtube.com/watch?v=v2", "Track Two", "MCK", 200L, null)
                    )
                )

                repo.importResolvedPlaylist(resolved)

                val after = repo.getTracksForPlaylist(plId)
                assertEquals(3, after.size)

                val v1 = after.first { it.videoId == "v1" }
                assertTrue(v1.isFavorite)
                assertEquals(7, v1.playCount)
                assertEquals(1_700_000_000_000L, v1.lastPlayedAt)
                assertEquals("[00:05.00] Synced lyric", v1.lyricsSynced)
                assertEquals("Plain lyric", v1.lyricsPlain)

                assertTrue(
                    "User-added track in playlist must survive re-import",
                    after.any { it.videoId == "user_added" }
                )
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun `restoreLibraryBackup merges cleanly over existing library and rejects invalid backup atomically`() {
        val context = ApplicationProvider.getApplicationContext<App>()
        val db = newInMemoryDb()
        try {
            val repo = MusicRepository(context, db)
            runBlocking {
                db.playlistDao().upsert(
                    PlaylistEntity("pl1", "https://youtube.com/playlist?list=pl1", "Existing", "109 Hz", null, 1)
                )
                db.trackDao().upsert(
                    TrackEntity(
                        id = "pl1__existing",
                        playlistId = "pl1",
                        videoId = "existing",
                        sourceUrl = "https://youtube.com/watch?v=existing",
                        title = "Existing Song",
                        artist = "MCK",
                        durationSec = 180L,
                        thumbnailUrl = null,
                        lyricsSynced = "[00:02.00] Existing lyric"
                    )
                )

                // 1. Valid backup overlapping pl1 must preserve pl1__existing and add pl1__restored
                val validBackup = JSONObject()
                    .put("format", "109hz-library")
                    .put("version", 1)
                    .put(
                        "playlists",
                        JSONArray().put(
                            JSONObject()
                                .put("id", "pl1")
                                .put("sourceUrl", "https://youtube.com/playlist?list=pl1")
                                .put("title", "Restored Title")
                                .put("uploader", "109 Hz")
                        )
                    )
                    .put(
                        "tracks",
                        JSONArray().put(
                            JSONObject()
                                .put("id", "pl1__restored")
                                .put("playlistId", "pl1")
                                .put("videoId", "restored")
                                .put("title", "Restored Song")
                                .put("artist", "MCK")
                                .put("durationSec", 150)
                        )
                    )
                    .toString()

                val (plCount, trCount) = repo.restoreLibraryBackup(validBackup)
                assertEquals(1, plCount)
                assertEquals(1, trCount)

                val tracksAfterValid = repo.getTracksForPlaylist("pl1")
                assertEquals(2, tracksAfterValid.size)
                assertTrue(tracksAfterValid.any { it.id == "pl1__existing" && it.lyricsSynced == "[00:02.00] Existing lyric" })
                assertTrue(tracksAfterValid.any { it.id == "pl1__restored" })

                // 2. Invalid backup (track references nonexistent playlist) must fail without modifying DB
                val badBackup = JSONObject()
                    .put("format", "109hz-library")
                    .put("version", 1)
                    .put(
                        "playlists",
                        JSONArray().put(JSONObject().put("id", "pl_bad_new").put("title", "Should Rollback"))
                    )
                    .put(
                        "tracks",
                        JSONArray().put(
                            JSONObject()
                                .put("id", "orphan_tr")
                                .put("playlistId", "missing_playlist_id")
                                .put("videoId", "v999")
                                .put("title", "Broken")
                        )
                    )
                    .toString()

                val failed = runCatching { repo.restoreLibraryBackup(badBackup) }
                assertTrue("Invalid backup must fail validation/transaction", failed.isFailure)
                assertEquals(null, repo.getPlaylist("pl_bad_new"))
                assertEquals(2, repo.getTracksForPlaylist("pl1").size)
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun `cleanupOrphanedCacheFiles removes unreferenced files while preserving active cache and part files`() {
        val context = ApplicationProvider.getApplicationContext<App>()
        val db = newInMemoryDb()
        val audioDir = File(context.filesDir, "offline_audio").apply { mkdirs() }
        val thumbDir = File(context.filesDir, "offline_thumbs").apply { mkdirs() }
        val keptAudio = File(audioDir, "kept.m4a").apply { writeBytes(ByteArray(2048)) }
        val orphanAudio = File(audioDir, "orphan.m4a").apply { writeBytes(ByteArray(2048)) }
        val activePart = File(audioDir, "downloading.m4a.part").apply { writeBytes(ByteArray(512)) }
        val keptThumb = File(thumbDir, "kept.jpg").apply { writeBytes(ByteArray(512)) }
        val orphanThumb = File(thumbDir, "orphan.jpg").apply { writeBytes(ByteArray(512)) }
        try {
            val repo = MusicRepository(context, db)
            runBlocking {
                db.playlistDao().upsert(PlaylistEntity("p1", "url", "P1", "U", null, 1))
                db.trackDao().upsert(
                    TrackEntity(
                        id = "p1__kept",
                        playlistId = "p1",
                        videoId = "kept",
                        sourceUrl = "url",
                        title = "Kept",
                        artist = "A",
                        durationSec = 100L,
                        thumbnailUrl = null,
                        localAudioPath = keptAudio.absolutePath,
                        localThumbPath = keptThumb.absolutePath,
                        cacheState = CacheState.CACHED,
                        cacheProgress = 100
                    )
                )

                val deleted = repo.cleanupOrphanedCacheFiles()
                assertEquals(2, deleted)
                assertTrue(keptAudio.exists())
                assertTrue(keptThumb.exists())
                assertTrue(activePart.exists())
                assertFalse(orphanAudio.exists())
                assertFalse(orphanThumb.exists())
            }
        } finally {
            db.close()
            keptAudio.delete()
            orphanAudio.delete()
            activePart.delete()
            keptThumb.delete()
            orphanThumb.delete()
        }
    }

    @Test
    fun `moveTrackInPlaylist persists new sortOrder without data loss`() {
        val context = ApplicationProvider.getApplicationContext<App>()
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val repo = MusicRepository(context, db)
            runBlocking {
                db.playlistDao().upsert(
                    PlaylistEntity("pl_ord", "https://youtube.com/playlist?list=pl_ord", "Order PL", "U", null, 3)
                )
                db.trackDao().upsertAll(
                    listOf(
                        TrackEntity("pl_ord__t1", "pl_ord", "t1", "https://youtube.com/watch?v=t1", "Track 1", "A", 100L, null, sortOrder = 0),
                        TrackEntity("pl_ord__t2", "pl_ord", "t2", "https://youtube.com/watch?v=t2", "Track 2", "B", 110L, null, sortOrder = 1),
                        TrackEntity("pl_ord__t3", "pl_ord", "t3", "https://youtube.com/watch?v=t3", "Track 3", "C", 120L, null, sortOrder = 2)
                    )
                )
                assertTrue(repo.moveTrackInPlaylist("pl_ord", 2, 0))
                val reordered = repo.getTracksForPlaylist("pl_ord")
                assertEquals(listOf("pl_ord__t3", "pl_ord__t1", "pl_ord__t2"), reordered.map { it.id })
                assertEquals(listOf(0, 1, 2), reordered.map { it.sortOrder })
                assertFalse(repo.moveTrackInPlaylist("pl_ord", 0, 99))
            }
        } finally {
            db.close()
        }
    }
}
