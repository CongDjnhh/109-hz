package com.ytaudio.offline

import android.Manifest
import android.content.ComponentName
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaSession
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.ytaudio.offline.data.cache.OfflineCacheManager
import com.ytaudio.offline.data.db.AppDatabase
import com.ytaudio.offline.data.model.CacheState
import com.ytaudio.offline.data.model.PlaylistEntity
import com.ytaudio.offline.data.model.TrackEntity
import com.ytaudio.offline.data.repository.MusicRepository
import com.ytaudio.offline.ota.OtaState
import com.ytaudio.offline.ota.OtaUiUpdater
import com.ytaudio.offline.service.OfflineSyncService
import com.ytaudio.offline.service.PlaybackService
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = App::class)
class PlaybackAndManifestRobolectricTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `merged manifest declares WAKE_LOCK and all required foreground playback permissions`() {
        val context = ApplicationProvider.getApplicationContext<App>()
        @Suppress("DEPRECATION")
        val pkgInfo = context.packageManager.getPackageInfo(
            context.packageName,
            PackageManager.GET_PERMISSIONS or PackageManager.GET_SERVICES
        )
        val perms = pkgInfo.requestedPermissions?.toSet().orEmpty()
        assertTrue("Missing WAKE_LOCK permission for ExoPlayer WAKE_MODE_LOCAL", Manifest.permission.WAKE_LOCK in perms)
        assertTrue(Manifest.permission.INTERNET in perms)
        assertTrue(Manifest.permission.ACCESS_NETWORK_STATE in perms)
        assertTrue(Manifest.permission.FOREGROUND_SERVICE in perms)
        assertTrue(Manifest.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK in perms)
        assertTrue(Manifest.permission.FOREGROUND_SERVICE_DATA_SYNC in perms)
        assertTrue(Manifest.permission.POST_NOTIFICATIONS in perms)

        val playbackSvc = context.packageManager.getServiceInfo(
            ComponentName(context, PlaybackService::class.java),
            0
        )
        assertTrue(playbackSvc.exported)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK, playbackSvc.foregroundServiceType)

        val syncSvc = context.packageManager.getServiceInfo(
            ComponentName(context, OfflineSyncService::class.java),
            0
        )
        assertFalse(syncSvc.exported)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC, syncSvc.foregroundServiceType)
    }

    @Test
    @OptIn(UnstableApi::class)
    fun `PlaybackService initializes ExoPlayer and transitions play-pause cleanly without SecurityException`() {
        val context = ApplicationProvider.getApplicationContext<App>()
        val shadowApp = Shadows.shadowOf(context)
        shadowApp.grantPermissions(Manifest.permission.WAKE_LOCK)

        val controller = Robolectric.buildService(PlaybackService::class.java).create()
        val service = controller.get()
        try {
            assertFalse("Pure Direct default should keep DSP disabled", context.audioEffects.state.value.enabled)

            val wavFile = writeMinimalValidWav(tempFolder.newFile("sample.wav"))
            val wavItem = MediaItem.Builder()
                .setMediaId("test-track-1")
                .setUri(android.net.Uri.fromFile(wavFile))
                .setMediaMetadata(
                    MediaMetadata.Builder()
                        .setTitle("Test Track")
                        .setArtist("109 Hz QA")
                        .build()
                )
                .build()

            @Suppress("VisibleForTests")
            val session = service.onGetSession(
                MediaSession.ControllerInfo.createTestOnlyControllerInfo(
                    context.packageName,
                    1000,
                    1000,
                    1,
                    1,
                    true,
                    android.os.Bundle.EMPTY
                )
            )
            assertNotNull(session)
            val player = session!!.player
            player.setMediaItem(wavItem)
            player.prepare()
            player.play()
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            assertTrue("Expected playWhenReady=true after play()", player.playWhenReady)
            assertNull(PlaybackService.snapshot.value.lastError)
            service.emitSnapshot()
            assertEquals("Test Track", PlaybackService.snapshot.value.title)

            service.setPlaybackSpeed(1.25f)
            service.applySmartShuffle(true)
            service.cycleRepeatMode()
            service.setSleepTimer("END_OF_TRACK")
            service.setCrossfadeSeconds(5)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1.25f, PlaybackService.snapshot.value.speed, 0.01f)
            assertEquals("END_OF_TRACK", PlaybackService.snapshot.value.sleepMode)
            assertEquals(5, PlaybackService.snapshot.value.crossfadeSec)

            player.moveMediaItem(0, 0)
            player.pause()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertFalse("Expected playWhenReady=false after pause()", player.playWhenReady)
            assertFalse("Playback ticker must not run while paused", service.isTickerActive)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun `Room MIGRATION_1_2 preserves existing playlists and tracks and supports favorites and history`() {
        val context = ApplicationProvider.getApplicationContext<App>()
        val dbName = "migration_test_v1_v2.db"
        context.deleteDatabase(dbName)

        // Create authentic v1 schema database using SQLiteOpenHelper directly
        val v1Config = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(dbName)
            .callback(object : SupportSQLiteOpenHelper.Callback(1) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    db.execSQL(
                        "CREATE TABLE IF NOT EXISTS `playlists` (`id` TEXT NOT NULL, `sourceUrl` TEXT NOT NULL, `title` TEXT NOT NULL, `uploader` TEXT NOT NULL, `thumbnailUrl` TEXT, `trackCount` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, PRIMARY KEY(`id`))"
                    )
                    db.execSQL(
                        "CREATE TABLE IF NOT EXISTS `tracks` (`id` TEXT NOT NULL, `playlistId` TEXT NOT NULL, `videoId` TEXT NOT NULL, `sourceUrl` TEXT NOT NULL, `title` TEXT NOT NULL, `artist` TEXT NOT NULL, `durationSec` INTEGER NOT NULL, `thumbnailUrl` TEXT, `localThumbPath` TEXT, `localAudioPath` TEXT, `codecInfo` TEXT, `bitrateKbps` INTEGER NOT NULL, `fileSizeBytes` INTEGER NOT NULL, `cacheProgress` INTEGER NOT NULL, `cacheState` TEXT NOT NULL, `errorMessage` TEXT, `sortOrder` INTEGER NOT NULL, PRIMARY KEY(`id`), FOREIGN KEY(`playlistId`) REFERENCES `playlists`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)"
                    )
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_tracks_playlistId` ON `tracks` (`playlistId`)")
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_tracks_videoId` ON `tracks` (`videoId`)")
                    db.execSQL(
                        "INSERT INTO playlists VALUES ('pl1','https://youtube.com/playlist?list=pl1','HVL','MCK',NULL,1,1000)"
                    )
                    db.execSQL(
                        "INSERT INTO tracks VALUES ('pl1__v1','pl1','v1','https://youtube.com/watch?v=v1','Elegie','MCK',200,NULL,NULL,'/tmp/a.webm','opus',160,4096,100,'CACHED',NULL,0)"
                    )
                }

                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
            })
            .build()
        FrameworkSQLiteOpenHelperFactory().create(v1Config).writableDatabase.close()

        val migratedDb = Room.databaseBuilder(context, AppDatabase::class.java, dbName)
            .addMigrations(AppDatabase.MIGRATION_1_2, AppDatabase.MIGRATION_2_3)
            .allowMainThreadQueries()
            .build()

        try {
            val repo = MusicRepository(context, migratedDb)
            runBlocking {
                val tracks = repo.getTracksForPlaylist("pl1")
                assertEquals(1, tracks.size)
                assertEquals("Elegie", tracks[0].title)
                assertFalse(tracks[0].isFavorite)
                assertEquals(0L, tracks[0].lastPlayedAt)
                assertNull(tracks[0].lyricsSynced)

                val favResult = repo.toggleFavorite("pl1__v1")
                assertTrue(favResult)
                assertEquals(1, repo.getFavoriteTracks().size)

                repo.recordTrackPlayed("pl1__v1")
                val hist = repo.getRecentlyPlayed()
                assertEquals(1, hist.size)
                assertEquals(1, hist[0].playCount)
                assertTrue(hist[0].lastPlayedAt > 0L)

                val customPl = repo.createCustomPlaylist("Chill Đêm")
                assertTrue(repo.addTrackToPlaylist("pl1__v1", customPl.id))
                assertEquals(1, repo.getTracksForPlaylist(customPl.id).size)

                val onlineFav = repo.setFavoriteForOnlineTrack(
                    videoId = "xyz123",
                    title = "Ngổn Ngang",
                    artist = "MCK",
                    durationSec = 195L,
                    thumbnailUrl = null
                )
                assertTrue(onlineFav)
                assertEquals(2, repo.getFavoriteTracks().size)
                assertFalse(repo.toggleFavorite("online_xyz123"))
                assertEquals(1, repo.getFavoriteTracks().size)
            }
        } finally {
            migratedDb.close()
            context.deleteDatabase(dbName)
        }
    }

    @Test
    fun `OfflineCacheManager validates partial or corrupted downloads cleanly`() {
        val context = ApplicationProvider.getApplicationContext<App>()
        val cache = OfflineCacheManager(context)
        val goodPayload = ByteArray(2048) { (it % 251).toByte() }
        val tinyPayload = ByteArray(128) { 1 }

        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val serverThread = thread(isDaemon = true) {
            while (!server.isClosed) {
                runCatching {
                    server.accept().use { sock ->
                        val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                        val reqLine = reader.readLine().orEmpty()
                        while (true) {
                            val line = reader.readLine()
                            if (line.isNullOrEmpty()) break
                        }
                        val path = reqLine.split(" ").getOrNull(1).orEmpty()
                        val body = if (path == "/good.webm") goodPayload else tinyPayload
                        val headers = "HTTP/1.1 200 OK\r\nContent-Type: audio/webm\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                        val out = sock.getOutputStream()
                        out.write(headers.toByteArray(Charsets.US_ASCII))
                        out.write(body)
                        out.flush()
                    }
                }
            }
        }

        try {
            val port = server.localPort
            val okFile = runBlocking {
                cache.downloadAudioToPrivateCache("vid_ok_1", "http://127.0.0.1:$port/good.webm", "webm") {}
            }
            assertTrue(okFile.isFile)
            assertEquals(goodPayload.size.toLong(), okFile.length())

            val badResult = runCatching {
                runBlocking {
                    cache.downloadAudioToPrivateCache("vid_bad_1", "http://127.0.0.1:$port/tiny.webm", "webm") {}
                }
            }
            assertTrue("Tiny/corrupted audio payload must fail validation", badResult.isFailure)
        } finally {
            cache.clearAllCacheFiles()
            server.close()
            serverThread.join(1000)
        }
    }

    @Test
    fun `OtaUiUpdater defaults to CongDjnhh 109-hz Pages URL and applies signed SHA256 UI zip over HTTP`() {
        val context = ApplicationProvider.getApplicationContext<App>()
        val kp = java.security.KeyPairGenerator.getInstance("EC").apply {
            initialize(java.security.spec.ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()
        val pubPem = "-----BEGIN PUBLIC KEY-----\n" +
            java.util.Base64.getEncoder().encodeToString(kp.public.encoded) +
            "\n-----END PUBLIC KEY-----"

        val updater = OtaUiUpdater(context, allowDebugCustomUrls = true, publicKeyPem = pubPem)
        assertEquals("https://congdjnhh.github.io/109-hz/manifest.json", updater.state.value.manifestUrl)
        assertEquals(
            "https://congdjnhh.github.io/109-hz/manifest.json",
            OtaUiUpdater.normalizeInputUrl("https://congdjnhh.github.io/109-hz/")
        )

        val zipBytes = buildZipBytes(
            mapOf(
                "index.html" to "<!doctype html><html><body>109 Hz OTA</body></html>",
                "app.js" to "console.log('ota-ok');"
            )
        )
        val sha = sha256(zipBytes)
        val newVersion = "${OtaState.BUNDLED_VERSION}-ota.99"
        val minNative = OtaState.BUNDLED_VERSION
        val sigBytes = java.security.Signature.getInstance("SHA256withECDSA").run {
            initSign(kp.private)
            update(OtaUiUpdater.signingPayload(newVersion, sha, minNative))
            sign()
        }
        val sigB64 = java.util.Base64.getEncoder().encodeToString(sigBytes)
        val manifestBytes = """{"version":"$newVersion","bundleUrl":"ui-bundle.zip","sha256":"$sha","minNativeVersion":"$minNative","signature":"$sigB64","notes":"Test OTA"}"""
            .toByteArray(Charsets.UTF_8)

        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val serverThread = thread(isDaemon = true) {
            while (!server.isClosed) {
                runCatching {
                    server.accept().use { sock ->
                        val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                        val reqLine = reader.readLine().orEmpty()
                        while (true) {
                            val line = reader.readLine()
                            if (line.isNullOrEmpty()) break
                        }
                        val path = reqLine.split(" ").getOrNull(1).orEmpty()
                        val (contentType, body) = when (path) {
                            "/manifest.json" -> "application/json" to manifestBytes
                            "/ui-bundle.zip" -> "application/zip" to zipBytes
                            else -> "text/plain" to ByteArray(0)
                        }
                        val status = if (body.isEmpty()) "404 Not Found" else "200 OK"
                        val out = sock.getOutputStream()
                        val headers = "HTTP/1.1 $status\r\nContent-Type: $contentType\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                        out.write(headers.toByteArray(Charsets.US_ASCII))
                        if (body.isNotEmpty()) out.write(body)
                        out.flush()
                    }
                }
            }
        }

        try {
            val port = server.localPort
            updater.setManifestUrl("http://127.0.0.1:$port")
            assertEquals("http://127.0.0.1:$port/manifest.json", updater.state.value.manifestUrl)

            runBlocking {
                updater.checkAvailableSilently()
                assertEquals(newVersion, updater.state.value.availableVersion)

                val applied = updater.checkAndApplyUpdate()
                assertTrue("Expected OTA update apply to succeed", applied.getOrDefault(false))
            }

            assertEquals(newVersion, updater.state.value.activeVersion)
            assertTrue(updater.state.value.isCustomBundleActive)
            val bundleIndex = File(context.filesDir, "ui_bundle/index.html")
            assertTrue(bundleIndex.isFile)
            assertTrue(bundleIndex.readText().contains("109 Hz OTA"))

            updater.resetToBundled()
            assertEquals(OtaState.BUNDLED_VERSION, updater.state.value.activeVersion)
            assertFalse(updater.state.value.isCustomBundleActive)
        } finally {
            server.close()
            serverThread.join(1000)
        }
    }

    private fun buildZipBytes(files: Map<String, String>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            files.forEach { (name, content) ->
                zos.putNextEntry(ZipEntry(name))
                zos.write(content.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    private fun sha256(bytes: ByteArray): String {
        val md = MessageDigest.getInstance("SHA-256").digest(bytes)
        return md.joinToString("") { "%02x".format(it) }
    }

    private fun writeMinimalValidWav(target: File): File {
        // 0.1s mono 16-bit 44.1kHz PCM WAV header + silent frames
        val sampleRate = 44100
        val dataSize = 8820
        val totalSize = 36 + dataSize
        val header = ByteArray(44 + dataSize)
        "RIFF".toByteArray().copyInto(header, 0)
        intLe(totalSize, header, 4)
        "WAVEfmt ".toByteArray().copyInto(header, 8)
        intLe(16, header, 16)
        shortLe(1, header, 20)
        shortLe(1, header, 22)
        intLe(sampleRate, header, 24)
        intLe(sampleRate * 2, header, 28)
        shortLe(2, header, 32)
        shortLe(16, header, 34)
        "data".toByteArray().copyInto(header, 36)
        intLe(dataSize, header, 40)
        target.writeBytes(header)
        return target
    }

    private fun intLe(v: Int, out: ByteArray, offset: Int) {
        out[offset] = (v and 0xFF).toByte()
        out[offset + 1] = ((v ushr 8) and 0xFF).toByte()
        out[offset + 2] = ((v ushr 16) and 0xFF).toByte()
        out[offset + 3] = ((v ushr 24) and 0xFF).toByte()
    }

    @Test
    @OptIn(UnstableApi::class)
    fun `lock screen media buttons expose shuffle and repeat and manifest registers widget provider`() {
        val offButtons = PlaybackService.buildMediaButtonPreferences(false, Player.REPEAT_MODE_OFF)
        assertEquals(2, offButtons.size)
        assertEquals(PlaybackService.CMD_TOGGLE_SHUFFLE, offButtons[0].sessionCommand?.customAction)
        assertEquals(CommandButton.ICON_SHUFFLE_OFF, offButtons[0].icon)
        assertEquals(PlaybackService.CMD_CYCLE_REPEAT, offButtons[1].sessionCommand?.customAction)
        assertEquals(CommandButton.ICON_REPEAT_OFF, offButtons[1].icon)

        val activeButtons = PlaybackService.buildMediaButtonPreferences(true, Player.REPEAT_MODE_ONE)
        assertEquals(CommandButton.ICON_SHUFFLE_ON, activeButtons[0].icon)
        assertEquals(CommandButton.ICON_REPEAT_ONE, activeButtons[1].icon)

        val context = ApplicationProvider.getApplicationContext<App>()
        val receiverInfo = context.packageManager.getReceiverInfo(
            ComponentName(context, com.ytaudio.offline.widget.MusicWidgetProvider::class.java),
            PackageManager.GET_META_DATA
        )
        assertTrue(receiverInfo.exported)
        assertNotNull(receiverInfo.metaData?.getInt("android.appwidget.provider"))
    }

    @Test
    @OptIn(UnstableApi::class)
    fun `applySmartShuffle while playing reorders upcoming queue immediately and restores on disable`() {
        val context = ApplicationProvider.getApplicationContext<App>()
        Shadows.shadowOf(context).grantPermissions(Manifest.permission.WAKE_LOCK)

        val url = "https://youtube.com/playlist?list=PLG5bpInXG8Sc&si=B3VXuvC5vumSWE6B"
        assertTrue(com.ytaudio.offline.data.network.YouTubeExtractor.isSupportedYouTubeUrl(url))
        assertTrue(com.ytaudio.offline.data.network.YouTubeExtractor.isPlaylistUrl(url))
        assertEquals("PLG5bpInXG8Sc", com.ytaudio.offline.data.network.YouTubeExtractor.extractPlaylistId(url))

        val controller = Robolectric.buildService(PlaybackService::class.java).create()
        val service = controller.get()
        try {
            val wavFile = writeMinimalValidWav(tempFolder.newFile("shuffle_test.wav"))
            val items = (0 until 8).map { i ->
                MediaItem.Builder()
                    .setMediaId("track-$i")
                    .setUri(android.net.Uri.fromFile(wavFile))
                    .setMediaMetadata(
                        MediaMetadata.Builder()
                            .setTitle("Song $i")
                            .setArtist("Artist ${i % 4}")
                            .build()
                    )
                    .build()
            }
            @Suppress("VisibleForTests")
            val session = service.onGetSession(
                MediaSession.ControllerInfo.createTestOnlyControllerInfo(
                    context.packageName,
                    1000,
                    1000,
                    1,
                    1,
                    true,
                    android.os.Bundle.EMPTY
                )
            )!!
            val player = session.player
            player.setMediaItems(items, 2, 0L)
            player.prepare()
            player.play()
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            assertEquals("track-2", player.currentMediaItem?.mediaId)

            service.applySmartShuffle(true)
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            assertTrue(player.shuffleModeEnabled)
            assertEquals("Playing track must stay active without interruption", "track-2", player.currentMediaItem?.mediaId)
            assertEquals(8, player.mediaItemCount)
            assertEquals(0, player.currentMediaItemIndex)
            assertEquals(1, player.nextMediaItemIndex)

            service.applySmartShuffle(false)
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            assertFalse(player.shuffleModeEnabled)
            assertEquals("track-2", player.currentMediaItem?.mediaId)
            assertEquals(2, player.currentMediaItemIndex)
            val restoredIds = (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId }
            assertEquals((0 until 8).map { "track-$it" }, restoredIds)
        } finally {
            controller.destroy()
        }
    }

    private fun shortLe(v: Int, out: ByteArray, offset: Int) {
        out[offset] = (v and 0xFF).toByte()
        out[offset + 1] = ((v ushr 8) and 0xFF).toByte()
    }
}
