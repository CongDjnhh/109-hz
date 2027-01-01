package com.ytaudio.offline

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.ytaudio.offline.audio.DspState
import com.ytaudio.offline.bridge.BridgeStateSerializer
import com.ytaudio.offline.data.db.AppDatabase
import com.ytaudio.offline.data.model.CacheState
import com.ytaudio.offline.data.model.PlaylistEntity
import com.ytaudio.offline.data.model.TrackEntity
import com.ytaudio.offline.data.network.AudioQualityPref
import com.ytaudio.offline.data.repository.MusicRepository
import com.ytaudio.offline.ota.OtaState
import com.ytaudio.offline.service.CrossfadeCurve
import com.ytaudio.offline.service.PlaybackSnapshot
import com.ytaudio.offline.service.SyncStatus
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import kotlin.math.sqrt

@RunWith(RobolectricTestRunner::class)
@Config(application = App::class, sdk = [34])
class CrossfadeAndOfflineDownloadsTest {

    private fun newInMemoryDb(): AppDatabase {
        val context = ApplicationProvider.getApplicationContext<App>()
        return Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @Test
    fun `CrossfadeCurve equalPowerGains maintains constant power and clamps inputs`() {
        val (out0, in0) = CrossfadeCurve.equalPowerGains(0f)
        assertEquals(1f, out0, 1e-4f)
        assertEquals(0f, in0, 1e-4f)

        val (outMid, inMid) = CrossfadeCurve.equalPowerGains(0.5f)
        val expectedMid = sqrt(0.5).toFloat()
        assertEquals(expectedMid, outMid, 1e-4f)
        assertEquals(expectedMid, inMid, 1e-4f)

        val (out1, in1) = CrossfadeCurve.equalPowerGains(1f)
        assertEquals(0f, out1, 1e-4f)
        assertEquals(1f, in1, 1e-4f)

        var prevOut = 2f
        var prevIn = -1f
        for (i in 0..20) {
            val t = i / 20f
            val (fadeOut, fadeIn) = CrossfadeCurve.equalPowerGains(t)
            assertTrue("fadeOut must be in [0,1]", fadeOut in 0f..1f)
            assertTrue("fadeIn must be in [0,1]", fadeIn in 0f..1f)
            val powerSum = fadeOut * fadeOut + fadeIn * fadeIn
            assertEquals("Equal power sum out^2 + in^2 must be ~1.0 at t=$t", 1f, powerSum, 1e-4f)
            assertTrue("fadeOut must be non-increasing", fadeOut <= prevOut + 1e-6f)
            assertTrue("fadeIn must be non-decreasing", fadeIn >= prevIn - 1e-6f)
            prevOut = fadeOut
            prevIn = fadeIn
        }

        val (outNeg, inNeg) = CrossfadeCurve.equalPowerGains(-0.5f)
        assertEquals(1f, outNeg, 1e-4f)
        assertEquals(0f, inNeg, 1e-4f)

        val (outOver, inOver) = CrossfadeCurve.equalPowerGains(1.8f)
        assertEquals(0f, outOver, 1e-4f)
        assertEquals(1f, inOver, 1e-4f)

        val (outNan, inNan) = CrossfadeCurve.equalPowerGains(Float.NaN)
        assertEquals(1f, outNan, 1e-4f)
        assertEquals(0f, inNan, 1e-4f)
    }

    @Test
    fun `removeTrackFromPlaylist preserves cached offline file in hidden offline downloads playlist`() {
        val context = ApplicationProvider.getApplicationContext<App>()
        val db = newInMemoryDb()
        val audioDir = File(context.filesDir, "offline_audio").apply { mkdirs() }
        val thumbDir = File(context.filesDir, "offline_thumbs").apply { mkdirs() }
        val audioFile = File(audioDir, "cf_preserve_v1.m4a").apply { writeBytes(ByteArray(2048) { 7 }) }
        val thumbFile = File(thumbDir, "cf_preserve_v1.jpg").apply { writeBytes(ByteArray(512) { 3 }) }
        try {
            val repo = MusicRepository(context, db)
            runBlocking {
                db.playlistDao().upsert(
                    PlaylistEntity("pl1", "https://youtube.com/playlist?list=pl1", "My Playlist", "109 Hz", null, 1)
                )
                db.trackDao().upsert(
                    TrackEntity(
                        id = "pl1__v1",
                        playlistId = "pl1",
                        videoId = "v1",
                        sourceUrl = "https://youtube.com/watch?v=v1",
                        title = "Saved Track",
                        artist = "Artist",
                        durationSec = 180L,
                        thumbnailUrl = null,
                        localAudioPath = audioFile.absolutePath,
                        localThumbPath = thumbFile.absolutePath,
                        codecInfo = "OPUS",
                        bitrateKbps = 160,
                        fileSizeBytes = audioFile.length(),
                        cacheProgress = 100,
                        cacheState = CacheState.CACHED
                    )
                )

                repo.removeTrackFromPlaylist("pl1__v1")

                assertTrue("Playlist must no longer contain removed track", repo.getTracksForPlaylist("pl1").isEmpty())
                assertEquals(0, repo.getPlaylist("pl1")?.trackCount)
                assertTrue("Physical audio file must survive playlist removal", audioFile.exists())
                assertTrue("Physical thumb file must survive playlist removal", thumbFile.exists())

                val hiddenTracks = repo.getTracksForPlaylist(MusicRepository.OFFLINE_DOWNLOADS_PLAYLIST_ID)
                assertEquals(1, hiddenTracks.size)
                assertEquals("${MusicRepository.OFFLINE_DOWNLOADS_PLAYLIST_ID}_v1", hiddenTracks.first().id)
                assertEquals(audioFile.absolutePath, hiddenTracks.first().localAudioPath)

                val downloaded = repo.getDownloadedTracks()
                assertEquals(1, downloaded.size)
                assertEquals("v1", downloaded.first().videoId)

                // Removing directly from OFFLINE_DOWNLOADS_PLAYLIST_ID deletes physical file if unreferenced
                repo.removeTrackFromPlaylist(hiddenTracks.first().id)
                assertFalse("Removing directly from offline downloads must delete unreferenced audio", audioFile.exists())
                assertFalse("Removing directly from offline downloads must delete unreferenced thumb", thumbFile.exists())
                assertTrue(repo.getDownloadedTracks().isEmpty())
            }
        } finally {
            db.close()
            audioFile.delete()
            thumbFile.delete()
        }
    }

    @Test
    fun `removeTracksFromPlaylist bulk-preserves unreferenced cached files and skips duplicates`() {
        val context = ApplicationProvider.getApplicationContext<App>()
        val db = newInMemoryDb()
        val audioDir = File(context.filesDir, "offline_audio").apply { mkdirs() }
        val audioV1 = File(audioDir, "bulk_v1.m4a").apply { writeBytes(ByteArray(2048) { 1 }) }
        val audioV2 = File(audioDir, "bulk_v2.m4a").apply { writeBytes(ByteArray(2048) { 2 }) }
        try {
            val repo = MusicRepository(context, db)
            runBlocking {
                db.playlistDao().upsert(PlaylistEntity("pl1", "url1", "PL 1", "U", null, 3))
                db.playlistDao().upsert(PlaylistEntity("pl2", "url2", "PL 2", "U", null, 1))
                db.trackDao().upsertAll(
                    listOf(
                        TrackEntity(
                            id = "pl1__v1", playlistId = "pl1", videoId = "v1", sourceUrl = "u1",
                            title = "Only In PL1", artist = "A", durationSec = 100L, thumbnailUrl = null,
                            localAudioPath = audioV1.absolutePath, fileSizeBytes = 2048L,
                            cacheProgress = 100, cacheState = CacheState.CACHED, sortOrder = 0
                        ),
                        TrackEntity(
                            id = "pl1__v2", playlistId = "pl1", videoId = "v2", sourceUrl = "u2",
                            title = "Shared In PL2", artist = "B", durationSec = 110L, thumbnailUrl = null,
                            localAudioPath = audioV2.absolutePath, fileSizeBytes = 2048L,
                            cacheProgress = 100, cacheState = CacheState.CACHED, sortOrder = 1
                        ),
                        TrackEntity(
                            id = "pl1__v3", playlistId = "pl1", videoId = "v3", sourceUrl = "u3",
                            title = "Not Cached", artist = "C", durationSec = 120L, thumbnailUrl = null,
                            cacheState = CacheState.PENDING, sortOrder = 2
                        ),
                        TrackEntity(
                            id = "pl2__v2", playlistId = "pl2", videoId = "v2", sourceUrl = "u2",
                            title = "Shared In PL2", artist = "B", durationSec = 110L, thumbnailUrl = null,
                            localAudioPath = audioV2.absolutePath, fileSizeBytes = 2048L,
                            cacheProgress = 100, cacheState = CacheState.CACHED, sortOrder = 0
                        )
                    )
                )

                val removed = repo.removeTracksFromPlaylist(listOf("pl1__v1", "pl1__v2", "pl1__v3", "missing_id"))
                assertEquals(3, removed)
                assertTrue(repo.getTracksForPlaylist("pl1").isEmpty())
                assertEquals(0, repo.getPlaylist("pl1")?.trackCount)
                assertTrue(audioV1.exists())
                assertTrue(audioV2.exists())

                val hiddenTracks = repo.getTracksForPlaylist(MusicRepository.OFFLINE_DOWNLOADS_PLAYLIST_ID)
                assertEquals(listOf("v1"), hiddenTracks.map { it.videoId })

                val downloadedVideoIds = repo.getDownloadedTracks().map { it.videoId }.toSet()
                assertEquals(setOf("v1", "v2"), downloadedVideoIds)
            }
        } finally {
            db.close()
            audioV1.delete()
            audioV2.delete()
        }
    }

    @Test
    fun `deleteDownloadedTracks and removeTracksCache delete files, remove from playlists, move to removed_offline, and restore single track`() {
        val context = ApplicationProvider.getApplicationContext<App>()
        val db = newInMemoryDb()
        val audioDir = File(context.filesDir, "offline_audio").apply { mkdirs() }
        val thumbDir = File(context.filesDir, "offline_thumbs").apply { mkdirs() }
        val audioV1 = File(audioDir, "del_v1.m4a").apply { writeBytes(ByteArray(2048) { 9 }) }
        val thumbV1 = File(thumbDir, "del_v1.jpg").apply { writeBytes(ByteArray(512) { 4 }) }
        val audioV2 = File(audioDir, "del_v2.m4a").apply { writeBytes(ByteArray(2048) { 8 }) }
        val audioV3 = File(audioDir, "del_v3.m4a").apply { writeBytes(ByteArray(2048) { 6 }) }
        try {
            val repo = MusicRepository(context, db)
            runBlocking {
                db.playlistDao().upsert(PlaylistEntity("pl_user", "url", "User PL", "U", null, 2))
                db.playlistDao().upsert(
                    PlaylistEntity(
                        MusicRepository.OFFLINE_DOWNLOADS_PLAYLIST_ID,
                        "local://offline-downloads",
                        "Các nhạc đã tải",
                        "109 Hz",
                        null,
                        1
                    )
                )
                db.trackDao().upsertAll(
                    listOf(
                        TrackEntity(
                            id = "${MusicRepository.OFFLINE_DOWNLOADS_PLAYLIST_ID}_v1",
                            playlistId = MusicRepository.OFFLINE_DOWNLOADS_PLAYLIST_ID,
                            videoId = "v1",
                            sourceUrl = "u1",
                            title = "Preserved Only",
                            artist = "A",
                            durationSec = 100L,
                            thumbnailUrl = null,
                            localAudioPath = audioV1.absolutePath,
                            localThumbPath = thumbV1.absolutePath,
                            fileSizeBytes = 2048L,
                            cacheProgress = 100,
                            cacheState = CacheState.CACHED
                        ),
                        TrackEntity(
                            id = "pl_user__v2",
                            playlistId = "pl_user",
                            videoId = "v2",
                            sourceUrl = "u2",
                            title = "Playlist Cached",
                            artist = "B",
                            durationSec = 150L,
                            thumbnailUrl = null,
                            localAudioPath = audioV2.absolutePath,
                            fileSizeBytes = 2048L,
                            cacheProgress = 100,
                            cacheState = CacheState.CACHED
                        ),
                        TrackEntity(
                            id = "pl_user__v3",
                            playlistId = "pl_user",
                            videoId = "v3",
                            sourceUrl = "u3",
                            title = "Cache Via TrackId",
                            artist = "C",
                            durationSec = 160L,
                            thumbnailUrl = null,
                            localAudioPath = audioV3.absolutePath,
                            fileSizeBytes = 2048L,
                            cacheProgress = 100,
                            cacheState = CacheState.CACHED
                        )
                    )
                )

                val deleted = repo.deleteDownloadedTracks(listOf("v1", "v2", "v1"))
                assertEquals(2, deleted)
                assertFalse("v1 audio must be deleted", audioV1.exists())
                assertFalse("v1 thumb must be deleted", thumbV1.exists())
                assertFalse("v2 audio must be deleted", audioV2.exists())
                assertTrue("v3 audio must remain untouched", audioV3.exists())

                assertTrue(repo.getTracksForPlaylist(MusicRepository.OFFLINE_DOWNLOADS_PLAYLIST_ID).isEmpty())
                // Deleted offline track v2 is removed from pl_user so no stuck sync banner remains
                assertNull(repo.getTrackById("pl_user__v2"))
                assertEquals(1, repo.getPlaylist("pl_user")?.trackCount)

                val removedByTrackId = repo.removeTracksCache(listOf("pl_user__v3"))
                assertEquals(1, removedByTrackId)
                assertFalse("v3 audio must be deleted via removeTracksCache", audioV3.exists())
                assertNull(repo.getTrackById("pl_user__v3"))
                assertEquals(0, repo.getPlaylist("pl_user")?.trackCount)
                assertTrue(repo.getDownloadedTracks().isEmpty())

                // All 3 moved into __removed_offline__ and excluded from global pending sync
                val removedBucket = repo.getTracksForPlaylist(MusicRepository.REMOVED_OFFLINE_PLAYLIST_ID)
                assertEquals(setOf("v1", "v2", "v3"), removedBucket.map { it.videoId }.toSet())
                assertTrue(repo.getPendingTracks(null).isEmpty())

                // Restoring 1 track moves ONLY that 1 track to __offline_downloads__
                val restored = repo.restoreRemovedOfflineTracks(listOf("${MusicRepository.REMOVED_OFFLINE_PLAYLIST_ID}_v2"))
                assertEquals(listOf("${MusicRepository.OFFLINE_DOWNLOADS_PLAYLIST_ID}_v2"), restored)
                assertEquals(setOf("v1", "v3"), repo.getTracksForPlaylist(MusicRepository.REMOVED_OFFLINE_PLAYLIST_ID).map { it.videoId }.toSet())
                assertEquals(listOf("v2"), repo.getTracksForPlaylist(MusicRepository.OFFLINE_DOWNLOADS_PLAYLIST_ID).map { it.videoId })
            }
        } finally {
            db.close()
            audioV1.delete()
            thumbV1.delete()
            audioV2.delete()
            audioV3.delete()
        }
    }

    @Test
    fun `BridgeStateSerializer hides offline playlist and emits downloadedTracks, launcherPreset, appUpdate`() {
        val serializer = BridgeStateSerializer()
        val playlists = listOf(
            PlaylistEntity(MusicRepository.OFFLINE_DOWNLOADS_PLAYLIST_ID, "local://offline-downloads", "Các nhạc đã tải", "109 Hz", null, 1),
            PlaylistEntity("pl_visible", "https://youtube.com/playlist?list=pl_visible", "Chill", "109 Hz", null, 2)
        )
        val tracks = listOf(
            TrackEntity(
                id = "${MusicRepository.OFFLINE_DOWNLOADS_PLAYLIST_ID}_v1",
                playlistId = MusicRepository.OFFLINE_DOWNLOADS_PLAYLIST_ID,
                videoId = "v1",
                sourceUrl = "u1",
                title = "Preserved Song",
                artist = "Artist 1",
                durationSec = 200L,
                thumbnailUrl = null,
                localAudioPath = "/tmp/v1.m4a",
                cacheProgress = 100,
                cacheState = CacheState.CACHED
            ),
            TrackEntity(
                id = "pl_visible__v2_null",
                playlistId = "pl_visible",
                videoId = "v2",
                sourceUrl = "u2",
                title = "Dup Without Path",
                artist = "Artist 2",
                durationSec = 180L,
                thumbnailUrl = null,
                localAudioPath = null,
                cacheProgress = 100,
                cacheState = CacheState.CACHED
            ),
            TrackEntity(
                id = "pl_visible__v2_real",
                playlistId = "pl_visible",
                videoId = "v2",
                sourceUrl = "u2",
                title = "Dup With Path",
                artist = "Artist 2",
                durationSec = 180L,
                thumbnailUrl = null,
                localAudioPath = "/tmp/v2.m4a",
                cacheProgress = 100,
                cacheState = CacheState.CACHED
            ),
            TrackEntity(
                id = "pl_visible__v3",
                playlistId = "pl_visible",
                videoId = "v3",
                sourceUrl = "u3",
                title = "Pending Song",
                artist = "Artist 3",
                durationSec = 160L,
                thumbnailUrl = null,
                cacheState = CacheState.PENDING
            )
        )

        val updateObj = JSONObject().put("availableVersion", "3.5.0").put("status", "Có bản cập nhật")
        val json = JSONObject(
            serializer.buildStateJson(
                playlists = playlists,
                allTracks = tracks,
                selPlId = MusicRepository.OFFLINE_DOWNLOADS_PLAYLIST_ID,
                sync = SyncStatus(),
                playback = PlaybackSnapshot(),
                dsp = DspState(),
                otaState = OtaState(),
                importing = false,
                toast = null,
                quality = AudioQualityPref.BEST_ORIGINAL,
                cacheBytes = 4096L,
                sr = emptyList(),
                searching = false,
                launcherPreset = "emerald",
                appUpdateJson = updateObj
            )
        )

        assertEquals("pl_visible", json.getString("activePlaylistId"))
        val playlistsArr = json.getJSONArray("playlists")
        assertEquals(1, playlistsArr.length())
        assertEquals("pl_visible", playlistsArr.getJSONObject(0).getString("id"))

        val downloadedArr = json.getJSONArray("downloadedTracks")
        assertEquals(2, downloadedArr.length())
        val downloadedIds = (0 until downloadedArr.length()).map { downloadedArr.getJSONObject(it).getString("id") }.toSet()
        assertTrue(downloadedIds.contains("${MusicRepository.OFFLINE_DOWNLOADS_PLAYLIST_ID}_v1"))
        assertTrue(downloadedIds.contains("pl_visible__v2_real"))

        assertEquals("emerald", json.getString("launcherPreset"))
        assertEquals("3.5.0", json.getJSONObject("appUpdate").getString("availableVersion"))
    }
}
