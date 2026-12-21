import XCTest
import CryptoKit
@testable import OneZeroNineHz

final class OneZeroNineHzTests: XCTestCase {
    func testFormatDurationSec() {
        XCTAssertEqual(formatDurationSec(0), "0:00")
        XCTAssertEqual(formatDurationSec(65), "1:05")
        XCTAssertEqual(formatDurationSec(3661), "1:01:01")
    }

    func testExtractVideoId() {
        let client = YouTubeClient.shared
        XCTAssertEqual(client.extractVideoId(from: "https://www.youtube.com/watch?v=dQw4w9WgXcQ"), "dQw4w9WgXcQ")
        XCTAssertEqual(client.extractVideoId(from: "https://youtu.be/dQw4w9WgXcQ?t=10"), "dQw4w9WgXcQ")
        XCTAssertEqual(client.extractVideoId(from: "https://youtube.com/shorts/abc123XYZ"), "abc123XYZ")
        XCTAssertNil(client.extractVideoId(from: "not a url"))
    }

    func testExtractPlaylistId() {
        let client = YouTubeClient.shared
        XCTAssertEqual(
            client.extractPlaylistId(from: "https://www.youtube.com/playlist?list=PL1234567890"),
            "PL1234567890"
        )
        XCTAssertNil(client.extractPlaylistId(from: "https://www.youtube.com/watch?v=dQw4w9WgXcQ"))
    }

    func testLibraryStoreRoundTrip() throws {
        var original = LibraryStoreData()
        original.playlists = [
            PlaylistItem(
                id: "pl1",
                title: "Test Playlist",
                uploader: "109 Hz",
                sourceUrl: "https://youtube.com/playlist?list=pl1",
                thumbnailUrl: nil,
                createdAt: 1_700_000_000_000
            )
        ]
        let encoded = try JSONEncoder().encode(original)
        let decoded = try JSONDecoder().decode(LibraryStoreData.self, from: encoded)
        XCTAssertEqual(decoded.schemaVersion, LibraryStoreData.currentSchemaVersion)
        XCTAssertEqual(decoded.playlists.count, 1)
        XCTAssertEqual(decoded.playlists.first?.id, "pl1")
        XCTAssertEqual(decoded.playlists.first?.title, "Test Playlist")
    }

    func testLibraryStoreDecodesLegacyJsonWithoutSchemaVersion() throws {
        let legacyJson = """
        {
          "playlists": [],
          "tracks": [
            {
              "id": "p1_v1",
              "playlistId": "p1",
              "videoId": "v1",
              "title": "Legacy Song"
            }
          ]
        }
        """
        let decoded = try JSONDecoder().decode(LibraryStoreData.self, from: Data(legacyJson.utf8))
        XCTAssertEqual(decoded.schemaVersion, LibraryStoreData.currentSchemaVersion)
        XCTAssertEqual(decoded.tracks.count, 1)
        XCTAssertEqual(decoded.tracks[0].title, "Legacy Song")
        XCTAssertEqual(decoded.tracks[0].cacheState, .NOT_CACHED)
    }

    @MainActor
    func testCorruptLibraryStoreIsBackedUpBeforeOverwrite() throws {
        let fm = FileManager.default
        let root = fm.temporaryDirectory.appendingPathComponent("109hz_corrupt_\(UUID().uuidString)", isDirectory: true)
        let audioDir = root.appendingPathComponent("audio", isDirectory: true)
        let thumbDir = root.appendingPathComponent("thumbs", isDirectory: true)
        try fm.createDirectory(at: audioDir, withIntermediateDirectories: true)
        try fm.createDirectory(at: thumbDir, withIntermediateDirectories: true)
        defer { try? fm.removeItem(at: root) }

        let libraryFile = root.appendingPathComponent("library.json")
        try "{ broken json !!!".write(to: libraryFile, atomically: true, encoding: .utf8)

        let manager = LibraryManager(libraryFileURL: libraryFile, audioDirURL: audioDir, thumbDirURL: thumbDir)
        XCTAssertNotNil(manager.lastCorruptBackupURL)
        if let backup = manager.lastCorruptBackupURL {
            XCTAssertTrue(fm.fileExists(atPath: backup.path))
            let content = try String(contentsOf: backup, encoding: .utf8)
            XCTAssertEqual(content, "{ broken json !!!")
        }
    }

    @MainActor
    func testRemoveTrackCachePreservesSharedFilesAndCleansOrphans() throws {
        let fm = FileManager.default
        let root = fm.temporaryDirectory.appendingPathComponent("109hz_ref_\(UUID().uuidString)", isDirectory: true)
        let audioDir = root.appendingPathComponent("audio", isDirectory: true)
        let thumbDir = root.appendingPathComponent("thumbs", isDirectory: true)
        try fm.createDirectory(at: audioDir, withIntermediateDirectories: true)
        try fm.createDirectory(at: thumbDir, withIntermediateDirectories: true)
        defer { try? fm.removeItem(at: root) }

        let sharedAudio = audioDir.appendingPathComponent("v1.m4a")
        let sharedThumb = thumbDir.appendingPathComponent("v1.jpg")
        let orphanAudio = audioDir.appendingPathComponent("orphan.m4a")
        try Data(repeating: 1, count: 2048).write(to: sharedAudio)
        try Data(repeating: 2, count: 512).write(to: sharedThumb)
        try Data(repeating: 3, count: 2048).write(to: orphanAudio)

        var seed = LibraryStoreData()
        seed.playlists = [
            PlaylistItem(id: "p1", title: "P1", uploader: "U", sourceUrl: "", thumbnailUrl: nil, createdAt: 1),
            PlaylistItem(id: "p2", title: "P2", uploader: "U", sourceUrl: "", thumbnailUrl: nil, createdAt: 2)
        ]
        seed.tracks = [
            TrackItem(id: "p1_v1", playlistId: "p1", videoId: "v1", title: "S1", artist: "A", localThumbFile: "v1.jpg", localAudioFile: "v1.m4a", cacheProgress: 100, cacheState: .CACHED),
            TrackItem(id: "p2_v1", playlistId: "p2", videoId: "v1", title: "S1", artist: "A", localThumbFile: "v1.jpg", localAudioFile: "v1.m4a", cacheProgress: 100, cacheState: .CACHED)
        ]
        let libraryFile = root.appendingPathComponent("library.json")
        try JSONEncoder().encode(seed).write(to: libraryFile)

        let manager = LibraryManager(libraryFileURL: libraryFile, audioDirURL: audioDir, thumbDirURL: thumbDir)
        manager.removeTrackCache("p1_v1")

        // Shared files must stay because p2_v1 still references them; orphan must be cleaned
        XCTAssertTrue(fm.fileExists(atPath: sharedAudio.path))
        XCTAssertTrue(fm.fileExists(atPath: sharedThumb.path))
        XCTAssertFalse(fm.fileExists(atPath: orphanAudio.path))

        // Deleting p2 removes the last reference -> both audio and thumb must be removed
        manager.deletePlaylist("p2")
        XCTAssertFalse(fm.fileExists(atPath: sharedAudio.path))
        XCTAssertFalse(fm.fileExists(atPath: sharedThumb.path))
    }

    func testOtaRelativeUrlResolutionAndLanSpoofRejection() throws {
        XCTAssertEqual(
            OtaUpdater.normalizeInputUrl("https://congdjnhh.github.io/109-hz/"),
            "https://congdjnhh.github.io/109-hz/manifest.json"
        )
        XCTAssertFalse(OtaUpdater.isValidOtaUrl("http://10.evil.com/manifest.json", allowDebugHttp: true))
        XCTAssertFalse(OtaUpdater.isValidOtaUrl("http://192.168.evil.com/manifest.json", allowDebugHttp: true))
        XCTAssertFalse(OtaUpdater.isValidOtaUrl("http://192.168.1.5/manifest.json", allowDebugHttp: false))
        XCTAssertTrue(OtaUpdater.isValidOtaUrl("http://192.168.1.5:8088/manifest.json", allowDebugHttp: true))

        let sha = String(repeating: "a", count: 64)
        let json = """
        {"version":"3.2.1-ota.10","bundleUrl":"ui-bundle.zip","sha256":"\(sha)","minNativeVersion":"3.2.1","signature":"sig","notes":"ok"}
        """
        let manifestUrl = URL(string: "https://congdjnhh.github.io/109-hz/manifest.json")!
        let parsed = try OtaUpdater.parseManifest(data: Data(json.utf8), manifestUrl: manifestUrl)
        XCTAssertEqual(parsed.bundleUrl.absoluteString, "https://congdjnhh.github.io/109-hz/ui-bundle.zip")
    }

    func testOtaEcdsaSignatureAndVersionUpgradeAndRollback() throws {
        let priv = P256.Signing.PrivateKey()
        let pubPem = priv.publicKey.pemRepresentation
        let sha = String(repeating: "b", count: 64)
        let payload = OtaUpdater.signingPayload(version: "3.2.1-ota.5", sha256: sha, minNativeVersion: "3.2.1")
        let sig = try priv.signature(for: payload).derRepresentation.base64EncodedString()

        let validManifest = OtaManifestData(
            version: "3.2.1-ota.5",
            bundleUrl: URL(string: "https://congdjnhh.github.io/109-hz/ui-bundle.zip")!,
            sha256: sha,
            minNativeVersion: "3.2.1",
            signature: sig,
            notes: ""
        )
        XCTAssertTrue(OtaUpdater.verifyManifestSignature(manifest: validManifest, publicKeyPem: pubPem))

        let tamperedManifest = OtaManifestData(
            version: "3.2.1-ota.6",
            bundleUrl: validManifest.bundleUrl,
            sha256: sha,
            minNativeVersion: "3.2.1",
            signature: sig,
            notes: ""
        )
        XCTAssertFalse(OtaUpdater.verifyManifestSignature(manifest: tamperedManifest, publicKeyPem: pubPem))

        // Older OTA bundle discarded when IPA bundled version is newer
        let fm = FileManager.default
        let root = fm.temporaryDirectory.appendingPathComponent("109hz_ota_\(UUID().uuidString)", isDirectory: true)
        let otaDir = root.appendingPathComponent("ota_ui", isDirectory: true)
        try fm.createDirectory(at: otaDir, withIntermediateDirectories: true)
        defer { try? fm.removeItem(at: root) }

        try "<html>old</html>".write(to: otaDir.appendingPathComponent("index.html"), atomically: true, encoding: .utf8)
        try "3.0.0-ota.1".write(to: otaDir.appendingPathComponent("ota-version.txt"), atomically: true, encoding: .utf8)
        let updater = OtaUpdater(otaDir: otaDir, bundledVersion: "3.2.1", allowDebugCustomUrls: false, publicKeyPem: pubPem)
        XCTAssertFalse(updater.isCustomBundleActive)
        XCTAssertEqual(updater.activeVersion, "3.2.1")
    }

    func testYouTubeContinuationTokenExtractionAndMultiPageCollection() {
        let client = YouTubeClient.shared
        let page1: [String: Any] = [
            "contents": [
                [
                    "playlistVideoRenderer": [
                        "videoId": "vid_001",
                        "title": ["simpleText": "Track 1"],
                        "shortBylineText": ["simpleText": "Artist A"],
                        "lengthSeconds": "180"
                    ]
                ],
                [
                    "continuationItemRenderer": [
                        "continuationEndpoint": [
                            "continuationCommand": ["token": "NEXT_PAGE_TOKEN_123"]
                        ]
                    ]
                ]
            ]
        ]
        var found: [(videoId: String, title: String, artist: String, durationSec: Int, thumbnailUrl: String?)] = []
        var seen = Set<String>()
        client.collectPlaylistVideos(from: page1, into: &found, seen: &seen)
        XCTAssertEqual(found.count, 1)
        XCTAssertEqual(client.extractContinuationToken(from: page1), "NEXT_PAGE_TOKEN_123")
    }

    func testAudioPlayerPersistsRepeatSpeedAndRestoresQueueOnShuffleOff() {
        UserDefaults.standard.removeObject(forKey: "109hz_repeat_mode")
        UserDefaults.standard.removeObject(forKey: "109hz_playback_speed")

        let engine = AudioPlayerEngine()
        engine.cycleRepeatMode() // OFF -> ALL
        engine.setPlaybackSpeed(1.5)

        let restored = AudioPlayerEngine()
        XCTAssertEqual(restored.repeatMode, .ALL)
        XCTAssertEqual(restored.speed, 1.5, accuracy: 0.01)

        let tracks = (1...5).map { i in
            TrackItem(id: "t\(i)", playlistId: "p1", videoId: "v\(i)", title: "Song \(i)", artist: "Artist \(i)")
        }
        restored.setQueueAndPlay(tracks: tracks, startIndex: 0, shuffle: false)
        restored.toggleSmartShuffle() // ON
        XCTAssertTrue(restored.smartShuffle)
        restored.toggleSmartShuffle() // OFF -> restores original order
        XCTAssertFalse(restored.smartShuffle)
        XCTAssertEqual(restored.queue.map(\.id), tracks.map(\.id))
    }

    func testExcludeFromBackupFlagApplied() throws {
        let fm = FileManager.default
        let tmpFile = fm.temporaryDirectory.appendingPathComponent("109hz_nobackup_\(UUID().uuidString).m4a")
        try Data(repeating: 1, count: 1024).write(to: tmpFile)
        defer { try? fm.removeItem(at: tmpFile) }

        AppPaths.excludeFromBackup(tmpFile)
        let values = try tmpFile.resourceValues(forKeys: [.isExcludedFromBackupKey])
        XCTAssertEqual(values.isExcludedFromBackup, true)
    }

    @MainActor
    func testMoveTrackInPlaylistReordersPersistedTracks() throws {
        let fm = FileManager.default
        let root = fm.temporaryDirectory.appendingPathComponent("109hz_reorder_\(UUID().uuidString)", isDirectory: true)
        let audioDir = root.appendingPathComponent("audio", isDirectory: true)
        let thumbDir = root.appendingPathComponent("thumbs", isDirectory: true)
        try fm.createDirectory(at: audioDir, withIntermediateDirectories: true)
        try fm.createDirectory(at: thumbDir, withIntermediateDirectories: true)
        defer { try? fm.removeItem(at: root) }

        var seed = LibraryStoreData()
        seed.playlists = [PlaylistItem(id: "p1", title: "P1", uploader: "U", sourceUrl: "", thumbnailUrl: nil, createdAt: 1)]
        seed.tracks = [
            TrackItem(id: "t1", playlistId: "p1", videoId: "v1", title: "S1", artist: "A"),
            TrackItem(id: "t2", playlistId: "p1", videoId: "v2", title: "S2", artist: "B"),
            TrackItem(id: "t3", playlistId: "p1", videoId: "v3", title: "S3", artist: "C")
        ]
        let libraryFile = root.appendingPathComponent("library.json")
        try JSONEncoder().encode(seed).write(to: libraryFile)

        let manager = LibraryManager(libraryFileURL: libraryFile, audioDirURL: audioDir, thumbDirURL: thumbDir)
        manager.moveTrackInPlaylist("p1", fromIndex: 2, toIndex: 0)
        XCTAssertEqual(manager.store.tracks.map(\.id), ["t3", "t1", "t2"])
    }
}
