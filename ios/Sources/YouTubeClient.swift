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
        // Prefer IOS Innertube client first because it returns clean M4A/AAC streams playable natively on AVPlayer
        let clients: [(name: String, version: String, ua: String, osName: String, osVersion: String)] = [
            ("IOS", "19.29.1", "com.google.ios.youtube/19.29.1 (iPhone16,2; U; CPU iOS 17_5_1 like Mac OS X;)", "iPhone", "17.5.1.21F90"),
            ("ANDROID", "19.29.37", "com.google.android.youtube/19.29.37 (Linux; U; Android 14) gzip", "Android", "14")
        ]

        var lastError: Error = YouTubeError.noAudioStream
        for client in clients {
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

    func searchVideos(query: String, limit: Int = 20) async throws -> [YouTubeSearchResult] {
        let endpoint = URL(string: "https://www.youtube.com/youtubei/v1/search?prettyPrint=false")!
        var req = URLRequest(url: endpoint)
        req.httpMethod = "POST"
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        req.setValue("Mozilla/5.0 (iPhone; CPU iPhone OS 17_5 like Mac OS X) AppleWebKit/605.1.15", forHTTPHeaderField: "User-Agent")
        req.httpBody = try JSONSerialization.data(withJSONObject: [
            "query": query,
            "context": ["client": [
                "clientName": "WEB",
                "clientVersion": "2.20240726.00.00",
                "hl": "vi",
                "gl": "VN"
            ]]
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
        client: (name: String, version: String, ua: String, osName: String, osVersion: String),
        quality: AudioQualityPref
    ) async throws -> ResolvedAudioStream? {
        let endpoint = URL(string: "https://www.youtube.com/youtubei/v1/player?prettyPrint=false")!
        var req = URLRequest(url: endpoint)
        req.httpMethod = "POST"
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        req.setValue(client.ua, forHTTPHeaderField: "User-Agent")

        let body: [String: Any] = [
            "videoId": videoId,
            "context": [
                "client": [
                    "clientName": client.name,
                    "clientVersion": client.version,
                    "osName": client.osName,
                    "osVersion": client.osVersion,
                    "hl": "vi",
                    "gl": "VN"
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
        let endpoint = URL(string: "https://www.youtube.com/youtubei/v1/browse?prettyPrint=false")!
        var req = URLRequest(url: endpoint)
        req.httpMethod = "POST"
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        req.setValue("Mozilla/5.0 (iPhone; CPU iPhone OS 17_5 like Mac OS X) AppleWebKit/605.1.15", forHTTPHeaderField: "User-Agent")

        let browseId = playlistId.hasPrefix("VL") ? playlistId : "VL\(playlistId)"
        let body: [String: Any] = [
            "browseId": browseId,
            "context": [
                "client": [
                    "clientName": "WEB",
                    "clientVersion": "2.20240726.00.00",
                    "hl": "vi",
                    "gl": "VN"
                ]
            ]
        ]
        req.httpBody = try JSONSerialization.data(withJSONObject: body)

        let (data, resp) = try await session.data(for: req)
        guard let http = resp as? HTTPURLResponse, (200...299).contains(http.statusCode) else {
            throw YouTubeError.networkError("HTTP \((resp as? HTTPURLResponse)?.statusCode ?? 0)")
        }

        guard let json = try JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            throw YouTubeError.emptyPlaylist
        }

        var plTitle = "Playlist YouTube"
        var plUploader = "YouTube"
        var plThumb: String? = nil

        if let meta = (json["metadata"] as? [String: Any])?["playlistMetadataRenderer"] as? [String: Any] {
            if let t = meta["title"] as? String, !t.isEmpty { plTitle = t }
        }
        if let header = (json["header"] as? [String: Any])?["playlistHeaderRenderer"] as? [String: Any] {
            if let t = extractText(header["title"]), !t.isEmpty { plTitle = t }
            if let owner = extractText(header["ownerText"]), !owner.isEmpty { plUploader = owner }
        }

        var found: [(videoId: String, title: String, artist: String, durationSec: Int, thumbnailUrl: String?)] = []
        var seen = Set<String>()
        collectPlaylistVideos(from: json, into: &found, seen: &seen)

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

    private func collectPlaylistVideos(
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
