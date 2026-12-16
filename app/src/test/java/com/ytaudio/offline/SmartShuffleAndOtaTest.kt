package com.ytaudio.offline

import com.ytaudio.offline.audio.SmartShuffleEngine
import com.ytaudio.offline.audio.SmartTrackRef
import com.ytaudio.offline.ota.OtaUiUpdater
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.random.Random

class SmartShuffleAndOtaTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `smart shuffle covers every track once and avoids back to back same artist when possible`() {
        val tracks = listOf(
            SmartTrackRef("1", "MCK"),
            SmartTrackRef("2", "MCK"),
            SmartTrackRef("3", "MCK"),
            SmartTrackRef("4", "tlinh"),
            SmartTrackRef("5", "Wren Evans"),
            SmartTrackRef("6", "Low G")
        )
        val order = SmartShuffleEngine.buildSmartShuffleOrder(tracks, currentIndex = 0, random = Random(42))
        assertEquals(tracks.size, order.size)
        assertEquals(0, order.first())
        assertEquals((0 until tracks.size).toSet(), order.toSet())
        // Track 0 is MCK, so track at position 1 must not be MCK since other artists exist
        assertFalse(tracks[order[1]].artist == "MCK")
    }

    @Test
    fun `ota URL validation permits HTTPS and LAN HTTP only`() {
        assertTrue(OtaUiUpdater.isValidOtaUrl("https://user.github.io/yt-offline-ui/manifest.json"))
        assertTrue(OtaUiUpdater.isValidOtaUrl("http://192.168.1.45:8088/manifest.json"))
        assertTrue(OtaUiUpdater.isValidOtaUrl("http://10.0.2.2:8088/manifest.json"))
        assertTrue(OtaUiUpdater.isValidOtaUrl("http://localhost:8088/manifest.json"))
        assertFalse(OtaUiUpdater.isValidOtaUrl("http://evil.example.com/manifest.json"))
        assertFalse(OtaUiUpdater.isValidOtaUrl("file:///sdcard/manifest.json"))
    }

    @Test
    fun `ota manifest parser resolves relative bundle url and sha256`() {
        val sha = "a".repeat(64)
        val json = """{"version":"2.0.5","bundleUrl":"ui-bundle.zip","sha256":"$sha","minNativeVersion":"2.0.0","signature":"sig","notes":"Polish UI"}"""
        val manifest = OtaUiUpdater.parseManifest(json, "http://192.168.1.10:8088/manifest.json")
        assertEquals("2.0.5", manifest.version)
        assertEquals("http://192.168.1.10:8088/ui-bundle.zip", manifest.bundleUrl)
        assertEquals(sha, manifest.sha256)
        assertEquals("2.0.0", manifest.minNativeVersion)
        assertEquals("Polish UI", manifest.notes)
    }

    @Test(expected = SecurityException::class)
    fun `extractZipSafely blocks Zip Slip path traversal`() {
        val zipFile = tempFolder.newFile("malicious.zip")
        ZipOutputStream(FileOutputStream(zipFile)).use { zos ->
            zos.putNextEntry(ZipEntry("../../escape.txt"))
            zos.write("bad".toByteArray())
            zos.closeEntry()
        }
        val destDir = tempFolder.newFolder("dest")
        OtaUiUpdater.extractZipSafely(zipFile, destDir)
    }

    @Test
    fun `extractZipSafely extracts valid UI bundle cleanly`() {
        val zipFile = tempFolder.newFile("valid.zip")
        ZipOutputStream(FileOutputStream(zipFile)).use { zos ->
            zos.putNextEntry(ZipEntry("index.html"))
            zos.write("<html>ok</html>".toByteArray())
            zos.closeEntry()
        }
        val destDir = tempFolder.newFolder("valid_dest")
        OtaUiUpdater.extractZipSafely(zipFile, destDir)
        assertTrue(File(destDir, "index.html").isFile)
    }
}
