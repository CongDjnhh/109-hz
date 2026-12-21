import Foundation

struct ResolvedAudioStream {
    let url: URL
    let codec: String
    let bitrateKbps: Int
    let contentLength: Int64
    let title: String
    let artist: String
    let durationSec: Int
    let thumbnailUrl: String?
}

struct ParsedPlaylistResult {
    let playlistId: String
    let title: String
    let uploader: String
    let thumbnailUrl: String?
    let tracks: [(videoId: String, title: String, artist: String, durationSec: Int, thumbnailUrl: String?)]
}

struct YouTubeSearchResult {
    let videoId: String
    let title: String
    let artist: String
    let durationSec: Int
    let thumbnailUrl: String?
}

enum YouTubeError: LocalizedError {
    case invalidUrl
    case networkError(String)
    case noAudioStream
    case emptyPlaylist

    var errorDescription: String? {
        switch self {
        case .invalidUrl: return "Link YouTube không hợp lệ."
        case .networkError(let msg): return "Lỗi kết nối YouTube: \(msg)"
        case .noAudioStream: return "Không tìm thấy luồng âm thanh M4A/AAC cho video này."
        case .emptyPlaylist: return "Playlist trống hoặc ở chế độ riêng tư."
        }
    }
}

struct InnertubeClientProfile {
    let name: String
    let version: String
    let userAgent: String
    let osName: String
    let osVersion: String
}

enum InnertubeConfig {
    static let playerEndpoint = URL(string: "https://www.youtube.com/youtubei/v1/player?prettyPrint=false")!
    static let browseEndpoint = URL(string: "https://www.youtube.com/youtubei/v1/browse?prettyPrint=false")!
    static let searchEndpoint = URL(string: "https://www.youtube.com/youtubei/v1/search?prettyPrint=false")!

    static let webUserAgent = "Mozilla/5.0 (iPhone; CPU iPhone OS 18_3 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.3 Mobile/15E148 Safari/604.1"
    static let webClientVersion = "2.20250301.00.00"
    static let hl = "vi"
    static let gl = "VN"

    static var webContext: [String: Any] {
        [
            "client": [
                "clientName": "WEB",
                "clientVersion": webClientVersion,
                "hl": hl,
                "gl": gl
            ]
        ]
    }

    // Prefer IOS client first because it returns clean M4A/AAC streams playable natively on AVPlayer
    static let playerClients: [InnertubeClientProfile] = [
        InnertubeClientProfile(
            name: "IOS",
            version: "20.10.4",
            userAgent: "com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)",
            osName: "iPhone",
            osVersion: "18.3.2.22D82"
        ),
        InnertubeClientProfile(
            name: "ANDROID",
            version: "20.10.38",
            userAgent: "com.google.android.youtube/20.10.38 (Linux; U; Android 15) gzip",
            osName: "Android",
            osVersion: "15"
        )
    ]

    static let maxPlaylistContinuationPages = 20
}

final class YouTubeClient {
    static let shared = YouTubeClient()
    private let session: URLSession

    private init() {
        let cfg = URLSessionConfiguration.default
        cfg.timeoutIntervalForRequest = 20
        cfg.timeoutIntervalForResource = 60
        self.session = URLSession(configuration: cfg)
    }

    func extractVideoId(from raw: String) -> String? {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let url = URL(string: trimmed) else { return nil }
        let host = (url.host ?? "").lowercased()
        if host.contains("youtu.be") {
            let path = url.path.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
            return path.isEmpty ? nil : path.components(separatedBy: "/").first
        }
        if let comps = URLComponents(url: url, resolvingAgainstBaseURL: false),
           let v = comps.queryItems?.first(where: { $0.name == "v" })?.value,
           !v.isEmpty {
            return v
        }
        let parts = url.pathComponents
        if let idx = parts.firstIndex(of: "shorts"), idx + 1 < parts.count {
            return parts[idx + 1]
        }
        if let idx = parts.firstIndex(of: "embed"), idx + 1 < parts.count {
            return parts[idx + 1]
        }
        return nil
    }

    func extractPlaylistId(from raw: String) -> String? {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let url = URL(string: trimmed),
              let comps = URLComponents(url: url, resolvingAgainstBaseURL: false),
              let list = comps.queryItems?.first(where: { $0.name == "list" })?.value,
              !list.isEmpty else {
            return nil
        }
        return list
    }

    func resolveAudioStream(videoId: String, quality: AudioQualityPref) async throws -> ResolvedAudioStream {
        var lastError: Error = YouTubeError.noAudioStream
        for client in InnertubeConfig.playerClients {
            do {
                if let stream = try await fetchPlayerWithClient(videoId: videoId, client: client, quality: quality) {
                    return stream
                }
            } catch {
                lastError = error
            }
        }
        throw lastError
    }

    func fetchSearchSuggestions(query: String, limit: Int = 10) async -> [String] {
        let clean = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !clean.isEmpty,
              let encoded = clean.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed),
              let url = URL(string: "https://suggestqueries.google.com/complete/search?client=firefox&ds=yt&hl=vi&q=\(encoded)") else {
            return []
        }
        var req = URLRequest(url: url)
        req.setValue(InnertubeConfig.webUserAgent, forHTTPHeaderField: "User-Agent")
        guard let (data, response) = try? await session.data(for: req),
              let http = response as? HTTPURLResponse,
              (200...299).contains(http.statusCode),
              let root = try? JSONSerialization.jsonObject(with: data) as? [Any],
              root.count > 1,
              let arr = root[1] as? [String] else {
            return []
        }
        var seen = Set<String>()
        return arr
            .map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }
            .filter { !$0.isEmpty && seen.insert($0).inserted }
            .prefix(max(0, limit))
            .map { $0 }
    }

    func searchVideos(query: String, limit: Int = 20) async throws -> [YouTubeSearchResult] {
        var req = URLRequest(url: InnertubeConfig.searchEndpoint)
        req.httpMethod = "POST"
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        req.setValue(InnertubeConfig.webUserAgent, forHTTPHeaderField: "User-Agent")
        req.httpBody = try JSONSerialization.data(withJSONObject: [
            "query": query,
            "context": InnertubeConfig.webContext
        ])

        let (data, response) = try await session.data(for: req)
        guard let http = response as? HTTPURLResponse, (200...299).contains(http.statusCode) else {
            throw YouTubeError.networkError("Không tìm kiếm được (HTTP \((response as? HTTPURLResponse)?.statusCode ?? 0)).")
        }
        guard let json = try JSONSerialization.jsonObject(with: data) as? [String: Any] else { return [] }
        var renderers: [[String: Any]] = []
        collectSearchVideoRenderers(from: json, into: &renderers)

        var seen = Set<String>()
        return renderers.compactMap { renderer in
            guard let videoId = renderer["videoId"] as? String,
                  !videoId.isEmpty,
                  seen.insert(videoId).inserted,
                  let title = extractText(renderer["title"]),
                  !title.isEmpty else { return nil }
            let artist = extractText(renderer["ownerText"]) ?? "YouTube"
            let durationText = extractText(renderer["lengthText"]) ?? ""
            let durationParts = durationText.split(separator: ":").compactMap { Int($0) }
            let duration = durationParts.reduce(0) { $0 * 60 + $1 }
            let thumbs = (renderer["thumbnail"] as? [String: Any])?["thumbnails"] as? [[String: Any]]
            let thumbnail = thumbs?.last?["url"] as? String ?? "https://i.ytimg.com/vi/\(videoId)/hqdefault.jpg"
            return YouTubeSearchResult(videoId: videoId, title: title, artist: artist, durationSec: duration, thumbnailUrl: thumbnail)
        }.prefix(max(0, limit)).map { $0 }
    }

    private func collectSearchVideoRenderers(from node: Any, into renderers: inout [[String: Any]]) {
        if let dict = node as? [String: Any] {
            if let renderer = dict["videoRenderer"] as? [String: Any] {
                renderers.append(renderer)
            }
            for value in dict.values {
                collectSearchVideoRenderers(from: value, into: &renderers)
            }
        } else if let array = node as? [Any] {
            for value in array {
                collectSearchVideoRenderers(from: value, into: &renderers)
            }
        }
    }

    private func fetchPlayerWithClient(
        videoId: String,
        client: InnertubeClientProfile,
        quality: AudioQualityPref
    ) async throws -> ResolvedAudioStream? {
        var req = URLRequest(url: InnertubeConfig.playerEndpoint)
        req.httpMethod = "POST"
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        req.setValue(client.userAgent, forHTTPHeaderField: "User-Agent")

        let body: [String: Any] = [
            "videoId": videoId,
            "context": [
                "client": [
                    "clientName": client.name,
                    "clientVersion": client.version,
                    "osName": client.osName,
                    "osVersion": client.osVersion,
                    "hl": InnertubeConfig.hl,
                    "gl": InnertubeConfig.gl
                ]
            ],
            "contentCheckOk": true,
            "racyCheckOk": true
        ]
        req.httpBody = try JSONSerialization.data(withJSONObject: body)

        let (data, resp) = try await session.data(for: req)
        guard let http = resp as? HTTPURLResponse, (200...299).contains(http.statusCode) else {
            throw YouTubeError.networkError("HTTP \((resp as? HTTPURLResponse)?.statusCode ?? 0)")
        }

        guard let json = try JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            return nil
        }

        let details = json["videoDetails"] as? [String: Any]
        let title = (details?["title"] as? String) ?? "YouTube Audio"
        let artist = (details?["author"] as? String) ?? "YouTube"
        let durationSec = Int((details?["lengthSeconds"] as? String) ?? "0") ?? 0
        let thumbs = (details?["thumbnail"] as? [String: Any])?["thumbnails"] as? [[String: Any]]
        let thumbUrl = (thumbs?.last?["url"] as? String) ?? "https://i.ytimg.com/vi/\(videoId)/hqdefault.jpg"

        guard let streaming = json["streamingData"] as? [String: Any] else { return nil }
        var formats: [[String: Any]] = []
        if let adaptive = streaming["adaptiveFormats"] as? [[String: Any]] {
            formats.append(contentsOf: adaptive)
        }
        if let progressive = streaming["formats"] as? [[String: Any]] {
            formats.append(contentsOf: progressive)
        }

        // Filter audio/mp4 (M4A/AAC) for native iOS AVPlayer hardware decoding
        let audioMp4 = formats.filter { fmt in
            let mime = (fmt["mimeType"] as? String ?? "").lowercased()
            let hasUrl = (fmt["url"] as? String)?.isEmpty == false
            return hasUrl && mime.contains("audio/mp4")
        }

        let candidates = audioMp4.isEmpty ? formats.filter { fmt in
            let mime = (fmt["mimeType"] as? String ?? "").lowercased()
            let hasUrl = (fmt["url"] as? String)?.isEmpty == false
            return hasUrl && mime.contains("mp4")
        } : audioMp4

        guard !candidates.isEmpty else { return nil }

        let sorted = candidates.sorted { a, b in
            let ba = (a["bitrate"] as? Int) ?? 0
            let bb = (b["bitrate"] as? Int) ?? 0
            return ba > bb
        }

        let chosen: [String: Any]
        switch quality {
        case .ORIGINAL:
            chosen = sorted.first!
        case .BALANCED:
            chosen = sorted.first(where: { (($0["bitrate"] as? Int) ?? 0) <= 160_000 }) ?? sorted.last!
        case .DATA_SAVER:
            chosen = sorted.last!
        }

        guard let urlStr = chosen["url"] as? String, let streamUrl = URL(string: urlStr) else {
            return nil
        }
        let bitrate = ((chosen["bitrate"] as? Int) ?? 128_000) / 1000
        let contentLen = Int64((chosen["contentLength"] as? String) ?? "0") ?? 0

        return ResolvedAudioStream(
            url: streamUrl,
            codec: "M4A \(bitrate)k",
            bitrateKbps: bitrate,
            contentLength: contentLen,
            title: title,
            artist: artist,
            durationSec: durationSec,
            thumbnailUrl: thumbUrl
        )
    }

    func fetchPlaylist(playlistId: String) async throws -> ParsedPlaylistResult {
        let browseId = playlistId.hasPrefix("VL") ? playlistId : "VL\(playlistId)"
        let firstJson = try await postBrowse(payload: [
            "browseId": browseId,
            "context": InnertubeConfig.webContext
        ])

        var plTitle = "Playlist YouTube"
        var plUploader = "YouTube"
        var plThumb: String? = nil

        if let meta = (firstJson["metadata"] as? [String: Any])?["playlistMetadataRenderer"] as? [String: Any] {
            if let t = meta["title"] as? String, !t.isEmpty { plTitle = t }
        }
        if let header = (firstJson["header"] as? [String: Any])?["playlistHeaderRenderer"] as? [String: Any] {
            if let t = extractText(header["title"]), !t.isEmpty { plTitle = t }
            if let owner = extractText(header["ownerText"]), !owner.isEmpty { plUploader = owner }
        }

        var found: [(videoId: String, title: String, artist: String, durationSec: Int, thumbnailUrl: String?)] = []
        var seen = Set<String>()
        collectPlaylistVideos(from: firstJson, into: &found, seen: &seen)

        var nextToken = extractContinuationToken(from: firstJson)
        var seenTokens = Set<String>()
        var pageCount = 0
        while let token = nextToken,
              !token.isEmpty,
              seenTokens.insert(token).inserted,
              pageCount < InnertubeConfig.maxPlaylistContinuationPages {
            pageCount += 1
            let beforeCount = found.count
            guard let pageJson = try? await postBrowse(payload: [
                "continuation": token,
                "context": InnertubeConfig.webContext
            ]) else {
                break
            }
            collectPlaylistVideos(from: pageJson, into: &found, seen: &seen)
            if found.count == beforeCount {
                break
            }
            nextToken = extractContinuationToken(from: pageJson)
        }

        if found.isEmpty {
            throw YouTubeError.emptyPlaylist
        }
        plThumb = found.first?.thumbnailUrl

        return ParsedPlaylistResult(
            playlistId: playlistId,
            title: plTitle,
            uploader: plUploader,
            thumbnailUrl: plThumb,
            tracks: found
        )
    }

    private func postBrowse(payload: [String: Any]) async throws -> [String: Any] {
        var req = URLRequest(url: InnertubeConfig.browseEndpoint)
        req.httpMethod = "POST"
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        req.setValue(InnertubeConfig.webUserAgent, forHTTPHeaderField: "User-Agent")
        req.httpBody = try JSONSerialization.data(withJSONObject: payload)

        let (data, resp) = try await session.data(for: req)
        guard let http = resp as? HTTPURLResponse, (200...299).contains(http.statusCode) else {
            throw YouTubeError.networkError("HTTP \((resp as? HTTPURLResponse)?.statusCode ?? 0)")
        }
        guard let json = try JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            throw YouTubeError.emptyPlaylist
        }
        return json
    }

    func extractContinuationToken(from node: Any) -> String? {
        if let dict = node as? [String: Any] {
            if let contItem = dict["continuationItemRenderer"] as? [String: Any],
               let endpoint = contItem["continuationEndpoint"] as? [String: Any],
               let cmd = endpoint["continuationCommand"] as? [String: Any],
               let token = cmd["token"] as? String,
               !token.isEmpty {
                return token
            }
            if let cmd = dict["continuationCommand"] as? [String: Any],
               let token = cmd["token"] as? String,
               !token.isEmpty {
                return token
            }
            for (_, v) in dict {
                if let token = extractContinuationToken(from: v) {
                    return token
                }
            }
        } else if let arr = node as? [Any] {
            for item in arr {
                if let token = extractContinuationToken(from: item) {
                    return token
                }
            }
        }
        return nil
    }

    func collectPlaylistVideos(
        from node: Any,
        into out: inout [(videoId: String, title: String, artist: String, durationSec: Int, thumbnailUrl: String?)],
        seen: inout Set<String>
    ) {
        if let dict = node as? [String: Any] {
            if let renderer = dict["playlistVideoRenderer"] as? [String: Any],
               let vid = renderer["videoId"] as? String,
               !vid.isEmpty,
               !seen.contains(vid) {
                seen.insert(vid)
                let title = extractText(renderer["title"]) ?? "Bài hát \(vid)"
                let artist = extractText(renderer["shortBylineText"]) ?? "YouTube"
                let dur = Int((renderer["lengthSeconds"] as? String) ?? "0") ?? 0
                let thumbs = (renderer["thumbnail"] as? [String: Any])?["thumbnails"] as? [[String: Any]]
                let thumb = (thumbs?.last?["url"] as? String) ?? "https://i.ytimg.com/vi/\(vid)/hqdefault.jpg"
                out.append((vid, title, artist, dur, thumb))
                return
            }
            for (_, v) in dict {
                collectPlaylistVideos(from: v, into: &out, seen: &seen)
            }
        } else if let arr = node as? [Any] {
            for item in arr {
                collectPlaylistVideos(from: item, into: &out, seen: &seen)
            }
        }
    }

    private func extractText(_ node: Any?) -> String? {
        guard let dict = node as? [String: Any] else { return nil }
        if let simple = dict["simpleText"] as? String { return simple }
        if let runs = dict["runs"] as? [[String: Any]] {
            return runs.compactMap { $0["text"] as? String }.joined()
        }
        return nil
    }
}
