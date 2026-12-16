import Foundation

enum CacheState: String, Codable {
    case NOT_CACHED
    case QUEUED
    case DOWNLOADING
    case CACHED
    case FAILED
}

enum AudioQualityPref: String, Codable {
    case ORIGINAL
    case BALANCED
    case DATA_SAVER
}

struct LyricsResult {
    let syncedLyrics: String?
    let plainLyrics: String?
}

struct PlaylistItem: Codable, Identifiable {
    let id: String
    var title: String
    var uploader: String
    var sourceUrl: String
    var thumbnailUrl: String?
    var createdAt: Int64
}

struct TrackItem: Codable, Identifiable {
    let id: String
    let playlistId: String
    let videoId: String
    var title: String
    var artist: String
    var durationSec: Int
    var thumbnailUrl: String?
    var localThumbFile: String?
    var localAudioFile: String?
    var codecInfo: String
    var bitrateKbps: Int
    var fileSizeBytes: Int64
    var cacheProgress: Int
    var cacheState: CacheState
    var isFavorite: Bool
    var lastPlayedAt: Int64
    var playCount: Int
    var errorMessage: String?

    init(
        id: String,
        playlistId: String,
        videoId: String,
        title: String,
        artist: String,
        durationSec: Int = 0,
        thumbnailUrl: String? = nil,
        localThumbFile: String? = nil,
        localAudioFile: String? = nil,
        codecInfo: String = "",
        bitrateKbps: Int = 0,
        fileSizeBytes: Int64 = 0,
        cacheProgress: Int = 0,
        cacheState: CacheState = .NOT_CACHED,
        isFavorite: Bool = false,
        lastPlayedAt: Int64 = 0,
        playCount: Int = 0,
        errorMessage: String? = nil
    ) {
        self.id = id
        self.playlistId = playlistId
        self.videoId = videoId
        self.title = title
        self.artist = artist
        self.durationSec = durationSec
        self.thumbnailUrl = thumbnailUrl
        self.localThumbFile = localThumbFile
        self.localAudioFile = localAudioFile
        self.codecInfo = codecInfo
        self.bitrateKbps = bitrateKbps
        self.fileSizeBytes = fileSizeBytes
        self.cacheProgress = cacheProgress
        self.cacheState = cacheState
        self.isFavorite = isFavorite
        self.lastPlayedAt = lastPlayedAt
        self.playCount = playCount
        self.errorMessage = errorMessage
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        id = try c.decode(String.self, forKey: .id)
        playlistId = try c.decode(String.self, forKey: .playlistId)
        videoId = try c.decode(String.self, forKey: .videoId)
        title = try c.decodeIfPresent(String.self, forKey: .title) ?? "Bài hát"
        artist = try c.decodeIfPresent(String.self, forKey: .artist) ?? ""
        durationSec = try c.decodeIfPresent(Int.self, forKey: .durationSec) ?? 0
        thumbnailUrl = try c.decodeIfPresent(String.self, forKey: .thumbnailUrl)
        localThumbFile = try c.decodeIfPresent(String.self, forKey: .localThumbFile)
        localAudioFile = try c.decodeIfPresent(String.self, forKey: .localAudioFile)
        codecInfo = try c.decodeIfPresent(String.self, forKey: .codecInfo) ?? ""
        bitrateKbps = try c.decodeIfPresent(Int.self, forKey: .bitrateKbps) ?? 0
        fileSizeBytes = try c.decodeIfPresent(Int64.self, forKey: .fileSizeBytes) ?? 0
        cacheProgress = try c.decodeIfPresent(Int.self, forKey: .cacheProgress) ?? 0
        cacheState = try c.decodeIfPresent(CacheState.self, forKey: .cacheState) ?? .NOT_CACHED
        isFavorite = try c.decodeIfPresent(Bool.self, forKey: .isFavorite) ?? false
        lastPlayedAt = try c.decodeIfPresent(Int64.self, forKey: .lastPlayedAt) ?? 0
        playCount = try c.decodeIfPresent(Int.self, forKey: .playCount) ?? 0
        errorMessage = try c.decodeIfPresent(String.self, forKey: .errorMessage)
    }
}

struct LibraryStoreData: Codable {
    static let currentSchemaVersion = 1

    var schemaVersion: Int = LibraryStoreData.currentSchemaVersion
    var playlists: [PlaylistItem] = []
    var tracks: [TrackItem] = []
    var audioQuality: AudioQualityPref = .ORIGINAL
    var otaManifestUrl: String = "https://congdjnhh.github.io/109-hz/manifest.json"

    init(
        schemaVersion: Int = LibraryStoreData.currentSchemaVersion,
        playlists: [PlaylistItem] = [],
        tracks: [TrackItem] = [],
        audioQuality: AudioQualityPref = .ORIGINAL,
        otaManifestUrl: String = "https://congdjnhh.github.io/109-hz/manifest.json"
    ) {
        self.schemaVersion = schemaVersion
        self.playlists = playlists
        self.tracks = tracks
        self.audioQuality = audioQuality
        self.otaManifestUrl = otaManifestUrl
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        schemaVersion = try c.decodeIfPresent(Int.self, forKey: .schemaVersion) ?? LibraryStoreData.currentSchemaVersion
        playlists = try c.decodeIfPresent([PlaylistItem].self, forKey: .playlists) ?? []
        tracks = try c.decodeIfPresent([TrackItem].self, forKey: .tracks) ?? []
        audioQuality = try c.decodeIfPresent(AudioQualityPref.self, forKey: .audioQuality) ?? .ORIGINAL
        otaManifestUrl = try c.decodeIfPresent(String.self, forKey: .otaManifestUrl)
            ?? "https://congdjnhh.github.io/109-hz/manifest.json"
    }
}

struct SyncStatus {
    var isRunning: Bool = false
    var isPaused: Bool = false
    var playlistId: String? = nil
    var completedCount: Int = 0
    var totalCount: Int = 0
    var currentTitle: String = ""
}

struct DspBand {
    let index: Int
    let freqHz: Int
    var levelMb: Int
    let minMb: Int
    let maxMb: Int
}

struct DspState {
    var enabled: Bool = false
    var presetId: String = "flat"
    var bassStrength: Int = 0
    var loudnessGainMb: Int = 0
    var bands: [DspBand] = [
        DspBand(index: 0, freqHz: 60, levelMb: 0, minMb: -1500, maxMb: 1500),
        DspBand(index: 1, freqHz: 230, levelMb: 0, minMb: -1500, maxMb: 1500),
        DspBand(index: 2, freqHz: 910, levelMb: 0, minMb: -1500, maxMb: 1500),
        DspBand(index: 3, freqHz: 3600, levelMb: 0, minMb: -1500, maxMb: 1500),
        DspBand(index: 4, freqHz: 14000, levelMb: 0, minMb: -1500, maxMb: 1500)
    ]
}

struct OtaState {
    var manifestUrl: String = "https://congdjnhh.github.io/109-hz/manifest.json"
    var activeVersion: String = "3.2.1"
    var availableVersion: String? = nil
    var availableNotes: String = ""
    var isCustomBundleActive: Bool = false
    var isChecking: Bool = false
    var lastStatus: String = "Sẵn sàng kiểm tra OTA"
}

enum AppPaths {
    static func excludeFromBackup(_ url: URL) {
        var mutable = url
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try? mutable.setResourceValues(values)
    }

    static var appSupportDir: URL {
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first!
        let dir = base.appendingPathComponent("109Hz", isDirectory: true)
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        return dir
    }

    static var audioCacheDir: URL {
        let dir = appSupportDir.appendingPathComponent("audio", isDirectory: true)
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        excludeFromBackup(dir)
        return dir
    }

    static var thumbCacheDir: URL {
        let dir = appSupportDir.appendingPathComponent("thumbs", isDirectory: true)
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        excludeFromBackup(dir)
        return dir
    }

    static var otaUiDir: URL {
        let dir = appSupportDir.appendingPathComponent("ota_ui", isDirectory: true)
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        return dir
    }

    static var libraryFile: URL {
        appSupportDir.appendingPathComponent("library.json")
    }
}

func formatDurationSec(_ sec: Int) -> String {
    guard sec > 0 else { return "0:00" }
    let h = sec / 3600
    let m = (sec % 3600) / 60
    let s = sec % 60
    if h > 0 {
        return String(format: "%d:%02d:%02d", h, m, s)
    }
    return String(format: "%d:%02d", m, s)
}
