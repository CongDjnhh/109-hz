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
        XCTAssertEqual(decoded.playlists.count, 1)
        XCTAssertEqual(decoded.playlists.first?.id, "pl1")
        XCTAssertEqual(decoded.playlists.first?.title, "Test Playlist")
    }
}
