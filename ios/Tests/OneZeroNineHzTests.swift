import XCTest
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
}
