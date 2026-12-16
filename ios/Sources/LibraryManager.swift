import Foundation

final class BackgroundAudioDownloader: NSObject, URLSessionDownloadDelegate {
    static let shared = BackgroundAudioDownloader()

    private let lock = NSLock()
    private var continuations: [Int: CheckedContinuation<URL, Error>] = [:]
    private lazy var session: URLSession = {
        let cfg = URLSessionConfiguration.background(withIdentifier: "com.ytaudio.offline.ios.bgdownload")
        cfg.isDiscretionary = false
        cfg.sessionSendsLaunchEvents = true
        cfg.timeoutIntervalForResource = 300
        return URLSession(configuration: cfg, delegate: self, delegateQueue: nil)
    }()

    func download(from url: URL) async throws -> URL {
        try await withCheckedThrowingContinuation { continuation in
            var req = URLRequest(url: url)
            req.timeoutInterval = 120
            let task = session.downloadTask(with: req)
            lock.lock()
            continuations[task.taskIdentifier] = continuation
            lock.unlock()
            task.resume()
        }
    }

    func urlSession(_ session: URLSession, downloadTask: URLSessionDownloadTask, didFinishDownloadingTo location: URL) {
        lock.lock()
        let continuation = continuations.removeValue(forKey: downloadTask.taskIdentifier)
        lock.unlock()
        guard let continuation else { return }

        if let http = downloadTask.response as? HTTPURLResponse, !(200...299).contains(http.statusCode) {
            continuation.resume(throwing: YouTubeError.networkError("Tải file thất bại (HTTP \(http.statusCode))"))
            return
        }

        // Background download temp files are deleted as soon as this delegate returns,
        // so copy/move to a staging file before resuming the async caller.
        let staged = FileManager.default.temporaryDirectory
            .appendingPathComponent("bgdl_\(UUID().uuidString).m4a")
        do {
            try? FileManager.default.removeItem(at: staged)
            try FileManager.default.moveItem(at: location, to: staged)
            continuation.resume(returning: staged)
        } catch {
            continuation.resume(throwing: error)
        }
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        guard let error else { return }
        lock.lock()
        let continuation = continuations.removeValue(forKey: task.taskIdentifier)
        lock.unlock()
        continuation?.resume(throwing: error)
    }
}

@MainActor
final class LibraryManager {
    var onStateChanged: (() -> Void)?
    var onPlaybackChanged: (() -> Void)?
    var onReloadWebView: (() -> Void)?

    let player = AudioPlayerEngine()
    let ota = OtaUpdater()

    private(set) var store: LibraryStoreData = LibraryStoreData()
    private(set) var activePlaylistId: String? = nil
    private(set) var isImporting: Bool = false
    private(set) var toast: String? = nil
    private(set) var sync = SyncStatus()
    private(set) var dsp = DspState()
    private(set) var otaState = OtaState()
    private(set) var searchResults: [YouTubeSearchResult] = []
    private(set) var isSearching = false
    private(set) var lyricsLoading = false
    private(set) var lyricsTrackId: String? = nil
    private(set) var activeLyrics: LyricsResult? = nil

    private let libraryFileURL: URL
    private let audioDirURL: URL
    private let thumbDirURL: URL
    private(set) var lastCorruptBackupURL: URL? = nil
    private var cachedTotalCacheBytes: Int64? = nil

    private var syncTask: Task<Void, Never>? = nil
    private var searchTask: Task<Void, Never>? = nil
    private var lyricsTask: Task<Void, Never>? = nil
    private var saveDebounceTask: Task<Void, Never>? = nil

    init(
        libraryFileURL: URL = AppPaths.libraryFile,
        audioDirURL: URL = AppPaths.audioCacheDir,
        thumbDirURL: URL = AppPaths.thumbCacheDir
    ) {
        self.libraryFileURL = libraryFileURL
        self.audioDirURL = audioDirURL
        self.thumbDirURL = thumbDirURL
        loadStore()
        otaState.manifestUrl = store.otaManifestUrl
        otaState.activeVersion = ota.activeVersion
        otaState.isCustomBundleActive = ota.isCustomBundleActive
        activePlaylistId = store.playlists.first?.id
        player.setQuality(store.audioQuality)

        player.onStateChanged = { [weak self] in
            self?.onStateChanged?()
        }
        player.onPlaybackTick = { [weak self] in
            self?.onPlaybackChanged?()
        }
        player.onTrackPlayed = { [weak self] trackId in
            self?.recordTrackPlayed(trackId: trackId)
        }
        player.onToast = { [weak self] msg in
            self?.setToast(msg)
        }
    }

    private func loadStore() {
        let fm = FileManager.default
        guard fm.fileExists(atPath: libraryFileURL.path) else {
            return
        }
        do {
            let data = try Data(contentsOf: libraryFileURL)
            let decoded = try JSONDecoder().decode(LibraryStoreData.self, from: data)
            store = decoded
            store.schemaVersion = LibraryStoreData.currentSchemaVersion
        } catch {
            print("[109Hz] Failed to load library store: \(error)")
            backupCorruptLibraryFile()
            toast = "Thư viện cũ bị lỗi định dạng và đã được sao lưu an toàn."
        }
    }

    private func backupCorruptLibraryFile() {
        let fm = FileManager.default
        let ts = Int64(Date().timeIntervalSince1970)
        let dir = libraryFileURL.deletingLastPathComponent()
        let backupURL = dir.appendingPathComponent("library.corrupt.\(ts).json")
        do {
            if fm.fileExists(atPath: backupURL.path) {
                try fm.removeItem(at: backupURL)
            }
            try fm.copyItem(at: libraryFileURL, to: backupURL)
            lastCorruptBackupURL = backupURL
        } catch {
            print("[109Hz] Failed to back up corrupt library store: \(error)")
        }
    }

    private func saveStore() {
        saveDebounceTask?.cancel()
        saveDebounceTask = nil
        do {
            store.schemaVersion = LibraryStoreData.currentSchemaVersion
            let data = try JSONEncoder().encode(store)
            try data.write(to: libraryFileURL, options: .atomic)
        } catch {
            print("[109Hz] Failed to save library store: \(error)")
        }
    }

    private func scheduleSaveStore() {
        saveDebounceTask?.cancel()
        saveDebounceTask = Task { [weak self] in
            try? await Task.sleep(nanoseconds: 500_000_000)
            guard !Task.isCancelled else { return }
            self?.saveStore()
        }
    }

    func setToast(_ msg: String?) {
        toast = msg
        onStateChanged?()
    }

    func searchOnline(_ rawQuery: String) {
        let query = rawQuery.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !query.isEmpty else { searchResults = []; onStateChanged?(); return }
        searchTask?.cancel()
        isSearching = true
        onStateChanged?()
        searchTask = Task { [weak self] in
            guard let self else { return }
            do {
                let results = try await YouTubeClient.shared.searchVideos(query: query)
                await MainActor.run {
                    guard !Task.isCancelled else { return }
                    self.searchResults = results
                    self.isSearching = false
                    self.searchTask = nil
                    if results.isEmpty { self.setToast("Không tìm thấy bài hát phù hợp.") }
                    self.onStateChanged?()
                }
            } catch {
                await MainActor.run {
                    guard !Task.isCancelled else { return }
                    self.searchResults = []
                    self.isSearching = false
                    self.searchTask = nil
                    self.setToast("Lỗi tìm kiếm: \(error.localizedDescription)")
                    self.onStateChanged?()
                }
            }
        }
    }

    func clearSearchResults() {
        searchTask?.cancel()
        searchTask = nil
        searchResults = []
        isSearching = false
        onStateChanged?()
    }

    func playOnlineSearchResult(videoId: String, title: String, artist: String, durationSec: Int, thumbnailUrl: String?) {
        let track = makeTrack(
            id: "online_\(videoId)", playlistId: "single_tracks", videoId: videoId,
            title: title, artist: artist, durationSec: durationSec, thumbnailUrl: thumbnailUrl
        )
        player.setQueueAndPlay(tracks: [track], startIndex: 0, shuffle: false)
    }

    func saveOnlineTrack(videoId: String, title: String, artist: String, durationSec: Int, thumbnailUrl: String?, targetPlaylistId: String?, downloadNow: Bool) {
        let playlistId: String
        if let target = targetPlaylistId, store.playlists.contains(where: { $0.id == target }) {
            playlistId = target
        } else {
            playlistId = "single_tracks"
            if !store.playlists.contains(where: { $0.id == playlistId }) {
                store.playlists.insert(PlaylistItem(
                    id: playlistId, title: "Nhạc lẻ đã lưu", uploader: "109 Hz",
                    sourceUrl: "", thumbnailUrl: thumbnailUrl,
                    createdAt: Int64(Date().timeIntervalSince1970 * 1000)
                ), at: 0)
            }
        }
        let id = "\(playlistId)_\(videoId)"
        if !store.tracks.contains(where: { $0.id == id }) {
            store.tracks.append(makeTrack(
                id: id, playlistId: playlistId, videoId: videoId, title: title,
                artist: artist, durationSec: durationSec, thumbnailUrl: thumbnailUrl
            ))
        }
        activePlaylistId = playlistId
        saveStore()
        onStateChanged?()
        if downloadNow {
            setToast("Đã lưu \"\(title)\" — đang tải để nghe offline.")
            syncPlaylist(playlistId: playlistId)
        } else {
            setToast("Đã thêm bài vào playlist.")
        }
    }

    func toggleFavoriteOnline(videoId: String, title: String, artist: String, durationSec: Int, thumbnailUrl: String?) {
        var matching = store.tracks.indices.filter { store.tracks[$0].videoId == videoId }
        if matching.isEmpty {
            let id = "single_tracks_\(videoId)"
            if !store.playlists.contains(where: { $0.id == "single_tracks" }) {
                store.playlists.insert(PlaylistItem(
                    id: "single_tracks", title: "Nhạc lẻ đã lưu", uploader: "109 Hz",
                    sourceUrl: "", thumbnailUrl: thumbnailUrl,
                    createdAt: Int64(Date().timeIntervalSince1970 * 1000)
                ), at: 0)
            }
            store.tracks.append(makeTrack(
                id: id, playlistId: "single_tracks", videoId: videoId, title: title,
                artist: artist, durationSec: durationSec, thumbnailUrl: thumbnailUrl
            ))
            matching = [store.tracks.count - 1]
        }
        let favorite = !matching.contains(where: { store.tracks[$0].isFavorite })
        for index in store.tracks.indices where store.tracks[index].videoId == videoId {
            store.tracks[index].isFavorite = favorite
        }
        saveStore()
        setToast(favorite ? "Đã thêm vào Yêu thích." : "Đã bỏ khỏi Yêu thích.")
    }

    func fetchLyrics(trackId: String) {
        guard let track = store.tracks.first(where: { $0.id == trackId }) ?? player.currentTrack else { return }
        lyricsTask?.cancel()
        lyricsLoading = true
        lyricsTrackId = trackId
        activeLyrics = nil
        onStateChanged?()
        lyricsTask = Task { [weak self] in
            guard let self else { return }
            var components = URLComponents(string: "https://lrclib.net/api/get")!
            components.queryItems = [
                URLQueryItem(name: "track_name", value: track.title),
                URLQueryItem(name: "artist_name", value: track.artist),
                URLQueryItem(name: "duration", value: String(track.durationSec))
            ]
            do {
                var request = URLRequest(url: components.url!)
                request.setValue("109Hz-iOS/3.2.1", forHTTPHeaderField: "User-Agent")
                let (data, response) = try await URLSession.shared.data(for: request)
                guard let http = response as? HTTPURLResponse,
                      (200...299).contains(http.statusCode),
                      let json = try JSONSerialization.jsonObject(with: data) as? [String: Any] else {
                    throw YouTubeError.networkError("Chưa tìm thấy lời bài hát.")
                }
                let lyrics = LyricsResult(
                    syncedLyrics: json["syncedLyrics"] as? String,
                    plainLyrics: json["plainLyrics"] as? String
                )
                await MainActor.run {
                    guard !Task.isCancelled, self.lyricsTrackId == trackId else { return }
                    self.activeLyrics = lyrics
                    self.lyricsLoading = false
                    self.lyricsTask = nil
                    self.onStateChanged?()
                }
            } catch {
                await MainActor.run {
                    guard !Task.isCancelled, self.lyricsTrackId == trackId else { return }
                    self.activeLyrics = nil
                    self.lyricsLoading = false
                    self.lyricsTask = nil
                    self.setToast("Chưa tìm thấy lời bài hát này.")
                    self.onStateChanged?()
                }
            }
        }
    }

    private func makeTrack(id: String, playlistId: String, videoId: String, title: String, artist: String, durationSec: Int, thumbnailUrl: String?) -> TrackItem {
        TrackItem(
            id: id, playlistId: playlistId, videoId: videoId, title: title, artist: artist,
            durationSec: max(0, durationSec), thumbnailUrl: thumbnailUrl, localThumbFile: nil,
            localAudioFile: nil, codecInfo: "", bitrateKbps: 0, fileSizeBytes: 0,
            cacheProgress: 0, cacheState: .NOT_CACHED, isFavorite: false,
            lastPlayedAt: 0, playCount: 0, errorMessage: nil
        )
    }

    func selectPlaylist(_ id: String) {
        activePlaylistId = id
        onStateChanged?()
    }

    func invalidateCacheBytes() {
        cachedTotalCacheBytes = nil
    }

    func totalCacheBytes() -> Int64 {
        if let cached = cachedTotalCacheBytes {
            return cached
        }
        let fm = FileManager.default
        var total: Int64 = 0
        for dir in [audioDirURL, thumbDirURL] {
            if let files = try? fm.contentsOfDirectory(at: dir, includingPropertiesForKeys: [.fileSizeKey]) {
                for f in files {
                    if let sz = try? f.resourceValues(forKeys: [.fileSizeKey]).fileSize {
                        total += Int64(sz)
                    }
                }
            }
        }
        cachedTotalCacheBytes = total
        return total
    }

    func buildPlaybackJson() -> String {
        let cur = player.currentTrack
        let curEntity = cur.flatMap { c in store.tracks.first(where: { $0.id == c.id }) } ?? cur
        let dict: [String: Any] = [
            "trackId": cur?.id ?? NSNull(),
            "playlistId": cur?.playlistId ?? NSNull(),
            "title": cur?.title ?? "",
            "artist": cur?.artist ?? "",
            "thumbnail": (curEntity.flatMap { thumbUrl(for: $0) }) ?? NSNull(),
            "codecLabel": curEntity?.codecInfo ?? "",
            "isOffline": curEntity?.cacheState == .CACHED,
            "isFavorite": curEntity?.isFavorite ?? false,
            "isPlaying": player.isPlaying,
            "positionMs": player.positionMs,
            "durationMs": player.durationMs,
            "smartShuffle": player.smartShuffle,
            "repeatMode": player.repeatMode.rawValue,
            "speed": Double(player.speed),
            "sleepMode": player.sleepMode,
            "sleepRemainingSec": player.sleepRemainingSec,
            "crossfadeSec": player.crossfadeSec
        ]
        guard let data = try? JSONSerialization.data(withJSONObject: dict),
              let str = String(data: data, encoding: .utf8) else {
            return "{}"
        }
        return str
    }

    func importLink(_ rawUrl: String) {
        let trimmed = rawUrl.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else {
            setToast("Vui lòng dán link YouTube hợp lệ.")
            return
        }
        isImporting = true
        onStateChanged?()

        Task { [weak self] in
            guard let self = self else { return }
            do {
                if let listId = YouTubeClient.shared.extractPlaylistId(from: trimmed) {
                    let parsed = try await YouTubeClient.shared.fetchPlaylist(playlistId: listId)
                    await MainActor.run {
                        self.mergePlaylist(parsed: parsed, sourceUrl: trimmed)
                        self.isImporting = false
                        self.setToast("Đã thêm playlist \"\(parsed.title)\" (\(parsed.tracks.count) bài). Đang tải offline...")
                        self.syncPlaylist(playlistId: parsed.playlistId)
                    }
                } else if let videoId = YouTubeClient.shared.extractVideoId(from: trimmed) {
                    let resolved = try await YouTubeClient.shared.resolveAudioStream(videoId: videoId, quality: self.store.audioQuality)
                    let singlePlId = "single_tracks"
                    await MainActor.run {
                        if !self.store.playlists.contains(where: { $0.id == singlePlId }) {
                            self.store.playlists.insert(
                                PlaylistItem(
                                    id: singlePlId,
                                    title: "Nhạc lẻ đã lưu",
                                    uploader: "109 Hz",
                                    sourceUrl: trimmed,
                                    thumbnailUrl: resolved.thumbnailUrl,
                                    createdAt: Int64(Date().timeIntervalSince1970 * 1000)
                                ),
                                at: 0
                            )
                        }
                        let tid = "\(singlePlId)_\(videoId)"
                        if !self.store.tracks.contains(where: { $0.id == tid }) {
                            self.store.tracks.insert(
                                TrackItem(
                                    id: tid,
                                    playlistId: singlePlId,
                                    videoId: videoId,
                                    title: resolved.title,
                                    artist: resolved.artist,
                                    durationSec: resolved.durationSec,
                                    thumbnailUrl: resolved.thumbnailUrl,
                                    localThumbFile: nil,
                                    localAudioFile: nil,
                                    codecInfo: resolved.codec,
                                    bitrateKbps: resolved.bitrateKbps,
                                    fileSizeBytes: resolved.contentLength,
                                    cacheProgress: 0,
                                    cacheState: .QUEUED,
                                    isFavorite: false,
                                    lastPlayedAt: 0,
                                    playCount: 0,
                                    errorMessage: nil
                                ),
                                at: 0
                            )
                        }
                        self.activePlaylistId = singlePlId
                        self.saveStore()
                        self.isImporting = false
                        self.setToast("Đã thêm \"\(resolved.title)\". Đang lưu offline...")
                        self.syncPlaylist(playlistId: singlePlId)
                    }
                } else {
                    await MainActor.run {
                        self.isImporting = false
                        self.setToast("Không nhận diện được link YouTube.")
                    }
                }
            } catch {
                await MainActor.run {
                    self.isImporting = false
                    self.setToast("Lỗi nhập link: \(error.localizedDescription)")
                }
            }
        }
    }

    private func mergePlaylist(parsed: ParsedPlaylistResult, sourceUrl: String) {
        if let idx = store.playlists.firstIndex(where: { $0.id == parsed.playlistId }) {
            store.playlists[idx].title = parsed.title
            store.playlists[idx].uploader = parsed.uploader
            store.playlists[idx].thumbnailUrl = parsed.thumbnailUrl
        } else {
            store.playlists.insert(
                PlaylistItem(
                    id: parsed.playlistId,
                    title: parsed.title,
                    uploader: parsed.uploader,
                    sourceUrl: sourceUrl,
                    thumbnailUrl: parsed.thumbnailUrl,
                    createdAt: Int64(Date().timeIntervalSince1970 * 1000)
                ),
                at: 0
            )
        }

        for item in parsed.tracks {
            let tid = "\(parsed.playlistId)_\(item.videoId)"
            if !store.tracks.contains(where: { $0.id == tid }) {
                store.tracks.append(
                    TrackItem(
                        id: tid,
                        playlistId: parsed.playlistId,
                        videoId: item.videoId,
                        title: item.title,
                        artist: item.artist,
                        durationSec: item.durationSec,
                        thumbnailUrl: item.thumbnailUrl,
                        localThumbFile: nil,
                        localAudioFile: nil,
                        codecInfo: "",
                        bitrateKbps: 0,
                        fileSizeBytes: 0,
                        cacheProgress: 0,
                        cacheState: .QUEUED,
                        isFavorite: false,
                        lastPlayedAt: 0,
                        playCount: 0,
                        errorMessage: nil
                    )
                )
            }
        }
        activePlaylistId = parsed.playlistId
        saveStore()
    }

    func syncPlaylist(playlistId: String) {
        syncTask?.cancel()
        sync.isRunning = true
        sync.isPaused = false
        sync.playlistId = playlistId
        onStateChanged?()

        syncTask = Task { [weak self] in
            guard let self = self else { return }
            let targets = await MainActor.run {
                self.store.tracks.filter { $0.playlistId == playlistId && $0.cacheState != .CACHED }
            }
            let total = await MainActor.run {
                self.store.tracks.filter { $0.playlistId == playlistId }.count
            }

            for track in targets {
                if Task.isCancelled { break }
                let done = self.store.tracks.filter { $0.playlistId == playlistId && $0.cacheState == .CACHED }.count
                self.sync.completedCount = done
                self.sync.totalCount = total
                self.sync.currentTitle = track.title
                self.updateTrack(id: track.id, persistImmediately: false) { t in
                    t.cacheState = .DOWNLOADING
                    t.cacheProgress = 10
                    t.errorMessage = nil
                }
                await self.downloadSingleTrack(trackId: track.id)
            }

            let done = self.store.tracks.filter { $0.playlistId == playlistId && $0.cacheState == .CACHED }.count
            self.sync.completedCount = done
            self.sync.totalCount = total
            self.sync.isRunning = false
            self.sync.currentTitle = ""
            self.saveStore()
            if !Task.isCancelled {
                self.setToast("Đã lưu offline \(done)/\(total) bài hát.")
            } else {
                self.onStateChanged?()
            }
        }
    }

    func pauseSync() {
        syncTask?.cancel()
        sync.isRunning = false
        sync.isPaused = true
        onStateChanged?()
    }

    func resumeSync(playlistId: String?) {
        if let pid = playlistId ?? sync.playlistId ?? activePlaylistId {
            syncPlaylist(playlistId: pid)
        }
    }

    private func downloadSingleTrack(trackId: String) async {
        guard let track = self.store.tracks.first(where: { $0.id == trackId }) else {
            return
        }
        do {
            let quality = self.store.audioQuality
            let resolved = try await YouTubeClient.shared.resolveAudioStream(videoId: track.videoId, quality: quality)

            self.updateTrack(id: trackId, persistImmediately: false) { t in
                t.cacheProgress = 35
                t.codecInfo = resolved.codec
                t.bitrateKbps = resolved.bitrateKbps
                if t.durationSec == 0 { t.durationSec = resolved.durationSec }
            }

            let tmpUrl = try await BackgroundAudioDownloader.shared.download(from: resolved.url)

            let fileName = "\(track.videoId).m4a"
            let dstUrl = audioDirURL.appendingPathComponent(fileName)
            try? FileManager.default.removeItem(at: dstUrl)
            try FileManager.default.moveItem(at: tmpUrl, to: dstUrl)
            AppPaths.excludeFromBackup(dstUrl)

            let size = (try? FileManager.default.attributesOfItem(atPath: dstUrl.path)[.size] as? Int64) ?? 0
            guard size >= 1024 else {
                try? FileManager.default.removeItem(at: dstUrl)
                throw YouTubeError.networkError("File âm thanh bị lỗi hoặc quá nhỏ.")
            }

            var thumbFile: String? = nil
            if let thumbStr = track.thumbnailUrl ?? resolved.thumbnailUrl, let tUrl = URL(string: thumbStr) {
                if let (tData, _) = try? await URLSession.shared.data(from: tUrl), tData.count > 256 {
                    let tf = "\(track.videoId).jpg"
                    let tDst = thumbDirURL.appendingPathComponent(tf)
                    try? tData.write(to: tDst, options: .atomic)
                    AppPaths.excludeFromBackup(tDst)
                    thumbFile = tf
                }
            }

            invalidateCacheBytes()
            self.updateTrack(id: trackId, persistImmediately: true) { t in
                t.localAudioFile = fileName
                t.localThumbFile = thumbFile ?? t.localThumbFile
                t.fileSizeBytes = size
                t.cacheProgress = 100
                t.cacheState = .CACHED
                t.errorMessage = nil
            }
            if let updated = self.store.tracks.first(where: { $0.id == trackId }) {
                self.player.updateTrackMetadata(updated)
            }
        } catch is CancellationError {
            self.updateTrack(id: trackId, persistImmediately: false) { t in
                t.cacheState = .QUEUED
                t.cacheProgress = 0
                t.errorMessage = nil
            }
        } catch {
            self.updateTrack(id: trackId, persistImmediately: true) { t in
                t.cacheState = .FAILED
                t.cacheProgress = 0
                t.errorMessage = error.localizedDescription
            }
        }
    }

    private func updateTrack(id: String, persistImmediately: Bool = true, _ mutate: (inout TrackItem) -> Void) {
        if let idx = store.tracks.firstIndex(where: { $0.id == id }) {
            mutate(&store.tracks[idx])
            if persistImmediately {
                saveStore()
            } else {
                scheduleSaveStore()
            }
            onStateChanged?()
        }
    }

    func recacheTrack(_ trackId: String) {
        Task {
            await downloadSingleTrack(trackId: trackId)
        }
    }

    func removeTrackCache(_ trackId: String) {
        guard let idx = store.tracks.firstIndex(where: { $0.id == trackId }) else { return }
        let audioFile = store.tracks[idx].localAudioFile
        let thumbFile = store.tracks[idx].localThumbFile

        store.tracks[idx].localAudioFile = nil
        store.tracks[idx].localThumbFile = nil
        store.tracks[idx].fileSizeBytes = 0
        store.tracks[idx].cacheProgress = 0
        store.tracks[idx].cacheState = .NOT_CACHED

        if let file = audioFile,
           !store.tracks.contains(where: { $0.localAudioFile == file }) {
            do {
                try FileManager.default.removeItem(at: audioDirURL.appendingPathComponent(file))
            } catch {
                print("[109Hz] Failed to remove unreferenced audio \(file): \(error)")
            }
        }
        if let thumb = thumbFile,
           !store.tracks.contains(where: { $0.localThumbFile == thumb }) {
            do {
                try FileManager.default.removeItem(at: thumbDirURL.appendingPathComponent(thumb))
            } catch {
                print("[109Hz] Failed to remove unreferenced thumb \(thumb): \(error)")
            }
        }
        _ = cleanupOrphanedFiles()
        saveStore()
        setToast("Đã xóa file offline của bài hát.")
    }

    func deletePlaylist(_ playlistId: String) {
        if sync.playlistId == playlistId {
            syncTask?.cancel()
            syncTask = nil
            sync.isRunning = false
            sync.isPaused = false
            sync.playlistId = nil
            sync.currentTitle = ""
        }
        let toRemove = store.tracks.filter { $0.playlistId == playlistId }
        store.tracks.removeAll { $0.playlistId == playlistId }
        for tr in toRemove {
            player.removeTrackFromQueue(trackId: tr.id)
            if let f = tr.localAudioFile,
               !store.tracks.contains(where: { $0.localAudioFile == f }) {
                try? FileManager.default.removeItem(at: audioDirURL.appendingPathComponent(f))
            }
            if let t = tr.localThumbFile,
               !store.tracks.contains(where: { $0.localThumbFile == t }) {
                try? FileManager.default.removeItem(at: thumbDirURL.appendingPathComponent(t))
            }
        }
        store.playlists.removeAll { $0.id == playlistId }
        if activePlaylistId == playlistId {
            activePlaylistId = store.playlists.first?.id
        }
        _ = cleanupOrphanedFiles()
        saveStore()
        setToast("Đã xóa playlist và bộ nhớ đệm.")
    }

    @discardableResult
    func cleanupOrphanedFiles() -> Int {
        let fm = FileManager.default
        let referencedAudio = Set(store.tracks.compactMap { $0.localAudioFile })
        let referencedThumbs = Set(store.tracks.compactMap { $0.localThumbFile })
        var removed = 0

        if let audioFiles = try? fm.contentsOfDirectory(at: audioDirURL, includingPropertiesForKeys: nil) {
            for url in audioFiles {
                let name = url.lastPathComponent
                if name.hasPrefix(".") || name.hasSuffix(".part") { continue }
                if !referencedAudio.contains(name) {
                    if (try? fm.removeItem(at: url)) != nil { removed += 1 }
                }
            }
        }
        if let thumbFiles = try? fm.contentsOfDirectory(at: thumbDirURL, includingPropertiesForKeys: nil) {
            for url in thumbFiles {
                let name = url.lastPathComponent
                if name.hasPrefix(".") { continue }
                if !referencedThumbs.contains(name) {
                    if (try? fm.removeItem(at: url)) != nil { removed += 1 }
                }
            }
        }
        if removed > 0 { invalidateCacheBytes() }
        return removed
    }

    func createCustomPlaylist(_ rawTitle: String) {
        let title = rawTitle.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !title.isEmpty else { setToast("Hãy nhập tên playlist."); return }
        let id = "custom_\(UUID().uuidString.lowercased())"
        store.playlists.insert(
            PlaylistItem(
                id: id,
                title: title,
                uploader: "109 Hz",
                sourceUrl: "",
                thumbnailUrl: nil,
                createdAt: Int64(Date().timeIntervalSince1970 * 1000)
            ),
            at: 0
        )
        activePlaylistId = id
        saveStore()
        setToast("Đã tạo playlist \"\(title)\".")
    }

    func renamePlaylist(_ playlistId: String, _ rawTitle: String) {
        let title = rawTitle.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !title.isEmpty,
              let index = store.playlists.firstIndex(where: { $0.id == playlistId }) else { return }
        store.playlists[index].title = title
        saveStore()
        setToast("Đã đổi tên playlist thành \"\(title)\".")
    }

    func addTrackToPlaylist(_ trackId: String, _ targetPlaylistId: String) {
        guard let source = store.tracks.first(where: { $0.id == trackId }),
              store.playlists.contains(where: { $0.id == targetPlaylistId }) else { return }
        guard !store.tracks.contains(where: { $0.playlistId == targetPlaylistId && $0.videoId == source.videoId }) else {
            setToast("Bài hát đã có trong playlist này.")
            return
        }
        let copy = TrackItem(
            id: "\(targetPlaylistId)_\(source.videoId)",
            playlistId: targetPlaylistId,
            videoId: source.videoId,
            title: source.title,
            artist: source.artist,
            durationSec: source.durationSec,
            thumbnailUrl: source.thumbnailUrl,
            localThumbFile: source.localThumbFile,
            localAudioFile: source.localAudioFile,
            codecInfo: source.codecInfo,
            bitrateKbps: source.bitrateKbps,
            fileSizeBytes: source.fileSizeBytes,
            cacheProgress: source.cacheProgress,
            cacheState: source.cacheState,
            isFavorite: source.isFavorite,
            lastPlayedAt: source.lastPlayedAt,
            playCount: source.playCount,
            errorMessage: source.errorMessage
        )
        store.tracks.append(copy)
        saveStore()
        setToast("Đã thêm bài vào playlist.")
    }

    func removeTrackFromPlaylist(_ trackId: String) {
        guard let index = store.tracks.firstIndex(where: { $0.id == trackId }) else { return }
        let removed = store.tracks.remove(at: index)
        player.removeTrackFromQueue(trackId: trackId)
        if let file = removed.localAudioFile,
           !store.tracks.contains(where: { $0.localAudioFile == file }) {
            try? FileManager.default.removeItem(at: audioDirURL.appendingPathComponent(file))
        }
        if let thumb = removed.localThumbFile,
           !store.tracks.contains(where: { $0.localThumbFile == thumb }) {
            try? FileManager.default.removeItem(at: thumbDirURL.appendingPathComponent(thumb))
        }
        _ = cleanupOrphanedFiles()
        saveStore()
        setToast("Đã xóa bài khỏi playlist.")
    }

    func toggleFavorite(_ trackId: String) {
        guard let target = store.tracks.first(where: { $0.id == trackId }) else {
            if trackId.hasPrefix("online_"), let current = player.currentTrack {
                toggleFavoriteOnline(
                    videoId: current.videoId,
                    title: current.title,
                    artist: current.artist,
                    durationSec: current.durationSec,
                    thumbnailUrl: current.thumbnailUrl
                )
            }
            return
        }
        let nextVal = !target.isFavorite
        for i in 0..<store.tracks.count where store.tracks[i].videoId == target.videoId {
            store.tracks[i].isFavorite = nextVal
        }
        saveStore()
        setToast(nextVal ? "Đã thêm vào Yêu thích." : "Đã bỏ khỏi Yêu thích.")
    }

    func recordTrackPlayed(trackId: String) {
        let now = Int64(Date().timeIntervalSince1970 * 1000)
        if let idx = store.tracks.firstIndex(where: { $0.id == trackId }) {
            store.tracks[idx].lastPlayedAt = now
            store.tracks[idx].playCount += 1
            saveStore()
            onStateChanged?()
        }
    }

    func playTrack(trackId: String, playlistId: String) {
        let list = store.tracks.filter { $0.playlistId == playlistId }
        guard let idx = list.firstIndex(where: { $0.id == trackId }) else { return }
        player.setQueueAndPlay(tracks: list, startIndex: idx, shuffle: false)
    }

    func playAll(playlistId: String, useSmartShuffle: Bool) {
        let list = store.tracks.filter { $0.playlistId == playlistId }
        guard !list.isEmpty else {
            setToast("Playlist chưa có bài hát nào.")
            return
        }
        player.setQueueAndPlay(tracks: list, startIndex: useSmartShuffle ? nil : 0, shuffle: useSmartShuffle)
    }

    func playCollection(kind: String, startTrackId: String?, useSmartShuffle: Bool) {
        let list: [TrackItem]
        if kind == "favorites" {
            list = store.tracks.filter { $0.isFavorite }
        } else {
            list = store.tracks.filter { $0.lastPlayedAt > 0 }.sorted { $0.lastPlayedAt > $1.lastPlayedAt }
        }
        guard !list.isEmpty else {
            setToast("Danh sách này chưa có bài hát nào.")
            return
        }
        let explicitIdx = startTrackId.flatMap { id in list.firstIndex(where: { $0.id == id }) }
        let startIdx = explicitIdx ?? (useSmartShuffle ? nil : 0)
        player.setQueueAndPlay(tracks: list, startIndex: startIdx, shuffle: useSmartShuffle)
    }

    func playNextInQueue(_ trackId: String) {
        guard let track = store.tracks.first(where: { $0.id == trackId }) else { return }
        player.insertPlayNext(track)
        setToast("Đã thêm vào phát tiếp theo.")
    }

    func setAudioQuality(_ prefName: String) {
        let normalized = prefName == "BEST_ORIGINAL" ? "ORIGINAL" : prefName
        if let q = AudioQualityPref(rawValue: normalized) {
            store.audioQuality = q
            player.setQuality(q)
            saveStore()
            setToast("Đã đổi chất lượng tải nhạc: \(prefName)")
        }
    }

    func setOtaUrl(_ url: String) {
        store.otaManifestUrl = url
        otaState.manifestUrl = url
        saveStore()
        onStateChanged?()
    }

    func checkAndApplyOta() {
        otaState.isChecking = true
        otaState.lastStatus = "Đang kiểm tra bản cập nhật giao diện..."
        onStateChanged?()

        Task { [weak self] in
            guard let self = self else { return }
            let res = await self.ota.checkAndApply(manifestUrlStr: self.otaState.manifestUrl)
            await MainActor.run {
                self.otaState.isChecking = false
                self.otaState.activeVersion = self.ota.activeVersion
                self.otaState.isCustomBundleActive = self.ota.isCustomBundleActive
                self.otaState.availableVersion = res.version
                self.otaState.availableNotes = res.notes
                self.otaState.lastStatus = res.status
                self.setToast(res.status)
                if res.updated {
                    self.onReloadWebView?()
                }
            }
        }
    }

    func resetUiToBundled() {
        ota.resetToBundled()
        otaState.activeVersion = ota.activeVersion
        otaState.isCustomBundleActive = false
        otaState.lastStatus = "Đã khôi phục giao diện gốc \(ota.activeVersion)."
        setToast(otaState.lastStatus)
        onReloadWebView?()
    }

    func thumbUrl(for track: TrackItem) -> String? {
        if let local = track.localThumbFile {
            return "appassets://thumbs/\(local)"
        }
        return track.thumbnailUrl
    }

    func buildStateJson() -> String {
        let activeId = activePlaylistId.flatMap { id in store.playlists.contains(where: { $0.id == id }) ? id : nil }
            ?? store.playlists.first?.id

        let playlistsArr: [[String: Any]] = store.playlists.map { pl in
            let trs = store.tracks.filter { $0.playlistId == pl.id }
            let cached = trs.filter { $0.cacheState == .CACHED }.count
            let failed = trs.filter { $0.cacheState == .FAILED }.count
            let cover = trs.first(where: { $0.localThumbFile != nil }).flatMap { thumbUrl(for: $0) } ?? pl.thumbnailUrl
            return [
                "id": pl.id,
                "title": pl.title,
                "uploader": pl.uploader,
                "sourceUrl": pl.sourceUrl,
                "thumbnail": cover ?? NSNull(),
                "trackCount": trs.count,
                "cachedCount": cached,
                "failedCount": failed
            ]
        }

        let activeTracks = activeId != nil ? store.tracks.filter { $0.playlistId == activeId } : []
        let favTracks = store.tracks.filter { $0.isFavorite }
        let histTracks = Array(store.tracks.filter { $0.lastPlayedAt > 0 }.sorted { $0.lastPlayedAt > $1.lastPlayedAt }.prefix(40))

        let queueArr: [[String: Any]] = player.queue.enumerated().map { idx, tr in
            [
                "index": idx,
                "trackId": tr.id,
                "title": tr.title,
                "artist": tr.artist,
                "thumbnail": thumbUrl(for: tr) ?? NSNull(),
                "isOffline": tr.cacheState == .CACHED,
                "isCurrent": idx == player.currentIndex
            ]
        }

        let cur = player.currentTrack
        let curEntity = cur.flatMap { c in
            store.tracks.first(where: { $0.id == c.id })
                ?? store.tracks.first(where: { $0.videoId == c.videoId })
        } ?? cur
        let onlineSearchArr: [[String: Any]] = searchResults.map { result in
            let matching = store.tracks.filter { $0.videoId == result.videoId }
            return [
                "videoId": result.videoId,
                "title": result.title,
                "artist": result.artist,
                "durationSec": result.durationSec,
                "durationText": formatDurationSec(result.durationSec),
                "thumbnail": result.thumbnailUrl ?? NSNull(),
                "isCached": matching.contains(where: { $0.cacheState == .CACHED }),
                "isFavorite": matching.contains(where: { $0.isFavorite })
            ]
        }
        let lyricsObject: [String: Any] = [
            "trackId": lyricsTrackId ?? NSNull(),
            "isLoading": lyricsLoading,
            "synced": activeLyrics?.syncedLyrics ?? NSNull(),
            "plain": activeLyrics?.plainLyrics ?? NSNull()
        ]

        let root: [String: Any] = [
            "activePlaylistId": activeId ?? NSNull(),
            "isImporting": isImporting,
            "toast": toast ?? NSNull(),
            "audioQuality": store.audioQuality.rawValue,
            "cacheBytes": totalCacheBytes(),
            "playlists": playlistsArr,
            "tracks": activeTracks.map(trackDict),
            "favorites": favTracks.map(trackDict),
            "history": histTracks.map(trackDict),
            "searchResults": onlineSearchArr,
            "isSearching": isSearching,
            "lyrics": lyricsObject,
            "queue": queueArr,
            "currentQueueIndex": player.currentIndex,
            "sync": [
                "isRunning": sync.isRunning,
                "isPaused": sync.isPaused,
                "playlistId": sync.playlistId ?? NSNull(),
                "completedCount": sync.completedCount,
                "totalCount": sync.totalCount,
                "currentTitle": sync.currentTitle
            ],
            "player": [
                "trackId": cur?.id ?? NSNull(),
                "playlistId": cur?.playlistId ?? NSNull(),
                "title": cur?.title ?? "",
                "artist": cur?.artist ?? "",
                "thumbnail": (curEntity.flatMap { thumbUrl(for: $0) }) ?? NSNull(),
                "codecLabel": curEntity?.codecInfo ?? "",
                "isOffline": curEntity?.cacheState == .CACHED,
                "isFavorite": curEntity?.isFavorite ?? false,
                "isPlaying": player.isPlaying,
                "positionMs": player.positionMs,
                "durationMs": player.durationMs,
                "smartShuffle": player.smartShuffle,
                "repeatMode": player.repeatMode.rawValue,
                "speed": Double(player.speed),
                "crossfadeSec": player.crossfadeSeconds,
                "sleepMode": player.sleepMode,
                "sleepRemainingSec": player.sleepRemainingSec
            ],
            "dsp": [
                "enabled": dsp.enabled,
                "presetId": dsp.presetId,
                "bassStrength": dsp.bassStrength,
                "loudnessGainMb": dsp.loudnessGainMb,
                "bands": dsp.bands.map { b in
                    ["index": b.index, "freqHz": b.freqHz, "levelMb": b.levelMb, "minMb": b.minMb, "maxMb": b.maxMb]
                }
            ],
            "ota": [
                "manifestUrl": otaState.manifestUrl,
                "activeVersion": otaState.activeVersion,
                "availableVersion": otaState.availableVersion ?? NSNull(),
                "availableNotes": otaState.availableNotes,
                "isCustomBundleActive": otaState.isCustomBundleActive,
                "isChecking": otaState.isChecking,
                "lastStatus": otaState.lastStatus
            ]
        ]

        guard let data = try? JSONSerialization.data(withJSONObject: root),
              let str = String(data: data, encoding: .utf8) else {
            return "{}"
        }
        return str
    }

    private func trackDict(_ tr: TrackItem) -> [String: Any] {
        [
            "id": tr.id,
            "playlistId": tr.playlistId,
            "videoId": tr.videoId,
            "title": tr.title,
            "artist": tr.artist,
            "durationSec": tr.durationSec,
            "durationText": formatDurationSec(tr.durationSec),
            "thumbnail": thumbUrl(for: tr) ?? NSNull(),
            "codec": tr.codecInfo,
            "bitrateKbps": tr.bitrateKbps,
            "fileSizeBytes": tr.fileSizeBytes,
            "cacheProgress": tr.cacheProgress,
            "cacheState": tr.cacheState.rawValue,
            "isFavorite": tr.isFavorite,
            "lastPlayedAt": tr.lastPlayedAt,
            "playCount": tr.playCount,
            "error": tr.errorMessage ?? NSNull()
        ]
    }
}
