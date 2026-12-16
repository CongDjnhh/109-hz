package com.ytaudio.offline

import android.Manifest
import android.os.Bundle
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.test.core.app.ApplicationProvider
import com.ytaudio.offline.data.cache.OfflineCacheManager
import com.ytaudio.offline.data.model.CacheState
import com.ytaudio.offline.service.PlaybackService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = App::class)
class PlaybackAndDownloadsStage4Test {

    @Test
    @OptIn(UnstableApi::class)
    fun `END_OF_TRACK sleep timer enables pauseAtEndOfMediaItems even under REPEAT_MODE_ONE`() {
        val context = ApplicationProvider.getApplicationContext<App>()
        Shadows.shadowOf(context).grantPermissions(Manifest.permission.WAKE_LOCK)

        val controller = Robolectric.buildService(PlaybackService::class.java).create()
        val service = controller.get()
        try {
            @Suppress("VisibleForTests")
            val session = service.onGetSession(
                MediaSession.ControllerInfo.createTestOnlyControllerInfo(
                    context.packageName, 1000, 1000, 1, 1, true, Bundle.EMPTY
                )
            )
            assertNotNull(session)
            val exo = session!!.player as ExoPlayer
            exo.repeatMode = Player.REPEAT_MODE_ONE

            service.setSleepTimer("END_OF_TRACK")
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            assertTrue(
                "END_OF_TRACK sleep timer must set pauseAtEndOfMediaItems=true so REPEAT_MODE_ONE stops cleanly",
                exo.pauseAtEndOfMediaItems
            )

            service.setSleepTimer("OFF")
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertFalse(
                "Turning sleep timer OFF must clear pauseAtEndOfMediaItems",
                exo.pauseAtEndOfMediaItems
            )
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun `OfflineCacheManager resumes from existing part file via HTTP Range header`() {
        val context = ApplicationProvider.getApplicationContext<App>()
        val cache = OfflineCacheManager(context)
        val fullPayload = ByteArray(4096) { (it % 251).toByte() }
        val audioDir = File(context.filesDir, "offline_audio").apply { mkdirs() }
        val partFile = File(audioDir, "vid_resume_1.m4a.part")
        partFile.writeBytes(fullPayload.copyOfRange(0, 2048))

        val receivedRanges = CopyOnWriteArrayList<String>()
        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val serverThread = thread(isDaemon = true) {
            while (!server.isClosed) {
                runCatching {
                    server.accept().use { sock ->
                        val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                        reader.readLine()
                        var rangeHeader = ""
                        while (true) {
                            val line = reader.readLine()
                            if (line.isNullOrEmpty()) break
                            if (line.startsWith("Range:", ignoreCase = true)) {
                                rangeHeader = line.substringAfter(":").trim()
                            }
                        }
                        receivedRanges.add(rangeHeader)
                        val match = Regex("bytes=(\\d+)-(\\d*)").find(rangeHeader)
                        val start = match?.groupValues?.get(1)?.toIntOrNull() ?: 0
                        val reqEnd = match?.groupValues?.get(2)?.toIntOrNull() ?: (fullPayload.size - 1)
                        val end = minOf(reqEnd, fullPayload.size - 1)
                        val slice = fullPayload.copyOfRange(start, end + 1)
                        val headers = buildString {
                            append("HTTP/1.1 206 Partial Content\r\n")
                            append("Content-Type: audio/mp4\r\n")
                            append("Content-Range: bytes $start-$end/${fullPayload.size}\r\n")
                            append("Content-Length: ${slice.size}\r\n")
                            append("Connection: close\r\n\r\n")
                        }
                        val out = sock.getOutputStream()
                        out.write(headers.toByteArray(Charsets.US_ASCII))
                        out.write(slice)
                        out.flush()
                    }
                }
            }
        }

        try {
            val port = server.localPort
            val result = runBlocking {
                cache.downloadAudioToPrivateCache(
                    videoId = "vid_resume_1",
                    streamUrl = "http://127.0.0.1:$port/audio.m4a",
                    extension = "m4a"
                ) {}
            }
            assertTrue("Expected Range header to resume from offset 2048, got $receivedRanges",
                receivedRanges.any { it.startsWith("bytes=2048-") })
            assertEquals(fullPayload.size.toLong(), result.length())
            assertArrayEquals(fullPayload, result.readBytes())
        } finally {
            cache.clearAllCacheFiles()
            server.close()
            serverThread.join(1000)
        }
    }

    @Test
    fun `OfflineCacheManager serializes concurrent downloads of the same videoId`() {
        val context = ApplicationProvider.getApplicationContext<App>()
        val cache = OfflineCacheManager(context)
        val payload = ByteArray(4096) { ((it * 7) % 251).toByte() }

        val inFlight = AtomicInteger(0)
        val maxInFlight = AtomicInteger(0)
        val requestCount = AtomicInteger(0)

        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val serverThread = thread(isDaemon = true) {
            while (!server.isClosed) {
                runCatching {
                    val sock = server.accept()
                    thread(isDaemon = true) {
                        sock.use {
                            val current = inFlight.incrementAndGet()
                            maxInFlight.updateAndGet { prev -> maxOf(prev, current) }
                            requestCount.incrementAndGet()
                            try {
                                val reader = BufferedReader(InputStreamReader(it.getInputStream()))
                                while (true) {
                                    val line = reader.readLine()
                                    if (line.isNullOrEmpty()) break
                                }
                                Thread.sleep(250)
                                val headers = "HTTP/1.1 200 OK\r\nContent-Type: audio/mp4\r\nContent-Length: ${payload.size}\r\nConnection: close\r\n\r\n"
                                val out = it.getOutputStream()
                                out.write(headers.toByteArray(Charsets.US_ASCII))
                                out.write(payload)
                                out.flush()
                            } finally {
                                inFlight.decrementAndGet()
                            }
                        }
                    }
                }
            }
        }

        try {
            val port = server.localPort
            val files = runBlocking {
                listOf(
                    async { cache.downloadAudioToPrivateCache("vid_lock_1", "http://127.0.0.1:$port/a.m4a", "m4a") {} },
                    async { cache.downloadAudioToPrivateCache("vid_lock_1", "http://127.0.0.1:$port/a.m4a", "m4a") {} }
                ).awaitAll()
            }
            assertEquals("Same videoId must never download concurrently", 1, maxInFlight.get())
            assertEquals("Second caller should reuse completed file without re-downloading", 1, requestCount.get())
            assertArrayEquals(payload, files[0].readBytes())
            assertArrayEquals(payload, files[1].readBytes())
        } finally {
            cache.clearAllCacheFiles()
            server.close()
            serverThread.join(1000)
        }
    }

    @Test
    fun `OfflineCacheManager preserves part file on coroutine cancellation`() {
        val context = ApplicationProvider.getApplicationContext<App>()
        val cache = OfflineCacheManager(context)
        val totalSize = 1024 * 1024
        val chunk = ByteArray(16 * 1024) { 42 }

        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val serverThread = thread(isDaemon = true) {
            while (!server.isClosed) {
                runCatching {
                    server.accept().use { sock ->
                        val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                        while (true) {
                            val line = reader.readLine()
                            if (line.isNullOrEmpty()) break
                        }
                        val headers = "HTTP/1.1 206 Partial Content\r\nContent-Type: audio/mp4\r\nContent-Range: bytes 0-${totalSize - 1}/$totalSize\r\nContent-Length: $totalSize\r\nConnection: close\r\n\r\n"
                        val out = sock.getOutputStream()
                        out.write(headers.toByteArray(Charsets.US_ASCII))
                        repeat(64) {
                            out.write(chunk)
                            out.flush()
                            Thread.sleep(40)
                        }
                    }
                }
            }
        }

        try {
            val port = server.localPort
            var cancelled = false
            runBlocking {
                val job = launch {
                    try {
                        cache.downloadAudioToPrivateCache("vid_cancel_1", "http://127.0.0.1:$port/slow.m4a", "m4a") {}
                    } catch (_: CancellationException) {
                        cancelled = true
                    }
                }
                delay(180)
                job.cancel()
                job.join()
            }
            assertTrue("Download coroutine must propagate CancellationException", cancelled)
            val partFile = File(File(context.filesDir, "offline_audio"), "vid_cancel_1.m4a.part")
            assertTrue("Cancelled download must preserve .part file for later resume", partFile.exists() && partFile.length() > 0L)
        } finally {
            cache.clearAllCacheFiles()
            server.close()
            serverThread.join(1000)
        }
    }

    @Test
    fun `SmartShuffleEngine pickRandomStartIndex varies starting track instead of pinning 0`() {
        val picks = (1..20).map { seed ->
            com.ytaudio.offline.audio.SmartShuffleEngine.pickRandomStartIndex(10, kotlin.random.Random(seed))
        }.toSet()
        assertTrue("Expected varied starting indices, got $picks", picks.size > 1)
        assertTrue("All indices must be within bounds", picks.all { it in 0 until 10 })
    }

    @Test
    fun `OfflineSyncService onTimeout pauses sync cleanly without throwing`() {
        val controller = Robolectric.buildService(com.ytaudio.offline.service.OfflineSyncService::class.java).create()
        val service = controller.get()
        try {
            service.onTimeout(1, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            val state = com.ytaudio.offline.service.OfflineSyncService.syncState.value
            assertFalse("onTimeout must stop active running state", state.isRunning)
            assertTrue("onTimeout must mark sync as paused so user can resume", state.isPaused)
        } finally {
            controller.destroy()
        }
    }
}
