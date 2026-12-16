import Foundation
import AVFoundation
import MediaPlayer
import UIKit

enum RepeatMode: String {
    case OFF
    case ALL
    case ONE
}

final class AudioPlayerEngine: NSObject {
    var onStateChanged: (() -> Void)?
    var onPlaybackTick: (() -> Void)?
    var onTrackPlayed: ((String) -> Void)?
    var onToast: ((String) -> Void)?

    private var player: AVPlayer = AVPlayer()
    private var timeObserver: Any?
    private var endObserver: NSObjectProtocol?
    private var interruptionObserver: NSObjectProtocol?
    private var routeChangeObserver: NSObjectProtocol?
    private var wasPlayingBeforeInterruption: Bool = false

    private(set) var queue: [TrackItem] = []
    private var originalQueue: [TrackItem] = []
    private(set) var currentIndex: Int = -1
    private(set) var isPlaying: Bool = false
    private(set) var positionMs: Int64 = 0
    private(set) var durationMs: Int64 = 0
    private(set) var smartShuffle: Bool = false
    private(set) var repeatMode: RepeatMode = .OFF
    private(set) var speed: Float = 1.0
    private(set) var sleepMode: String = "OFF"
    private(set) var sleepRemainingSec: Int = 0
    private(set) var crossfadeSeconds: Int = 0

    private var sleepTimer: Timer?
    private var currentQuality: AudioQualityPref = .ORIGINAL

    override init() {
        super.init()
        crossfadeSeconds = min(12, max(0, UserDefaults.standard.integer(forKey: "109hz_crossfade_seconds")))
        if let savedRepeat = UserDefaults.standard.string(forKey: "109hz_repeat_mode"),
           let parsedRepeat = RepeatMode(rawValue: savedRepeat) {
            repeatMode = parsedRepeat
        }
        let savedSpeed = UserDefaults.standard.float(forKey: "109hz_playback_speed")
        if savedSpeed >= 0.5 && savedSpeed <= 2.0 {
            speed = savedSpeed
        }
        configureAudioSession()
        observeAudioSessionNotifications()
        configureRemoteCommands()
        attachTimeObserver()
    }

    deinit {
        if let obs = timeObserver {
            player.removeTimeObserver(obs)
        }
        if let end = endObserver {
            NotificationCenter.default.removeObserver(end)
        }
        if let interruption = interruptionObserver {
            NotificationCenter.default.removeObserver(interruption)
        }
        if let route = routeChangeObserver {
            NotificationCenter.default.removeObserver(route)
        }
        sleepTimer?.invalidate()
    }

    var currentTrack: TrackItem? {
        guard currentIndex >= 0 && currentIndex < queue.count else { return nil }
        return queue[currentIndex]
    }

    func setQuality(_ q: AudioQualityPref) {
        currentQuality = q
    }

    func setCrossfadeSeconds(_ seconds: Int) {
        crossfadeSeconds = min(12, max(0, seconds))
        UserDefaults.standard.set(crossfadeSeconds, forKey: "109hz_crossfade_seconds")
        if crossfadeSeconds == 0 { player.volume = 1 }
        onStateChanged?()
    }

    private func applyCrossfadeEnvelope(position: Double, duration: Double) {
        let fade = Double(crossfadeSeconds)
        guard fade > 0, duration > fade * 2, position.isFinite else {
            player.volume = 1
            return
        }
        let remaining = duration - position
        let gain = min(1, max(0, min(position / fade, remaining / fade)))
        player.volume = Float(gain)
    }

    private func configureAudioSession() {
        do {
            let session = AVAudioSession.sharedInstance()
            try session.setCategory(.playback, mode: .default, options: [])
            try session.setActive(true)
        } catch {
            print("[109Hz] AVAudioSession error: \(error)")
        }
    }

    private func observeAudioSessionNotifications() {
        let nc = NotificationCenter.default
        interruptionObserver = nc.addObserver(
            forName: AVAudioSession.interruptionNotification,
            object: AVAudioSession.sharedInstance(),
            queue: .main
        ) { [weak self] note in
            self?.handleAudioInterruption(note)
        }
        routeChangeObserver = nc.addObserver(
            forName: AVAudioSession.routeChangeNotification,
            object: AVAudioSession.sharedInstance(),
            queue: .main
        ) { [weak self] note in
            self?.handleAudioRouteChange(note)
        }
    }

    private func handleAudioInterruption(_ note: Notification) {
        guard let info = note.userInfo,
              let rawType = info[AVAudioSessionInterruptionTypeKey] as? UInt,
              let type = AVAudioSession.InterruptionType(rawValue: rawType) else { return }
        switch type {
        case .began:
            wasPlayingBeforeInterruption = isPlaying || player.timeControlStatus == .playing
            if wasPlayingBeforeInterruption {
                pause()
            }
        case .ended:
            let rawOpts = (info[AVAudioSessionInterruptionOptionKey] as? UInt) ?? 0
            let opts = AVAudioSession.InterruptionOptions(rawValue: rawOpts)
            if wasPlayingBeforeInterruption && opts.contains(.shouldResume) {
                resume()
            }
            wasPlayingBeforeInterruption = false
        @unknown default:
            break
        }
    }

    private func handleAudioRouteChange(_ note: Notification) {
        guard let info = note.userInfo,
              let rawReason = info[AVAudioSessionRouteChangeReasonKey] as? UInt,
              let reason = AVAudioSession.RouteChangeReason(rawValue: rawReason) else { return }
        if reason == .oldDeviceUnavailable && (isPlaying || player.timeControlStatus == .playing) {
            pause()
        }
    }

    private func configureRemoteCommands() {
        let center = MPRemoteCommandCenter.shared()
        center.playCommand.isEnabled = true
        center.pauseCommand.isEnabled = true
        center.togglePlayPauseCommand.isEnabled = true
        center.nextTrackCommand.isEnabled = true
        center.previousTrackCommand.isEnabled = true
        center.changePlaybackPositionCommand.isEnabled = true

        center.playCommand.addTarget { [weak self] _ in
            self?.resume()
            return .success
        }
        center.pauseCommand.addTarget { [weak self] _ in
            self?.pause()
            return .success
        }
        center.togglePlayPauseCommand.addTarget { [weak self] _ in
            self?.togglePlayPause()
            return .success
        }
        center.nextTrackCommand.addTarget { [weak self] _ in
            self?.skipNext()
            return .success
        }
        center.previousTrackCommand.addTarget { [weak self] _ in
            self?.skipPrevious()
            return .success
        }
        center.changePlaybackPositionCommand.addTarget { [weak self] event in
            guard let ev = event as? MPChangePlaybackPositionCommandEvent else { return .commandFailed }
            self?.seekTo(positionMs: Int64(ev.positionTime * 1000))
            return .success
        }
    }

    private func attachTimeObserver() {
        let interval = CMTime(seconds: 0.5, preferredTimescale: CMTimeScale(NSEC_PER_SEC))
        timeObserver = player.addPeriodicTimeObserver(forInterval: interval, queue: .main) { [weak self] time in
            guard let self = self else { return }
            let playingNow = (self.player.timeControlStatus == .playing)
            let stateFlipped = (playingNow != self.isPlaying)
            if !playingNow && !stateFlipped {
                return
            }
            let pos = CMTimeGetSeconds(time)
            if pos.isFinite && pos >= 0 {
                self.positionMs = Int64(pos * 1000)
            }
            if let item = self.player.currentItem {
                let dur = CMTimeGetSeconds(item.duration)
                if dur.isFinite && dur > 0 {
                    self.durationMs = Int64(dur * 1000)
                    self.applyCrossfadeEnvelope(position: pos, duration: dur)
                }
            }
            if stateFlipped {
                self.isPlaying = playingNow
            }
            self.updateNowPlayingInfo()
            if let tick = self.onPlaybackTick {
                tick()
            } else {
                self.onStateChanged?()
            }
        }
    }

    func setQueueAndPlay(tracks: [TrackItem], startIndex: Int?, shuffle: Bool) {
        guard !tracks.isEmpty else { return }
        originalQueue = tracks
        smartShuffle = shuffle
        if shuffle {
            let pin = startIndex ?? Int.random(in: 0..<tracks.count)
            queue = buildSmartShuffled(tracks: tracks, pinnedIndex: pin)
            currentIndex = 0
        } else {
            queue = tracks
            currentIndex = max(0, min(startIndex ?? 0, tracks.count - 1))
        }
        playCurrentIndex()
    }

    func updateTrackMetadata(_ updated: TrackItem) {
        for i in 0..<queue.count where queue[i].id == updated.id {
            queue[i] = updated
        }
        onStateChanged?()
    }

    func insertPlayNext(_ track: TrackItem) {
        if queue.isEmpty {
            queue = [track]
            currentIndex = 0
            playCurrentIndex()
            return
        }
        let insertIdx = min(currentIndex + 1, queue.count)
        queue.insert(track, at: insertIdx)
        onStateChanged?()
    }

    func jumpToQueueIndex(_ idx: Int) {
        guard idx >= 0 && idx < queue.count else { return }
        currentIndex = idx
        playCurrentIndex()
    }

    func removeFromQueue(_ idx: Int) {
        guard idx >= 0 && idx < queue.count else { return }
        if idx == currentIndex {
            queue.remove(at: idx)
            if queue.isEmpty {
                stop()
            } else {
                currentIndex = min(idx, queue.count - 1)
                playCurrentIndex()
            }
        } else {
            queue.remove(at: idx)
            if idx < currentIndex { currentIndex -= 1 }
            onStateChanged?()
        }
    }

    func removeTrackFromQueue(trackId: String) {
        guard let index = queue.firstIndex(where: { $0.id == trackId }) else { return }
        removeFromQueue(index)
    }

    func moveQueueItem(from: Int, to: Int) {
        guard from >= 0 && from < queue.count && to >= 0 && to < queue.count && from != to else { return }
        let item = queue.remove(at: from)
        queue.insert(item, at: to)
        if currentIndex == from {
            currentIndex = to
        } else if from < currentIndex && to >= currentIndex {
            currentIndex -= 1
        } else if from > currentIndex && to <= currentIndex {
            currentIndex += 1
        }
        onStateChanged?()
    }

    func clearUpcomingQueue() {
        guard currentIndex >= 0 && currentIndex < queue.count else { return }
        queue = Array(queue.prefix(currentIndex + 1))
        onStateChanged?()
    }

    private func playCurrentIndex() {
        guard let track = currentTrack else { return }
        positionMs = 0
        durationMs = Int64(track.durationSec) * 1000
        onTrackPlayed?(track.id)

        // Check local offline file first
        if track.cacheState == .CACHED,
           let fileName = track.localAudioFile {
            let localUrl = AppPaths.audioCacheDir.appendingPathComponent(fileName)
            if FileManager.default.fileExists(atPath: localUrl.path) {
                startPlayback(url: localUrl, track: track)
                return
            }
        }

        // Fallback: stream online via YouTubeClient
        Task { [weak self] in
            guard let self = self else { return }
            do {
                let resolved = try await YouTubeClient.shared.resolveAudioStream(
                    videoId: track.videoId,
                    quality: self.currentQuality
                )
                await MainActor.run {
                    guard self.currentTrack?.id == track.id else { return }
                    self.startPlayback(url: resolved.url, track: track)
                }
            } catch {
                await MainActor.run {
                    self.onToast?("Không phát được bài: \(error.localizedDescription)")
                    self.isPlaying = false
                    self.onStateChanged?()
                }
            }
        }
    }

    private func startPlayback(url: URL, track: TrackItem) {
        if let end = endObserver {
            NotificationCenter.default.removeObserver(end)
            endObserver = nil
        }
        let item = AVPlayerItem(url: url)
        endObserver = NotificationCenter.default.addObserver(
            forName: .AVPlayerItemDidPlayToEndTime,
            object: item,
            queue: .main
        ) { [weak self] _ in
            self?.handleTrackEnded()
        }
        configureAudioSession()
        player.volume = crossfadeSeconds > 0 ? 0 : 1
        player.replaceCurrentItem(with: item)
        player.play()
        if speed != 1.0 {
            player.rate = speed
        }
        isPlaying = true
        updateNowPlayingInfo()
        onStateChanged?()
    }

    private func handleTrackEnded() {
        if sleepMode == "END_OF_TRACK" {
            sleepMode = "OFF"
            sleepRemainingSec = 0
            pause()
            onToast?("Đã tạm dừng theo hẹn giờ hết bài.")
            return
        }
        if repeatMode == .ONE {
            seekTo(positionMs: 0)
            resume()
            return
        }
        if currentIndex + 1 < queue.count {
            currentIndex += 1
            playCurrentIndex()
        } else if repeatMode == .ALL && !queue.isEmpty {
            currentIndex = 0
            playCurrentIndex()
        } else {
            isPlaying = false
            onStateChanged?()
        }
    }

    func togglePlayPause() {
        if player.currentItem == nil {
            if !queue.isEmpty {
                currentIndex = max(0, currentIndex)
                playCurrentIndex()
            }
            return
        }
        if isPlaying || player.timeControlStatus == .playing {
            pause()
        } else {
            resume()
        }
    }

    func pause() {
        player.pause()
        isPlaying = false
        updateNowPlayingInfo()
        onStateChanged?()
    }

    func resume() {
        configureAudioSession()
        player.play()
        if speed != 1.0 { player.rate = speed }
        isPlaying = true
        updateNowPlayingInfo()
        onStateChanged?()
    }

    func stop() {
        player.pause()
        player.replaceCurrentItem(with: nil)
        queue = []
        currentIndex = -1
        isPlaying = false
        positionMs = 0
        durationMs = 0
        MPNowPlayingInfoCenter.default().nowPlayingInfo = nil
        onStateChanged?()
    }

    func skipNext() {
        guard !queue.isEmpty else { return }
        if currentIndex + 1 < queue.count {
            currentIndex += 1
            playCurrentIndex()
        } else if repeatMode == .ALL {
            currentIndex = 0
            playCurrentIndex()
        }
    }

    func skipPrevious() {
        guard !queue.isEmpty else { return }
        if positionMs > 3000 {
            seekTo(positionMs: 0)
            return
        }
        if currentIndex > 0 {
            currentIndex -= 1
            playCurrentIndex()
        } else if repeatMode == .ALL {
            currentIndex = queue.count - 1
            playCurrentIndex()
        } else {
            seekTo(positionMs: 0)
        }
    }

    func seekTo(positionMs: Int64) {
        let clamped = max(0, positionMs)
        let target = CMTime(seconds: Double(clamped) / 1000.0, preferredTimescale: 1000)
        player.seek(to: target)
        self.positionMs = clamped
        updateNowPlayingInfo()
        onStateChanged?()
    }

    func toggleSmartShuffle() {
        smartShuffle.toggle()
        if smartShuffle {
            if originalQueue.isEmpty {
                originalQueue = queue
            }
            if queue.count > 1, let cur = currentTrack {
                let rest = queue.enumerated().filter { $0.offset != currentIndex }.map { $0.element }
                queue = [cur] + buildSmartShuffled(tracks: rest, pinnedIndex: nil)
                currentIndex = 0
            }
        } else if !originalQueue.isEmpty {
            let currentId = currentTrack?.id
            queue = originalQueue
            if let cid = currentId, let idx = queue.firstIndex(where: { $0.id == cid }) {
                currentIndex = idx
            } else {
                currentIndex = min(max(0, currentIndex), max(0, queue.count - 1))
            }
        }
        onStateChanged?()
    }

    func cycleRepeatMode() {
        switch repeatMode {
        case .OFF: repeatMode = .ALL
        case .ALL: repeatMode = .ONE
        case .ONE: repeatMode = .OFF
        }
        UserDefaults.standard.set(repeatMode.rawValue, forKey: "109hz_repeat_mode")
        onStateChanged?()
    }

    func setPlaybackSpeed(_ newSpeed: Float) {
        speed = max(0.5, min(2.0, newSpeed))
        UserDefaults.standard.set(speed, forKey: "109hz_playback_speed")
        if isPlaying {
            player.rate = speed
        }
        updateNowPlayingInfo()
        onStateChanged?()
    }

    func setSleepTimer(mode: String) {
        sleepTimer?.invalidate()
        sleepTimer = nil
        sleepMode = mode
        switch mode {
        case "15M": sleepRemainingSec = 15 * 60
        case "30M": sleepRemainingSec = 30 * 60
        case "60M": sleepRemainingSec = 60 * 60
        default: sleepRemainingSec = 0
        }
        if sleepRemainingSec > 0 {
            sleepTimer = Timer.scheduledTimer(withTimeInterval: 1.0, repeats: true) { [weak self] t in
                guard let self = self else { t.invalidate(); return }
                self.sleepRemainingSec -= 1
                if self.sleepRemainingSec <= 0 {
                    t.invalidate()
                    self.sleepTimer = nil
                    self.sleepMode = "OFF"
                    self.pause()
                    self.onToast?("Đã tạm dừng nhạc theo hẹn giờ ngủ.")
                }
                self.onStateChanged?()
            }
        }
        onStateChanged?()
    }

    private func buildSmartShuffled(tracks: [TrackItem], pinnedIndex: Int?) -> [TrackItem] {
        var pool = tracks
        var result: [TrackItem] = []
        if let pin = pinnedIndex, pin >= 0 && pin < pool.count {
            result.append(pool.remove(at: pin))
        }
        pool.shuffle()
        while !pool.isEmpty {
            let lastArtist = result.last?.artist.lowercased()
            if let idx = pool.firstIndex(where: { $0.artist.lowercased() != lastArtist }) {
                result.append(pool.remove(at: idx))
            } else {
                result.append(pool.removeFirst())
            }
        }
        return result
    }

    private func updateNowPlayingInfo() {
        guard let track = currentTrack else { return }
        var info: [String: Any] = [
            MPMediaItemPropertyTitle: track.title,
            MPMediaItemPropertyArtist: track.artist,
            MPMediaItemPropertyPlaybackDuration: Double(durationMs) / 1000.0,
            MPNowPlayingInfoPropertyElapsedPlaybackTime: Double(positionMs) / 1000.0,
            MPNowPlayingInfoPropertyPlaybackRate: isPlaying ? Double(speed) : 0.0
        ]
        if let thumbFile = track.localThumbFile {
            let path = AppPaths.thumbCacheDir.appendingPathComponent(thumbFile).path
            if let img = UIImage(contentsOfFile: path) {
                info[MPMediaItemPropertyArtwork] = MPMediaItemArtwork(boundsSize: img.size) { _ in img }
            }
        }
        MPNowPlayingInfoCenter.default().nowPlayingInfo = info
    }
}
