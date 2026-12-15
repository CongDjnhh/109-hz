package com.ytaudio.offline

import android.Manifest
import android.content.ComponentName
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaSession
import androidx.test.core.app.ApplicationProvider
import com.ytaudio.offline.data.cache.OfflineCacheManager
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
            assertNotNull(PlaybackService.activeInstance)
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
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1.25f, PlaybackService.snapshot.value.speed, 0.01f)
            assertEquals("END_OF_TRACK", PlaybackService.snapshot.value.sleepMode)

            player.pause()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertFalse("Expected playWhenReady=false after pause()", player.playWhenReady)
        } finally {
            controller.destroy()
        }
        assertNull(PlaybackService.activeInstance)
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
    fun `OtaUiUpdater defaults to CongDjnhh 109-hz Pages URL and applies real SHA256 UI zip over HTTP`() {
        val context = ApplicationProvider.getApplicationContext<App>()
        val updater = OtaUiUpdater(context)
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
        val newVersion = "2.1.2-test"
        val manifestBytes = """{"version":"$newVersion","bundleUrl":"ui-bundle.zip","sha256":"$sha","notes":"Test OTA"}"""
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

    private fun shortLe(v: Int, out: ByteArray, offset: Int) {
        out[offset] = (v and 0xFF).toByte()
        out[offset + 1] = ((v ushr 8) and 0xFF).toByte()
    }
}
