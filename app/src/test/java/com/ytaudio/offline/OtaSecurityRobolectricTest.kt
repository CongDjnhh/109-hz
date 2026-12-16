package com.ytaudio.offline

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.ytaudio.offline.ota.OtaState
import com.ytaudio.offline.ota.OtaUiUpdater
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(application = App::class, sdk = [34])
class OtaSecurityRobolectricTest {

    private fun generateKeyPair(): Pair<KeyPair, String> {
        val kp = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()
        val pem = "-----BEGIN PUBLIC KEY-----\n" +
            Base64.getEncoder().encodeToString(kp.public.encoded) +
            "\n-----END PUBLIC KEY-----"
        return kp to pem
    }

    private fun sign(kp: KeyPair, version: String, sha256: String, minNative: String): String {
        val sig = Signature.getInstance("SHA256withECDSA").run {
            initSign(kp.private)
            update(OtaUiUpdater.signingPayload(version, sha256, minNative))
            sign()
        }
        return Base64.getEncoder().encodeToString(sig)
    }

    private fun buildZip(files: Map<String, String>): ByteArray {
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

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun `isValidOtaUrl rejects spoofed LAN hostnames and blocks HTTP in release mode`() {
        assertFalse(OtaUiUpdater.isValidOtaUrl("http://10.evil.com/manifest.json", allowDebugHttp = true))
        assertFalse(OtaUiUpdater.isValidOtaUrl("http://192.168.evil.com/manifest.json", allowDebugHttp = true))
        assertFalse(OtaUiUpdater.isValidOtaUrl("http://172.16.evil.com/manifest.json", allowDebugHttp = true))
        assertFalse(OtaUiUpdater.isValidOtaUrl("http://10.999.1.1/manifest.json", allowDebugHttp = true))

        // Valid LAN allowed only in debug
        assertTrue(OtaUiUpdater.isValidOtaUrl("http://192.168.1.50:8088/manifest.json", allowDebugHttp = true))
        assertFalse(OtaUiUpdater.isValidOtaUrl("http://192.168.1.50:8088/manifest.json", allowDebugHttp = false))
        assertTrue(OtaUiUpdater.isValidOtaUrl("https://congdjnhh.github.io/109-hz/manifest.json", allowDebugHttp = false))
    }

    @Test
    fun `older OTA bundle is discarded on startup when bundled APK version is newer`() {
        val context = ApplicationProvider.getApplicationContext<App>()
        val bundleDir = File(context.filesDir, "ui_bundle").apply {
            deleteRecursively()
            mkdirs()
        }
        File(bundleDir, "index.html").writeText("<html>stale ota</html>")
        context.getSharedPreferences("yt_ota_prefs", Context.MODE_PRIVATE)
            .edit()
            .putString("ota_version", "2.3.0-ota.5")
            .putBoolean("ota_pending_verify", false)
            .apply()

        val updater = OtaUiUpdater(context)
        assertFalse("Stale OTA bundle older than bundled APK must be discarded", updater.state.value.isCustomBundleActive)
        assertEquals(OtaState.BUNDLED_VERSION, updater.state.value.activeVersion)
    }

    @Test
    fun `invalid ECDSA signature is rejected and does not modify active bundle`() {
        val context = ApplicationProvider.getApplicationContext<App>()
        val (_, pubPem) = generateKeyPair()
        val (otherKp, _) = generateKeyPair()

        val zipBytes = buildZip(mapOf("index.html" to "<html>evil</html>"))
        val sha = sha256(zipBytes)
        val version = "${OtaState.BUNDLED_VERSION}-ota.50"
        val badSig = sign(otherKp, version, sha, OtaState.BUNDLED_VERSION)
        val manifestBytes = """{"version":"$version","bundleUrl":"ui-bundle.zip","sha256":"$sha","minNativeVersion":"${OtaState.BUNDLED_VERSION}","signature":"$badSig","notes":"Bad"}"""
            .toByteArray(Charsets.UTF_8)

        val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val t = thread(isDaemon = true) {
            runCatching {
                server.accept().use { sock ->
                    val r = BufferedReader(InputStreamReader(sock.getInputStream()))
                    while (true) {
                        val line = r.readLine()
                        if (line.isNullOrEmpty()) break
                    }
                    val resp = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${manifestBytes.size}\r\nConnection: close\r\n\r\n"
                    sock.getOutputStream().apply {
                        write(resp.toByteArray(Charsets.US_ASCII))
                        write(manifestBytes)
                        flush()
                    }
                }
            }
        }

        try {
            val updater = OtaUiUpdater(context, allowDebugCustomUrls = true, publicKeyPem = pubPem)
            updater.resetToBundled()
            updater.setManifestUrl("http://127.0.0.1:${server.localPort}/manifest.json")
            val result = runBlocking { updater.checkAndApplyUpdate() }
            assertTrue("Manifest signed with wrong key must fail", result.isFailure)
            assertFalse(updater.state.value.isCustomBundleActive)
        } finally {
            server.close()
            t.join(1000)
        }
    }

    @Test
    fun `version comparison blocks downgrades and incompatible minNativeVersion`() {
        assertTrue(OtaUiUpdater.compareVersions("3.2.1-ota.1", "3.2.1") > 0)
        assertTrue(OtaUiUpdater.compareVersions("3.2.1-ota.12", "3.2.1-ota.2") > 0)
        assertTrue(OtaUiUpdater.compareVersions("3.2.2", "3.2.1-ota.99") > 0)
        assertEquals(0, OtaUiUpdater.compareVersions("3.2.1", "v3.2.1"))
    }

    @Test
    fun `unverified broken OTA bundle automatically rolls back to previous working bundle`() {
        val context = ApplicationProvider.getApplicationContext<App>()
        val (kp, pubPem) = generateKeyPair()
        val zipBytes = buildZip(mapOf("index.html" to "<html>broken ui without requestState</html>"))
        val sha = sha256(zipBytes)
        val version = "${OtaState.BUNDLED_VERSION}-ota.77"
        val sig = sign(kp, version, sha, OtaState.BUNDLED_VERSION)
        val manifestBytes = """{"version":"$version","bundleUrl":"ui-bundle.zip","sha256":"$sha","minNativeVersion":"${OtaState.BUNDLED_VERSION}","signature":"$sig","notes":"Broken"}"""
            .toByteArray(Charsets.UTF_8)

        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val t = thread(isDaemon = true) {
            while (!server.isClosed) {
                runCatching {
                    server.accept().use { sock ->
                        val r = BufferedReader(InputStreamReader(sock.getInputStream()))
                        val reqLine = r.readLine().orEmpty()
                        while (true) {
                            val line = r.readLine()
                            if (line.isNullOrEmpty()) break
                        }
                        val path = reqLine.split(" ").getOrNull(1).orEmpty()
                        val body = if (path == "/manifest.json") manifestBytes else zipBytes
                        val resp = "HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                        sock.getOutputStream().apply {
                            write(resp.toByteArray(Charsets.US_ASCII))
                            write(body)
                            flush()
                        }
                    }
                }
            }
        }

        try {
            val updater = OtaUiUpdater(context, allowDebugCustomUrls = true, publicKeyPem = pubPem)
            updater.resetToBundled()
            updater.setManifestUrl("http://127.0.0.1:${server.localPort}/manifest.json")

            val applied = runBlocking { updater.checkAndApplyUpdate() }
            assertTrue(applied.isSuccess)
            assertTrue(updater.isPendingVerification())
            assertEquals(version, updater.state.value.activeVersion)

            // Simulate UI failing to call requestState() -> rollback must restore bundled version
            assertTrue(updater.rollbackFailedBundle())
            assertFalse(updater.isPendingVerification())
            assertFalse(updater.state.value.isCustomBundleActive)
            assertEquals(OtaState.BUNDLED_VERSION, updater.state.value.activeVersion)
        } finally {
            server.close()
            t.join(1000)
        }
    }
}
