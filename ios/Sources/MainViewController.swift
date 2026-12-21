import UIKit
import WebKit

final class LocalAssetsSchemeHandler: NSObject, WKURLSchemeHandler {
    private let ota: OtaUpdater

    init(ota: OtaUpdater) {
        self.ota = ota
    }

    func webView(_ webView: WKWebView, start urlSchemeTask: WKURLSchemeTask) {
        guard let url = urlSchemeTask.request.url else {
            urlSchemeTask.didFailWithError(NSError(domain: "109Hz", code: 400))
            return
        }

        let host = url.host ?? ""
        let rawPath = url.path.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
        var fileUrl: URL?

        if host == "thumbs" {
            fileUrl = AppPaths.thumbCacheDir.appendingPathComponent(rawPath)
        } else {
            let targetName = rawPath.isEmpty ? "index.html" : rawPath
            if ota.isCustomBundleActive {
                let candidate = AppPaths.otaUiDir.appendingPathComponent(targetName)
                if FileManager.default.fileExists(atPath: candidate.path) {
                    fileUrl = candidate
                }
            }
            if fileUrl == nil, let bundleUi = Bundle.main.resourceURL?.appendingPathComponent("ui") {
                fileUrl = bundleUi.appendingPathComponent(targetName)
            }
        }

        guard let resolved = fileUrl, let data = try? Data(contentsOf: resolved) else {
            urlSchemeTask.didFailWithError(NSError(domain: "109Hz", code: 404))
            return
        }

        let mime = mimeType(for: resolved.pathExtension.lowercased())
        let response = URLResponse(url: url, mimeType: mime, expectedContentLength: data.count, textEncodingName: "utf-8")
        urlSchemeTask.didReceive(response)
        urlSchemeTask.didReceive(data)
        urlSchemeTask.didFinish()
    }

    func webView(_ webView: WKWebView, stop urlSchemeTask: WKURLSchemeTask) {}

    private func mimeType(for ext: String) -> String {
        switch ext {
        case "html": return "text/html"
        case "css": return "text/css"
        case "js": return "application/javascript"
        case "json": return "application/json"
        case "svg": return "image/svg+xml"
        case "png": return "image/png"
        case "jpg", "jpeg": return "image/jpeg"
        case "webp": return "image/webp"
        default: return "application/octet-stream"
        }
    }
}

final class MainViewController: UIViewController, WKScriptMessageHandler, WKNavigationDelegate {
    private let library = LibraryManager()
    private var webView: WKWebView!
    private var isLightStatusBar = false
    private var otaVerifyTimer: Timer?

    override var preferredStatusBarStyle: UIStatusBarStyle {
        isLightStatusBar ? .darkContent : .lightContent
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = UIColor(red: 0.05, green: 0.05, blue: 0.07, alpha: 1.0)

        let config = WKWebViewConfiguration()
        config.allowsInlineMediaPlayback = true
        config.mediaTypesRequiringUserActionForPlayback = []
        config.setURLSchemeHandler(LocalAssetsSchemeHandler(ota: library.ota), forURLScheme: "appassets")

        let contentController = WKUserContentController()
        contentController.add(self, name: "nativeAudio")
        contentController.addUserScript(WKUserScript(
            source: Self.bridgeShimScript,
            injectionTime: .atDocumentStart,
            forMainFrameOnly: true
        ))
        config.userContentController = contentController

        webView = WKWebView(frame: .zero, configuration: config)
        webView.translatesAutoresizingMaskIntoConstraints = false
        webView.isOpaque = false
        webView.backgroundColor = view.backgroundColor
        webView.scrollView.backgroundColor = view.backgroundColor
        webView.scrollView.contentInsetAdjustmentBehavior = .never
        webView.navigationDelegate = self
        view.addSubview(webView)

        NSLayoutConstraint.activate([
            webView.topAnchor.constraint(equalTo: view.topAnchor),
            webView.bottomAnchor.constraint(equalTo: view.bottomAnchor),
            webView.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            webView.trailingAnchor.constraint(equalTo: view.trailingAnchor)
        ])

        library.onStateChanged = { [weak self] in
            self?.pushStateToWeb()
        }
        library.onPlaybackChanged = { [weak self] in
            self?.pushPlaybackToWeb()
        }
        library.onReloadWebView = { [weak self] in
            self?.loadAppUi()
        }

        loadAppUi()
    }

    private func loadAppUi() {
        scheduleOtaVerificationCheck()
        if let url = URL(string: "appassets://ui/index.html") {
            webView.load(URLRequest(url: url))
        }
    }

    private func scheduleOtaVerificationCheck() {
        otaVerifyTimer?.invalidate()
        otaVerifyTimer = nil
        guard library.ota.isPendingVerification else { return }
        otaVerifyTimer = Timer.scheduledTimer(withTimeInterval: OtaUpdater.verifyTimeoutSeconds, repeats: false) { [weak self] _ in
            guard let self = self else { return }
            if self.library.ota.isPendingVerification && self.library.ota.rollbackFailedBundle() {
                self.library.setToast("Giao diện OTA mới không phản hồi, đã tự động quay về bản trước.")
                self.loadAppUi()
            }
        }
    }

    func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
        pushStateToWeb()
    }

    func webView(
        _ webView: WKWebView,
        decidePolicyFor navigationAction: WKNavigationAction,
        decisionHandler: @escaping (WKNavigationActionPolicy) -> Void
    ) {
        guard navigationAction.targetFrame?.isMainFrame == true,
              let url = navigationAction.request.url,
              url.scheme == "appassets",
              url.host == "ui" else {
            decisionHandler(.cancel)
            return
        }
        decisionHandler(.allow)
    }

    private func pushStateToWeb() {
        let jsonStr = library.buildStateJson()
        DispatchQueue.global(qos: .userInitiated).async { [weak self] in
            guard let quotedData = try? JSONSerialization.data(withJSONObject: [jsonStr]),
                  let quotedArr = String(data: quotedData, encoding: .utf8) else { return }
            let js = "var __s = JSON.parse(\(quotedArr)[0]); if (window.__onLibrary) window.__onLibrary(__s); else if (window.__onNativeState) window.__onNativeState(__s);"
            DispatchQueue.main.async { [weak self] in
                self?.webView?.evaluateJavaScript(js, completionHandler: nil)
            }
        }
    }

    private func pushPlaybackToWeb() {
        let jsonStr = library.buildPlaybackJson()
        DispatchQueue.global(qos: .userInitiated).async { [weak self] in
            guard let quotedData = try? JSONSerialization.data(withJSONObject: [jsonStr]),
                  let quotedArr = String(data: quotedData, encoding: .utf8) else { return }
            let js = "window.__onPlayback && window.__onPlayback(JSON.parse(\(quotedArr)[0]));"
            DispatchQueue.main.async { [weak self] in
                self?.webView?.evaluateJavaScript(js, completionHandler: nil)
            }
        }
    }

    func userContentController(_ userContentController: WKUserContentController, didReceive message: WKScriptMessage) {
        guard message.frameInfo.isMainFrame,
              message.name == "nativeAudio",
              let body = message.body as? [String: Any],
              let method = body["method"] as? String else { return }
        let args = (body["args"] as? [Any]) ?? []

        switch method {
        case "requestState":
            otaVerifyTimer?.invalidate()
            otaVerifyTimer = nil
            library.ota.markCurrentBundleVerified()
            pushStateToWeb()
        case "clearToast": library.setToast(nil)
        case "selectPlaylist":
            if let id = args.first as? String { library.selectPlaylist(id) }
        case "importLink":
            if let url = args.first as? String { library.importLink(url) }
        case "syncPlaylist":
            if let id = args.first as? String { library.syncPlaylist(playlistId: id) }
        case "pauseSync": library.pauseSync()
        case "resumeSync": library.resumeSync(playlistId: args.first as? String)
        case "deletePlaylist":
            if let id = args.first as? String { library.deletePlaylist(id) }
        case "createPlaylist":
            if let title = args.first as? String { library.createCustomPlaylist(title) }
        case "renamePlaylist":
            if let id = args[safe: 0] as? String, let title = args[safe: 1] as? String {
                library.renamePlaylist(id, title)
            }
        case "addTrackToPlaylist":
            if let trackId = args[safe: 0] as? String, let playlistId = args[safe: 1] as? String {
                library.addTrackToPlaylist(trackId, playlistId)
            }
        case "moveTrackInPlaylist":
            if let playlistId = args[safe: 0] as? String,
               let fromIdx = args[safe: 1] as? NSNumber,
               let toIdx = args[safe: 2] as? NSNumber {
                library.moveTrackInPlaylist(playlistId, fromIndex: fromIdx.intValue, toIndex: toIdx.intValue)
            }
        case "removeTrackFromPlaylist":
            if let trackId = args.first as? String { library.removeTrackFromPlaylist(trackId) }
        case "searchOnline":
            if let query = args.first as? String { library.searchOnline(query) }
        case "fetchSearchSuggestions":
            if let query = args.first as? String { library.fetchSearchSuggestions(query) }
        case "clearSearchResults": library.clearSearchResults()
        case "playOnlineSearchResult":
            if let videoId = args[safe: 0] as? String,
               let title = args[safe: 1] as? String,
               let artist = args[safe: 2] as? String {
                let duration = (args[safe: 3] as? NSNumber)?.intValue ?? 0
                let thumb = (args[safe: 4] as? String).flatMap { $0.isEmpty ? nil : $0 }
                library.playOnlineSearchResult(videoId: videoId, title: title, artist: artist, durationSec: duration, thumbnailUrl: thumb)
            }
        case "saveOnlineTrack":
            if let videoId = args[safe: 0] as? String,
               let title = args[safe: 1] as? String,
               let artist = args[safe: 2] as? String {
                let duration = (args[safe: 3] as? NSNumber)?.intValue ?? 0
                let thumb = (args[safe: 4] as? String).flatMap { $0.isEmpty ? nil : $0 }
                let target = (args[safe: 5] as? String).flatMap { $0.isEmpty ? nil : $0 }
                let download = (args[safe: 6] as? Bool) ?? false
                library.saveOnlineTrack(videoId: videoId, title: title, artist: artist, durationSec: duration, thumbnailUrl: thumb, targetPlaylistId: target, downloadNow: download)
            }
        case "toggleFavoriteOnline":
            if let videoId = args[safe: 0] as? String,
               let title = args[safe: 1] as? String,
               let artist = args[safe: 2] as? String {
                let duration = (args[safe: 3] as? NSNumber)?.intValue ?? 0
                let thumb = (args[safe: 4] as? String).flatMap { $0.isEmpty ? nil : $0 }
                library.toggleFavoriteOnline(videoId: videoId, title: title, artist: artist, durationSec: duration, thumbnailUrl: thumb)
            }
        case "recacheTrack":
            if let id = args.first as? String { library.recacheTrack(id) }
        case "removeTrackCache":
            if let id = args.first as? String { library.removeTrackCache(id) }
        case "playTrack":
            if let tid = args[safe: 0] as? String, let pid = args[safe: 1] as? String {
                library.playTrack(trackId: tid, playlistId: pid)
            }
        case "playAll":
            if let pid = args[safe: 0] as? String {
                let shuffle = (args[safe: 1] as? Bool) ?? false
                library.playAll(playlistId: pid, useSmartShuffle: shuffle)
            }
        case "playNextInQueue":
            if let tid = args.first as? String { library.playNextInQueue(tid) }
        case "togglePlayPause": library.player.togglePlayPause()
        case "skipNext": library.player.skipNext()
        case "skipPrevious": library.player.skipPrevious()
        case "seekTo":
            if let num = args.first as? NSNumber { library.player.seekTo(positionMs: num.int64Value) }
        case "toggleSmartShuffle": library.player.toggleSmartShuffle()
        case "toggleFavorite":
            if let tid = args.first as? String { library.toggleFavorite(tid) }
        case "playCollection":
            if let kind = args[safe: 0] as? String {
                let startId = args[safe: 1] as? String
                let shuffle = (args[safe: 2] as? Bool) ?? false
                library.playCollection(kind: kind, startTrackId: startId, useSmartShuffle: shuffle)
            }
        case "jumpToQueueIndex":
            if let idx = args.first as? NSNumber { library.player.jumpToQueueIndex(idx.intValue) }
        case "removeFromQueue":
            if let idx = args.first as? NSNumber { library.player.removeFromQueue(idx.intValue) }
        case "moveQueueItem":
            if let f = args[safe: 0] as? NSNumber, let t = args[safe: 1] as? NSNumber {
                library.player.moveQueueItem(from: f.intValue, to: t.intValue)
            }
        case "clearUpcomingQueue": library.player.clearUpcomingQueue()
        case "haptic":
            let kind = (args.first as? String) ?? "light"
            triggerHaptic(kind)
        case "setSystemTheme":
            if let hex = args[safe: 0] as? String {
                let isLight = (args[safe: 1] as? Bool) ?? false
                applySystemTheme(hex: hex, isLight: isLight)
            }
        case "cycleRepeatMode": library.player.cycleRepeatMode()
        case "setPlaybackSpeed":
            if let sp = args.first as? NSNumber { library.player.setPlaybackSpeed(sp.floatValue) }
        case "setCrossfadeSeconds":
            if let seconds = args.first as? NSNumber { library.player.setCrossfadeSeconds(seconds.intValue) }
        case "setSleepTimer":
            if let mode = args.first as? String { library.player.setSleepTimer(mode: mode) }
        case "setAudioQuality":
            if let pref = args.first as? String { library.setAudioQuality(pref) }
        case "setOtaUrl":
            if let url = args.first as? String { library.setOtaUrl(url) }
        case "checkAndApplyOta": library.checkAndApplyOta()
        case "resetUiToBundled": library.resetUiToBundled()
        default:
            break
        }
    }

    private func triggerHaptic(_ kind: String) {
        switch kind {
        case "confirm":
            UINotificationFeedbackGenerator().notificationOccurred(.success)
        case "heavy":
            UIImpactFeedbackGenerator(style: .medium).impactOccurred()
        default:
            UIImpactFeedbackGenerator(style: .light).impactOccurred()
        }
    }

    private func applySystemTheme(hex: String, isLight: Bool) {
        isLightStatusBar = isLight
        if let color = UIColor(hexString: hex) {
            view.backgroundColor = color
            webView.backgroundColor = color
            webView.scrollView.backgroundColor = color
        }
        setNeedsStatusBarAppearanceUpdate()
    }

    private static let bridgeShimScript = """
    (function() {
      const methods = [
        'requestState','clearToast','selectPlaylist','importLink','syncPlaylist','pauseSync','resumeSync',
        'deletePlaylist','createPlaylist','renamePlaylist','addTrackToPlaylist','moveTrackInPlaylist','removeTrackFromPlaylist',
        'searchOnline','fetchSearchSuggestions','clearSearchResults','playOnlineSearchResult','saveOnlineTrack','toggleFavoriteOnline',
        'recacheTrack','removeTrackCache','playTrack','playAll','playNextInQueue',
        'togglePlayPause','skipNext','skipPrevious','seekTo','toggleSmartShuffle','toggleFavorite',
        'playCollection','jumpToQueueIndex','removeFromQueue','moveQueueItem','clearUpcomingQueue',
        'haptic','setSystemTheme','cycleRepeatMode','setPlaybackSpeed','setCrossfadeSeconds','setSleepTimer','setDspEnabled',
        'applyEqPreset','setEqBand','setBassBoost','setLoudnessGain','setAudioQuality','setOtaUrl',
        'checkAndApplyOta','resetUiToBundled'
      ];
      const bridge = {};
      methods.forEach(function(m) {
        bridge[m] = function() {
          window.webkit.messageHandlers.nativeAudio.postMessage({
            method: m,
            args: Array.prototype.slice.call(arguments)
          });
        };
      });
      bridge.platform = 'ios';
      window.NativeAudio = bridge;
    })();
    """
}

private extension Array {
    subscript(safe index: Int) -> Element? {
        indices.contains(index) ? self[index] : nil
    }
}

private extension UIColor {
    convenience init?(hexString: String) {
        var hex = hexString.trimmingCharacters(in: .whitespacesAndNewlines)
        if hex.hasPrefix("#") { hex.removeFirst() }
        guard hex.count == 6, let val = UInt64(hex, radix: 16) else { return nil }
        self.init(
            red: CGFloat((val >> 16) & 0xFF) / 255.0,
            green: CGFloat((val >> 8) & 0xFF) / 255.0,
            blue: CGFloat(val & 0xFF) / 255.0,
            alpha: 1.0
        )
    }
}
