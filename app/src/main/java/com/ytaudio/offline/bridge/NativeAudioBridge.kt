package com.ytaudio.offline.bridge

import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.view.HapticFeedbackConstants
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import com.ytaudio.offline.App
import com.ytaudio.offline.audio.SmartShuffleEngine
import com.ytaudio.offline.data.model.CacheState
import com.ytaudio.offline.data.model.PlaylistEntity
import com.ytaudio.offline.data.model.TrackEntity
import com.ytaudio.offline.data.network.AudioQualityPref
import com.ytaudio.offline.data.network.ResolvedPlaylist
import com.ytaudio.offline.data.network.ResolvedTrack
import com.ytaudio.offline.data.network.YouTubeExtractor
import com.ytaudio.offline.ota.ApkSelfUpdater
import com.ytaudio.offline.ota.AppUpdateState
import com.ytaudio.offline.ota.OtaState
import com.ytaudio.offline.service.OfflineSyncService
import com.ytaudio.offline.service.PlaybackService
import com.ytaudio.offline.service.SyncStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class NativeAudioBridge(
    private val context: Context,
    private val webView: WebView,
    private val onReloadWebUi: () -> Unit,
    private val onRequestNotificationPermission: () -> Unit,
    private val onRequestLocalAudioImport: () -> Unit = {},
    private val onApplySystemTheme: (String, Boolean) -> Unit = { _, _ -> }
) {
    private val app = context.applicationContext as App
    private val repo = app.repository
    private val effects = app.audioEffects
    private val ota = app.otaUpdater
    private val apkUpdater = ApkSelfUpdater.getInstance(app)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val selectedPlaylistId = MutableStateFlow<String?>(null)
    private val isImporting = MutableStateFlow(false)
    private val toastMessage = MutableStateFlow<String?>(null)
    private val qualityPref = MutableStateFlow(repo.getQualityPref())
    private val pendingImportFlow = MutableStateFlow<ResolvedPlaylist?>(null)
    private val searchResults = MutableStateFlow<List<ResolvedTrack>>(emptyList())
    private val searchSuggestions = MutableStateFlow<List<String>>(emptyList())
    private val isSearching = MutableStateFlow(false)

    private var searchJob: Job? = null
    private var suggestJob: Job? = null

    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var controller: MediaController? = null
    private var pendingControllerWaiter: CompletableDeferred<MediaController?>? = null
    private var pendingPlayJob: Job? = null
    private var lastPlaylists: List<PlaylistEntity> = emptyList()
    private var lastTracks: List<TrackEntity> = emptyList()
    private var lastReportedPlaybackError: String? = null
    private val serializer = BridgeStateSerializer()

    @JavascriptInterface
    fun exportLibraryBackup(): String =
        serializer.exportLibraryBackupJson(lastPlaylists, lastTracks)

    @JavascriptInterface
    fun restoreLibraryBackup(raw: String) {
        if (raw.length > 10_000_000) { toastMessage.value = "File sao lưu quá lớn."; return }
        scope.launch(Dispatchers.IO) {
            runCatching {
                val (playlistCount, trackCount) = repo.restoreLibraryBackup(raw)
                toastMessage.value = "Đã khôi phục $playlistCount playlist và $trackCount bài hát."
            }.onFailure { toastMessage.value = "Không thể khôi phục: ${it.message ?: "file không hợp lệ"}" }
        }
    }

    @JavascriptInterface
    fun pickLocalAudio() = onRequestLocalAudioImport()

    fun importLocalAudioUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            val count = LocalAudioImporter.importUris(app, uris) { err ->
                toastMessage.value = err
            }
            if (count > 0) {
                toastMessage.value = "Đã nhập $count bài nhạc từ thiết bị."
            }
        }
    }

    init {
        connectController()
        observeStateForJs()
        scope.launch {
            ota.checkAvailableSilently()
        }
        scope.launch {
            apkUpdater.checkSilently()
        }
    }

    private fun connectController() {
        val waiter = CompletableDeferred<MediaController?>()
        pendingControllerWaiter = waiter
        controllerFuture?.let { MediaController.releaseFuture(it) }
        val token = SessionToken(app, ComponentName(app, PlaybackService::class.java))
        val future = MediaController.Builder(app, token).buildAsync()
        controllerFuture = future
        future.addListener({
            val connected = runCatching { future.get() }.getOrNull()
            controller = connected
            waiter.complete(connected)
            if (connected != null) {
                if (selectedPlaylistId.value == null) {
                    val savedPlId = app.getSharedPreferences("yt_playback_prefs", Context.MODE_PRIVATE)
                        .getString("last_playlist_id", null)
                    if (!savedPlId.isNullOrBlank()) {
                        selectedPlaylistId.value = savedPlId
                    }
                }
                sendSessionCommand(connected, PlaybackService.CMD_RESTORE_SESSION)
            }
        }, ContextCompat.getMainExecutor(app))
    }

    private fun sendSessionCommand(ctrl: MediaController, action: String, args: Bundle = Bundle.EMPTY) {
        if (!ctrl.isConnected) return
        runCatching {
            ctrl.sendCustomCommand(SessionCommand(action, Bundle.EMPTY), args)
        }
    }

    private suspend fun ensureController(): MediaController? {
        controller?.takeIf { it.isConnected }?.let { return it }
        val inFlight = pendingControllerWaiter?.takeIf { !it.isCompleted }
        if (inFlight != null) {
            return withTimeoutOrNull(4_000L) { inFlight.await() }?.takeIf { it.isConnected }
        }
        connectController()
        val waiter = pendingControllerWaiter ?: return null
        return withTimeoutOrNull(4_000L) { waiter.await() }?.takeIf { it.isConnected }
    }

    private fun observeStateForJs() {
        // Channel 1: Library & metadata — only fires when library/sync/dsp/ota/search changes, builds JSON off main thread
        scope.launch {
            val searchFlow = combine(searchResults, isSearching, searchSuggestions) { sr, searching, suggestions ->
                Triple(sr, searching, suggestions)
            }
            val updatesAndImportFlow = combine(ota.state, apkUpdater.state, pendingImportFlow) { otaSt, apkSt, pending ->
                Triple(otaSt, apkSt, pending)
            }
            combine(
                repo.observePlaylists(),
                repo.observeAllTracks(),
                selectedPlaylistId,
                OfflineSyncService.syncState,
                effects.state,
                updatesAndImportFlow,
                isImporting,
                toastMessage,
                qualityPref,
                searchFlow
            ) { values ->
                @Suppress("UNCHECKED_CAST")
                val playlists = values[0] as List<PlaylistEntity>
                @Suppress("UNCHECKED_CAST")
                val allTracks = values[1] as List<TrackEntity>
                val selPlId = values[2] as String?
                val sync = values[3] as SyncStatus
                val dsp = values[4] as com.ytaudio.offline.audio.DspState
                @Suppress("UNCHECKED_CAST")
                val updatesTriple = values[5] as Triple<OtaState, AppUpdateState, ResolvedPlaylist?>
                val otaState = updatesTriple.first
                val appUpdateState = updatesTriple.second
                val pendingImport = updatesTriple.third
                val importing = values[6] as Boolean
                val toast = values[7] as String?
                val quality = values[8] as AudioQualityPref
                @Suppress("UNCHECKED_CAST")
                val searchTriple = values[9] as Triple<List<ResolvedTrack>, Boolean, List<String>>

                lastPlaylists = playlists
                lastTracks = allTracks
                serializer.clearThumbCache()

                val queueSnapshot = captureQueueSnapshot()
                val playback = PlaybackService.snapshot.value
                withContext(Dispatchers.Default) {
                    serializer.buildStateJson(
                        playlists = playlists,
                        allTracks = allTracks,
                        selPlId = selPlId,
                        sync = sync,
                        playback = playback,
                        dsp = dsp,
                        otaState = otaState,
                        importing = importing,
                        toast = toast,
                        quality = quality,
                        cacheBytes = repo.cacheManager.totalCacheBytes(),
                        sr = searchTriple.first,
                        searching = searchTriple.second,
                        searchSuggestions = searchTriple.third,
                        queueSnapshot = queueSnapshot,
                        appUpdateJson = appUpdateState.toJson(),
                        pendingImport = pendingImport
                    )
                }
            }.collect { jsonStr ->
                pushLibraryToWeb(jsonStr)
            }
        }

        // Channel 2: Lightweight playback ticks (position / playing state) — never rebuilds library JSON
        scope.launch {
            PlaybackService.snapshot.collect { playback ->
                if (!playback.lastError.isNullOrBlank() && playback.lastError != lastReportedPlaybackError) {
                    lastReportedPlaybackError = playback.lastError
                    toastMessage.value = "Lỗi phát nhạc: ${playback.lastError}"
                } else if (playback.lastError == null) {
                    lastReportedPlaybackError = null
                }
                val tracksRef = lastTracks
                val jsonStr = withContext(Dispatchers.Default) {
                    serializer.buildPlaybackJson(playback, tracksRef)
                }
                pushPlaybackToWeb(jsonStr)
            }
        }
    }

    private fun captureQueueSnapshot(): QueueSnapshot {
        val ctrl = controller?.takeIf { it.isConnected } ?: return QueueSnapshot(emptyList(), -1)
        val curIdx = ctrl.currentMediaItemIndex
        val count = ctrl.mediaItemCount.coerceAtMost(200)
        val list = ArrayList<JSONObject>(count)
        for (i in 0 until count) {
            val item = ctrl.getMediaItemAt(i)
            val extras = item.mediaMetadata.extras
            list.add(
                JSONObject()
                    .put("index", i)
                    .put("trackId", item.mediaId)
                    .put("title", item.mediaMetadata.title?.toString().orEmpty())
                    .put("artist", item.mediaMetadata.artist?.toString().orEmpty())
                    .put("thumbnail", extras?.getString("thumb_url") ?: JSONObject.NULL)
                    .put("isOffline", extras?.getBoolean("is_offline", false) ?: false)
                    .put("isCurrent", i == curIdx)
            )
        }
        return QueueSnapshot(list, curIdx)
    }

    private fun pushLibraryToWeb(jsonStr: String) {
        val quoted = JSONObject.quote(jsonStr)
        val js = "var __s = JSON.parse($quoted); if (window.__onLibrary) window.__onLibrary(__s); else if (window.__onNativeState) window.__onNativeState(__s);"
        webView.post {
            webView.evaluateJavascript(js, null)
        }
    }

    private fun pushPlaybackToWeb(jsonStr: String) {
        val quoted = JSONObject.quote(jsonStr)
        val js = "window.__onPlayback && window.__onPlayback(JSON.parse($quoted));"
        webView.post {
            webView.evaluateJavascript(js, null)
        }
    }

    private fun pushStateToWeb(jsonStr: String) {
        val js = "window.__onNativeState && window.__onNativeState(JSON.parse(${JSONObject.quote(jsonStr)}));"
        webView.post {
            webView.evaluateJavascript(js, null)
        }
    }

    @JavascriptInterface
    fun requestState() {
        ota.markCurrentBundleVerified()
        pushCurrentState()
    }

    fun pushCurrentState() {
        scope.launch {
            val qSnap = captureQueueSnapshot()
            val playlists = lastPlaylists
            val tracks = lastTracks
            val selPl = selectedPlaylistId.value
            val sync = OfflineSyncService.syncState.value
            val playback = PlaybackService.snapshot.value
            val dsp = effects.state.value
            val otaSt = ota.state.value
            val appUpdateJson = apkUpdater.state.value.toJson()
            val pendingImport = pendingImportFlow.value
            val imp = isImporting.value
            val toast = toastMessage.value
            val qual = qualityPref.value
            val sr = searchResults.value
            val searching = isSearching.value
            val suggestions = searchSuggestions.value
            val json = withContext(Dispatchers.Default) {
                serializer.buildStateJson(
                    playlists = playlists,
                    allTracks = tracks,
                    selPlId = selPl,
                    sync = sync,
                    playback = playback,
                    dsp = dsp,
                    otaState = otaSt,
                    importing = imp,
                    toast = toast,
                    quality = qual,
                    cacheBytes = repo.cacheManager.totalCacheBytes(),
                    sr = sr,
                    searching = searching,
                    searchSuggestions = suggestions,
                    queueSnapshot = qSnap,
                    appUpdateJson = appUpdateJson,
                    pendingImport = pendingImport
                )
            }
            pushStateToWeb(json)
        }
    }

    @JavascriptInterface
    fun clearToast() {
        toastMessage.value = null
    }

    @JavascriptInterface
    fun selectPlaylist(playlistId: String) {
        selectedPlaylistId.value = playlistId
    }

    @JavascriptInterface
    fun importLink(rawUrl: String) {
        val url = rawUrl.trim()
        if (url.isBlank()) {
            toastMessage.value = "Vui lòng dán đường link YouTube playlist hoặc bài hát."
            return
        }
        onRequestNotificationPermission()
        scope.launch {
            isImporting.value = true
            toastMessage.value = "Đang đọc danh sách phát từ YouTube..."
            runCatching {
                repo.previewYouTubeLink(url)
            }.onSuccess { resolved ->
                if (resolved.tracks.size <= 1) {
                    val playlist = repo.importResolvedPlaylist(resolved)
                    selectedPlaylistId.value = playlist.id
                    OfflineSyncService.startSync(app, playlist.id)
                    toastMessage.value = "Đã thêm \"${playlist.title}\" (${playlist.trackCount} bài) và bắt đầu lưu offline."
                } else {
                    pendingImportFlow.value = resolved
                    toastMessage.value = "Tìm thấy ${resolved.tracks.size} bài trong \"${resolved.title}\". Hãy chọn bài muốn tải."
                }
            }.onFailure { err ->
                toastMessage.value = "Lỗi: ${err.message ?: "Không đọc được link"}"
            }
            isImporting.value = false
        }
    }

    @JavascriptInterface
    fun confirmImportSelectedTracks(videoIdsJson: String) {
        val pending = pendingImportFlow.value ?: return
        val selectedIds = parseStringListJson(videoIdsJson).toSet()
        if (selectedIds.isEmpty()) {
            toastMessage.value = "Vui lòng chọn ít nhất 1 bài hát để tải."
            return
        }
        val filteredTracks = pending.tracks.filter { it.videoId in selectedIds }
        if (filteredTracks.isEmpty()) {
            toastMessage.value = "Không có bài hát hợp lệ được chọn."
            return
        }
        onRequestNotificationPermission()
        scope.launch {
            isImporting.value = true
            pendingImportFlow.value = null
            runCatching {
                repo.importResolvedPlaylist(pending.copy(tracks = filteredTracks))
            }.onSuccess { playlist ->
                selectedPlaylistId.value = playlist.id
                OfflineSyncService.startSync(app, playlist.id)
                toastMessage.value = "Đã thêm ${filteredTracks.size} bài vào \"${playlist.title}\" và bắt đầu lưu offline."
            }.onFailure { err ->
                toastMessage.value = "Lỗi nhập danh sách: ${err.message ?: "Không xác định"}"
            }
            isImporting.value = false
        }
    }

    @JavascriptInterface
    fun cancelPendingImport() {
        pendingImportFlow.value = null
    }

    @JavascriptInterface
    fun playPendingPlaylistOnline(startVideoId: String?) {
        val pending = pendingImportFlow.value ?: return
        if (pending.tracks.isEmpty()) return
        pendingImportFlow.value = null
        pendingPlayJob?.cancel()
        pendingPlayJob = scope.launch {
            val ctrl = ensureController()
            if (ctrl == null) {
                toastMessage.value = "Không thể kết nối dịch vụ phát nhạc."
                return@launch
            }
            val startIdx = if (!startVideoId.isNullOrBlank()) {
                pending.tracks.indexOfFirst { it.videoId == startVideoId }.coerceAtLeast(0)
            } else {
                0
            }
            val orderedTracks = pending.tracks.drop(startIdx) + pending.tracks.take(startIdx)
            val first = orderedTracks.first()
            toastMessage.value = "Đang phát online \"${pending.title}\" (không tải về máy)..."
            val firstItem = resolveOnlineOrCachedMediaItem(first)
            if (firstItem == null) {
                toastMessage.value = "Không thể phát bài \"${first.title}\"."
                return@launch
            }
            ctrl.setMediaItem(firstItem)
            ctrl.prepare()
            ctrl.play()

            // Lazily resolve & queue remaining tracks online (up to 40 tracks) without writing offline files
            val rest = orderedTracks.drop(1).take(39)
            for (tr in rest) {
                val item = resolveOnlineOrCachedMediaItem(tr) ?: continue
                ctrl.addMediaItem(item)
            }
            pushCurrentState()
        }
    }

    private suspend fun resolveOnlineOrCachedMediaItem(tr: ResolvedTrack): MediaItem? {
        val cached = lastTracks.firstOrNull { it.videoId == tr.videoId && isPlayableLocalTrack(it) }
        if (cached != null) return buildLocalMediaItem(cached)
        return runCatching {
            val stream = YouTubeExtractor.fetchBestAudioStream(tr.url, repo.getQualityPref())
            val tempTrack = TrackEntity(
                id = "online_${tr.videoId}",
                playlistId = "online_playlist",
                videoId = tr.videoId,
                sourceUrl = tr.url,
                title = tr.title,
                artist = tr.artist,
                durationSec = tr.durationSec,
                thumbnailUrl = tr.thumbnailUrl ?: "https://i.ytimg.com/vi/${tr.videoId}/hqdefault.jpg"
            )
            buildStreamMediaItem(tempTrack, stream.streamUrl, "${stream.codecInfo} · ${stream.bitrateKbps} KBPS")
        }.getOrNull()
    }

    @JavascriptInterface
    fun syncPlaylist(playlistId: String) {
        onRequestNotificationPermission()
        OfflineSyncService.startSync(app, playlistId)
        toastMessage.value = "Đang đồng bộ các bài chưa cache..."
    }

    @JavascriptInterface
    fun pauseSync() {
        OfflineSyncService.pauseSync(app)
        toastMessage.value = "Đã tạm dừng đồng bộ offline."
    }

    @JavascriptInterface
    fun resumeSync(playlistId: String?) {
        onRequestNotificationPermission()
        OfflineSyncService.startSync(app, playlistId?.takeIf { it.isNotBlank() })
        toastMessage.value = "Đang tiếp tục đồng bộ offline..."
    }

    @JavascriptInterface
    fun deletePlaylist(playlistId: String) {
        scope.launch {
            repo.deletePlaylistAndCache(playlistId)
            toastMessage.value = "Đã xóa playlist và giải phóng bộ nhớ."
        }
    }

    @JavascriptInterface
    fun recacheTrack(trackId: String) {
        onRequestNotificationPermission()
        scope.launch {
            val track = repo.prepareTrackForRecache(trackId)
            if (track != null) {
                OfflineSyncService.startSyncTrack(app, track.id)
                toastMessage.value = "Đang tải lại: ${track.title}"
            }
        }
    }

    @JavascriptInterface
    fun removeTrackCache(trackId: String) {
        scope.launch {
            repo.removeSingleTrackCache(trackId)
            toastMessage.value = "Đã xóa file offline và chuyển bài vào mục Đã xóa offline."
        }
    }

    @JavascriptInterface
    fun playTrack(trackId: String, playlistId: String) {
        pendingPlayJob?.cancel()
        pendingPlayJob = scope.launch {
            playTrackInternal(trackId, playlistId)
        }
    }

    private suspend fun playTrackInternal(trackId: String, playlistId: String) {
        val ctrl = ensureController()
        if (ctrl == null) {
            toastMessage.value = "Không thể kết nối dịch vụ phát nhạc."
            return
        }
        val playlistTracks = repo.getTracksForPlaylist(playlistId)
        val target = playlistTracks.firstOrNull { it.id == trackId } ?: return
        val cachedTracks = playlistTracks.filter { isPlayableLocalTrack(it) }

        if (isPlayableLocalTrack(target)) {
            val queue = cachedTracks.ifEmpty { listOf(target) }
            val startIdx = queue.indexOfFirst { it.id == target.id }.coerceAtLeast(0)
            ctrl.setMediaItems(queue.map { buildLocalMediaItem(it) }, startIdx, 0L)
            ctrl.prepare()
            ctrl.play()
            if (ctrl.shuffleModeEnabled) {
                sendSessionCommand(
                    ctrl,
                    PlaybackService.CMD_APPLY_SMART_SHUFFLE,
                    Bundle().apply { putBoolean(PlaybackService.ARG_ENABLED, true) }
                )
            }
        } else {
            toastMessage.value = "Đang phát trực tiếp \"${target.title}\" trong lúc lưu offline..."
            runCatching {
                YouTubeExtractor.fetchBestAudioStream(target.sourceUrl, qualityPref.value)
            }.onSuccess { stream ->
                val liveItem = buildStreamMediaItem(target, stream.streamUrl, "${stream.codecInfo} ${stream.bitrateKbps}k")
                val rest = cachedTracks.map { buildLocalMediaItem(it) }
                ctrl.setMediaItems(listOf(liveItem) + rest, 0, 0L)
                ctrl.prepare()
                ctrl.play()
            }.onFailure { err ->
                toastMessage.value = "Không thể phát bài này (${err.message ?: "kiểm tra mạng"})."
            }
        }
    }

    @JavascriptInterface
    fun playAll(playlistId: String, useSmartShuffle: Boolean) {
        pendingPlayJob?.cancel()
        pendingPlayJob = scope.launch {
            val ctrl = ensureController()
            if (ctrl == null) {
                toastMessage.value = "Không thể kết nối dịch vụ phát nhạc."
                return@launch
            }
            val tracks = repo.getTracksForPlaylist(playlistId)
            val cached = tracks.filter { isPlayableLocalTrack(it) }
            if (cached.isEmpty()) {
                val first = tracks.firstOrNull() ?: return@launch
                playTrackInternal(first.id, playlistId)
                return@launch
            }
            val startIdx = if (useSmartShuffle) {
                SmartShuffleEngine.pickRandomStartIndex(cached.size)
            } else 0

            ctrl.setMediaItems(cached.map { buildLocalMediaItem(it) }, startIdx, 0L)
            ctrl.prepare()
            ctrl.play()
            sendSessionCommand(
                ctrl,
                PlaybackService.CMD_APPLY_SMART_SHUFFLE,
                Bundle().apply { putBoolean(PlaybackService.ARG_ENABLED, useSmartShuffle) }
            )
        }
    }

    @JavascriptInterface
    fun playNextInQueue(trackId: String) {
        scope.launch {
            val ctrl = ensureController() ?: return@launch
            val tr = repo.getTrackById(trackId) ?: return@launch
            if (!isPlayableLocalTrack(tr)) {
                toastMessage.value = "Bài này cần cache xong để phát tiếp theo offline."
                return@launch
            }
            val insertPos = (ctrl.currentMediaItemIndex + 1).coerceAtMost(ctrl.mediaItemCount)
            ctrl.addMediaItem(insertPos, tagAsUserQueued(buildLocalMediaItem(tr)))
            if (ctrl.playbackState == Player.STATE_IDLE) {
                ctrl.prepare()
            }
            if (ctrl.shuffleModeEnabled) {
                sendSessionCommand(ctrl, PlaybackService.CMD_SYNC_IDENTITY_SHUFFLE)
            }
            pushCurrentState()
            toastMessage.value = "Đã thêm \"${tr.title}\" vào phát tiếp theo."
        }
    }

    @JavascriptInterface
    fun addToQueue(trackId: String) {
        scope.launch {
            val ctrl = ensureController()
            if (ctrl == null) {
                toastMessage.value = "Không thể kết nối dịch vụ phát nhạc."
                return@launch
            }
            val tr = repo.getTrackById(trackId) ?: return@launch
            val mediaItem = if (isPlayableLocalTrack(tr)) {
                buildLocalMediaItem(tr)
            } else {
                toastMessage.value = "Đang thêm \"${tr.title}\" vào hàng đợi..."
                resolveOnlineOrCachedMediaItem(
                    ResolvedTrack(
                        videoId = tr.videoId,
                        url = tr.sourceUrl,
                        title = tr.title,
                        artist = tr.artist,
                        durationSec = tr.durationSec,
                        thumbnailUrl = tr.thumbnailUrl
                    )
                )
            }
            if (mediaItem == null) {
                toastMessage.value = "Không thể thêm \"${tr.title}\" vào hàng đợi."
                return@launch
            }
            appendMediaItemToQueue(ctrl, mediaItem)
            toastMessage.value = "Đã thêm \"${tr.title}\" vào hàng đợi."
        }
    }

    @JavascriptInterface
    fun addOnlineTrackToQueue(
        videoId: String,
        title: String,
        artist: String,
        durationSec: Long,
        thumbnailUrl: String?
    ) {
        scope.launch {
            val ctrl = ensureController()
            if (ctrl == null) {
                toastMessage.value = "Không thể kết nối dịch vụ phát nhạc."
                return@launch
            }
            val resolved = ResolvedTrack(
                videoId = videoId,
                url = "https://www.youtube.com/watch?v=$videoId",
                title = title,
                artist = artist,
                durationSec = durationSec,
                thumbnailUrl = thumbnailUrl?.takeIf { it.isNotBlank() }
                    ?: "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
            )
            val isAlreadyCached = lastTracks.any { it.videoId == videoId && isPlayableLocalTrack(it) }
            if (!isAlreadyCached) {
                toastMessage.value = "Đang thêm \"$title\" vào hàng đợi..."
            }
            val mediaItem = resolveOnlineOrCachedMediaItem(resolved)
            if (mediaItem == null) {
                toastMessage.value = "Không thể thêm \"$title\" vào hàng đợi."
                return@launch
            }
            appendMediaItemToQueue(ctrl, mediaItem)
            toastMessage.value = "Đã thêm \"$title\" vào hàng đợi."
        }
    }

    @JavascriptInterface
    fun addTracksToQueue(trackIdsJson: String) {
        val ids = parseStringListJson(trackIdsJson)
        if (ids.isEmpty()) return
        scope.launch {
            val ctrl = ensureController()
            if (ctrl == null) {
                toastMessage.value = "Không thể kết nối dịch vụ phát nhạc."
                return@launch
            }
            var addedCount = 0
            for (trackId in ids) {
                val tr = repo.getTrackById(trackId) ?: continue
                val mediaItem = if (isPlayableLocalTrack(tr)) {
                    buildLocalMediaItem(tr)
                } else {
                    resolveOnlineOrCachedMediaItem(
                        ResolvedTrack(
                            videoId = tr.videoId,
                            url = tr.sourceUrl,
                            title = tr.title,
                            artist = tr.artist,
                            durationSec = tr.durationSec,
                            thumbnailUrl = tr.thumbnailUrl
                        )
                    )
                } ?: continue
                insertSpotifyQueueItem(ctrl, mediaItem)
                addedCount++
            }
            if (addedCount > 0) {
                if (ctrl.shuffleModeEnabled) {
                    sendSessionCommand(ctrl, PlaybackService.CMD_SYNC_IDENTITY_SHUFFLE)
                }
                pushCurrentState()
                haptic("confirm")
                toastMessage.value = "Đã thêm $addedCount bài vào hàng đợi."
            } else {
                toastMessage.value = "Không thể thêm các bài đã chọn vào hàng đợi."
            }
        }
    }

    private fun tagAsUserQueued(item: MediaItem): MediaItem {
        val extras = Bundle(item.mediaMetadata.extras ?: Bundle()).apply {
            putBoolean("user_queued", true)
        }
        return item.buildUpon()
            .setMediaMetadata(
                item.mediaMetadata.buildUpon()
                    .setExtras(extras)
                    .build()
            )
            .build()
    }

    private fun insertSpotifyQueueItem(ctrl: MediaController, item: MediaItem) {
        val tagged = tagAsUserQueued(item)
        if (ctrl.mediaItemCount == 0) {
            ctrl.addMediaItem(tagged)
            ctrl.prepare()
        } else {
            // Spotify-style FIFO: insert after any user-queued items right after current track
            var insertPos = (ctrl.currentMediaItemIndex + 1).coerceIn(0, ctrl.mediaItemCount)
            while (insertPos < ctrl.mediaItemCount &&
                ctrl.getMediaItemAt(insertPos).mediaMetadata.extras?.getBoolean("user_queued", false) == true
            ) {
                insertPos++
            }
            ctrl.addMediaItem(insertPos, tagged)
            if (ctrl.playbackState == Player.STATE_IDLE) {
                ctrl.prepare()
            }
        }
    }

    private fun appendMediaItemToQueue(ctrl: MediaController, item: MediaItem) {
        insertSpotifyQueueItem(ctrl, item)
        if (ctrl.shuffleModeEnabled) {
            sendSessionCommand(ctrl, PlaybackService.CMD_SYNC_IDENTITY_SHUFFLE)
        }
        pushCurrentState()
    }

    @JavascriptInterface
    fun togglePlayPause() {
        scope.launch {
            val ctrl = ensureController()
            if (ctrl == null) {
                toastMessage.value = "Không thể kết nối dịch vụ phát nhạc."
                return@launch
            }
            if (ctrl.isPlaying) {
                ctrl.pause()
                return@launch
            }
            if (ctrl.mediaItemCount == 0) {
                val plId = selectedPlaylistId.value ?: lastPlaylists.firstOrNull()?.id
                val firstTrack = plId?.let { id -> lastTracks.firstOrNull { it.playlistId == id } }
                if (plId != null && firstTrack != null) {
                    playTrackInternal(firstTrack.id, plId)
                } else {
                    toastMessage.value = "Chưa có bài hát nào để phát."
                }
                return@launch
            }
            if (ctrl.playbackState == Player.STATE_ENDED) {
                ctrl.seekToDefaultPosition()
            } else if (ctrl.playbackState == Player.STATE_IDLE) {
                ctrl.prepare()
            }
            ctrl.play()
        }
    }

    @JavascriptInterface
    fun skipNext() {
        scope.launch {
            ensureController()?.seekToNextMediaItem()
        }
    }

    @JavascriptInterface
    fun skipPrevious() {
        scope.launch {
            ensureController()?.seekToPreviousMediaItem()
        }
    }

    @JavascriptInterface
    fun seekTo(positionMs: Long) {
        scope.launch {
            ensureController()?.seekTo(positionMs.coerceAtLeast(0L))
        }
    }

    @JavascriptInterface
    fun toggleSmartShuffle() {
        scope.launch {
            val ctrl = ensureController() ?: return@launch
            val next = !ctrl.shuffleModeEnabled
            sendSessionCommand(
                ctrl,
                PlaybackService.CMD_APPLY_SMART_SHUFFLE,
                Bundle().apply { putBoolean(PlaybackService.ARG_ENABLED, next) }
            )
            kotlinx.coroutines.delay(80L)
            pushCurrentState()
        }
    }

    private fun isPlayableLocalTrack(track: TrackEntity): Boolean {
        if (track.cacheState != CacheState.CACHED || track.localAudioPath.isNullOrBlank()) return false
        val f = File(track.localAudioPath)
        return f.isFile && f.length() >= 1024L
    }

    @JavascriptInterface
    fun toggleFavorite(trackId: String) {
        scope.launch {
            var nowFav = false
            if (trackId.startsWith("online_")) {
                val vid = trackId.removePrefix("online_")
                val snap = PlaybackService.snapshot.value
                val srItem = searchResults.value.firstOrNull { it.videoId == vid }
                nowFav = repo.setFavoriteForOnlineTrack(
                    videoId = vid,
                    title = srItem?.title ?: snap.title.ifBlank { "YouTube Audio" },
                    artist = srItem?.artist ?: snap.artist.ifBlank { "YouTube" },
                    durationSec = srItem?.durationSec ?: (snap.durationMs / 1000L).coerceAtLeast(0L),
                    thumbnailUrl = srItem?.thumbnailUrl ?: snap.thumbUrl
                )
            } else {
                nowFav = repo.toggleFavorite(trackId)
            }
            haptic("confirm")
            toastMessage.value = if (nowFav) "Đã thêm vào Yêu thích." else "Đã bỏ khỏi Yêu thích."
        }
    }

    @JavascriptInterface
    fun toggleFavoriteOnline(
        videoId: String,
        title: String,
        artist: String,
        durationSec: Long,
        thumbnailUrl: String?
    ) {
        scope.launch {
            val nowFav = repo.setFavoriteForOnlineTrack(
                videoId = videoId,
                title = title,
                artist = artist,
                durationSec = durationSec,
                thumbnailUrl = thumbnailUrl
            )
            haptic("confirm")
            toastMessage.value = if (nowFav) "Đã thêm vào Yêu thích." else "Đã bỏ khỏi Yêu thích."
        }
    }

    @JavascriptInterface
    fun playCollection(kind: String, startTrackId: String?, useSmartShuffle: Boolean) {
        val cleanStartId = startTrackId?.takeIf { it.isNotBlank() && it != "null" && it != "undefined" }
        pendingPlayJob?.cancel()
        pendingPlayJob = scope.launch {
            val ctrl = ensureController()
            if (ctrl == null) {
                toastMessage.value = "Không thể kết nối dịch vụ phát nhạc."
                return@launch
            }
            val list = when (kind) {
                "favorites" -> repo.getFavoriteTracks()
                "history" -> repo.getRecentlyPlayed(40)
                else -> emptyList()
            }
            val playable = list.filter { isPlayableLocalTrack(it) }
            if (playable.isEmpty()) {
                val target = list.firstOrNull { it.id == cleanStartId } ?: list.firstOrNull()
                if (target != null) {
                    playTrackInternal(target.id, target.playlistId)
                } else {
                    toastMessage.value = "Danh sách này chưa có bài hát nào."
                }
                return@launch
            }
            val startIdx = if (cleanStartId != null) {
                val startVid = lastTracks.firstOrNull { it.id == cleanStartId }?.videoId
                playable.indexOfFirst { it.id == cleanStartId || (startVid != null && it.videoId == startVid) }
                    .coerceAtLeast(0)
            } else if (useSmartShuffle) {
                SmartShuffleEngine.pickRandomStartIndex(playable.size)
            } else 0

            ctrl.setMediaItems(playable.map { buildLocalMediaItem(it) }, startIdx, 0L)
            ctrl.prepare()
            ctrl.play()
            sendSessionCommand(
                ctrl,
                PlaybackService.CMD_APPLY_SMART_SHUFFLE,
                Bundle().apply { putBoolean(PlaybackService.ARG_ENABLED, useSmartShuffle) }
            )
        }
    }

    @JavascriptInterface
    fun jumpToQueueIndex(index: Int) {
        scope.launch {
            val ctrl = ensureController() ?: return@launch
            if (index in 0 until ctrl.mediaItemCount) {
                ctrl.seekToDefaultPosition(index)
                if (ctrl.playbackState == Player.STATE_IDLE) ctrl.prepare()
                ctrl.play()
            }
        }
    }

    @JavascriptInterface
    fun removeFromQueue(index: Int) {
        scope.launch {
            val ctrl = ensureController() ?: return@launch
            if (index in 0 until ctrl.mediaItemCount && ctrl.mediaItemCount > 1) {
                ctrl.removeMediaItem(index)
                sendSessionCommand(ctrl, PlaybackService.CMD_EMIT_SNAPSHOT)
                pushCurrentState()
            }
        }
    }

    @JavascriptInterface
    fun moveQueueItem(fromIndex: Int, toIndex: Int) {
        scope.launch {
            val ctrl = ensureController() ?: return@launch
            val count = ctrl.mediaItemCount
            if (fromIndex in 0 until count && toIndex in 0 until count && fromIndex != toIndex) {
                ctrl.moveMediaItem(fromIndex, toIndex)
                sendSessionCommand(ctrl, PlaybackService.CMD_EMIT_SNAPSHOT)
                pushCurrentState()
            }
        }
    }

    @JavascriptInterface
    fun clearUpcomingQueue() {
        scope.launch {
            val ctrl = ensureController() ?: return@launch
            val cur = ctrl.currentMediaItemIndex
            val count = ctrl.mediaItemCount
            if (cur >= 0 && cur + 1 < count) {
                ctrl.removeMediaItems(cur + 1, count)
                toastMessage.value = "Đã dọn các bài chờ phía sau."
                requestState()
            }
        }
    }

    @JavascriptInterface
    fun haptic(kind: String) {
        webView.post {
            val code = when (kind) {
                "confirm" -> HapticFeedbackConstants.CONTEXT_CLICK
                else -> HapticFeedbackConstants.CLOCK_TICK
            }
            webView.performHapticFeedback(code)
        }
    }

    @JavascriptInterface
    fun setSystemTheme(bgHex: String, isLight: Boolean) {
        onApplySystemTheme(bgHex, isLight)
    }

    @JavascriptInterface
    fun cycleRepeatMode() {
        scope.launch {
            val ctrl = ensureController() ?: return@launch
            sendSessionCommand(ctrl, PlaybackService.CMD_CYCLE_REPEAT)
        }
    }

    @JavascriptInterface
    fun setPlaybackSpeed(speed: Float) {
        scope.launch {
            val ctrl = ensureController() ?: return@launch
            sendSessionCommand(
                ctrl,
                PlaybackService.CMD_SET_SPEED,
                Bundle().apply { putFloat(PlaybackService.ARG_SPEED, speed) }
            )
        }
    }

    @JavascriptInterface
    fun setSleepTimer(mode: String) {
        scope.launch {
            val ctrl = ensureController() ?: return@launch
            sendSessionCommand(
                ctrl,
                PlaybackService.CMD_SET_SLEEP_TIMER,
                Bundle().apply { putString(PlaybackService.ARG_SLEEP_MODE, mode) }
            )
            toastMessage.value = when (mode) {
                "OFF" -> "Đã tắt hẹn giờ ngủ."
                "END_OF_TRACK" -> "Sẽ dừng khi hết bài hiện tại."
                else -> "Đã đặt hẹn giờ tắt nhạc: ${mode.removeSuffix("M")} phút."
            }
        }
    }

    @JavascriptInterface
    fun setDspEnabled(enabled: Boolean) {
        scope.launch {
            effects.setEnabled(enabled)
        }
    }

    @JavascriptInterface
    fun applyEqPreset(presetId: String) {
        scope.launch {
            effects.applyPreset(presetId)
        }
    }

    @JavascriptInterface
    fun setEqBand(index: Int, levelMb: Int) {
        scope.launch {
            effects.setBandLevel(index, levelMb)
        }
    }

    @JavascriptInterface
    fun setBassBoost(strength: Int) {
        scope.launch {
            effects.setBassBoost(strength)
        }
    }

    @JavascriptInterface
    fun setLoudnessGain(gainMb: Int) {
        scope.launch {
            effects.setLoudnessGain(gainMb)
        }
    }

    @JavascriptInterface
    fun setAudioQuality(prefName: String) {
        scope.launch {
            val parsed = runCatching { AudioQualityPref.valueOf(prefName) }.getOrDefault(AudioQualityPref.BEST_ORIGINAL)
            repo.setQualityPref(parsed)
            qualityPref.value = parsed
            toastMessage.value = if (parsed == AudioQualityPref.BEST_ORIGINAL) {
                "Chất lượng cache: Gốc tối đa (Pure Original)."
            } else {
                "Chất lượng cache: Tiết kiệm dung lượng."
            }
        }
    }

    @JavascriptInterface
    fun setOtaUrl(url: String) {
        scope.launch {
            ota.setManifestUrl(url)
        }
    }

    @JavascriptInterface
    fun checkAndApplyOta() {
        scope.launch {
            val result = ota.checkAndApplyUpdate()
            result.onSuccess { updated ->
                if (updated) {
                    toastMessage.value = "Đang nạp giao diện mới..."
                    onReloadWebUi()
                } else {
                    toastMessage.value = ota.state.value.lastStatus
                }
            }.onFailure {
                toastMessage.value = ota.state.value.lastStatus
            }
        }
    }

    @JavascriptInterface
    fun resetUiToBundled() {
        ota.resetToBundled()
        onReloadWebUi()
    }

    @JavascriptInterface
    fun setCrossfadeSeconds(seconds: Int) {
        scope.launch {
            val ctrl = ensureController() ?: return@launch
            sendSessionCommand(
                ctrl,
                PlaybackService.CMD_SET_CROSSFADE,
                Bundle().apply { putInt(PlaybackService.ARG_CROSSFADE_SEC, seconds) }
            )
            toastMessage.value = if (seconds > 0) "Crossfade chuyển bài: ${seconds}s" else "Đã tắt Crossfade."
        }
    }

    @JavascriptInterface
    fun searchOnline(query: String) {
        val clean = query.trim()
        if (clean.isBlank()) {
            searchResults.value = emptyList()
            return
        }
        searchJob?.cancel()
        searchJob = scope.launch {
            isSearching.value = true
            try {
                val results = YouTubeExtractor.searchYouTube(clean, 20)
                searchResults.value = results
                if (results.isEmpty()) {
                    toastMessage.value = "Không tìm thấy bài hát phù hợp cho \"$clean\"."
                }
            } catch (t: Throwable) {
                toastMessage.value = "Lỗi tìm kiếm: ${t.message ?: "Không thể kết nối"}"
            } finally {
                isSearching.value = false
            }
        }
    }

    @JavascriptInterface
    fun fetchSearchSuggestions(query: String) {
        val clean = query.trim()
        suggestJob?.cancel()
        if (clean.isBlank()) {
            searchSuggestions.value = emptyList()
            return
        }
        suggestJob = scope.launch {
            val suggestions = YouTubeExtractor.fetchSearchSuggestions(clean, 10)
            searchSuggestions.value = suggestions
        }
    }

    @JavascriptInterface
    fun clearSearchResults() {
        searchJob?.cancel()
        suggestJob?.cancel()
        searchResults.value = emptyList()
        searchSuggestions.value = emptyList()
        isSearching.value = false
    }

    @JavascriptInterface
    fun playOnlineSearchResult(
        videoId: String,
        title: String,
        artist: String,
        durationSec: Long,
        thumbnailUrl: String?
    ) {
        pendingPlayJob?.cancel()
        pendingPlayJob = scope.launch {
            val ctrl = ensureController()
            if (ctrl == null) {
                toastMessage.value = "Không thể kết nối dịch vụ phát nhạc."
                return@launch
            }
            val cached = lastTracks.firstOrNull { it.videoId == videoId && isPlayableLocalTrack(it) }
            if (cached != null) {
                ctrl.setMediaItem(buildLocalMediaItem(cached))
                ctrl.prepare()
                ctrl.play()
                return@launch
            }
            toastMessage.value = "Đang phát \"$title\"..."
            try {
                val stream = YouTubeExtractor.fetchBestAudioStream(
                    "https://www.youtube.com/watch?v=$videoId",
                    repo.getQualityPref()
                )
                val tempTrack = TrackEntity(
                    id = "online_$videoId",
                    playlistId = "online_search",
                    videoId = videoId,
                    sourceUrl = "https://www.youtube.com/watch?v=$videoId",
                    title = title,
                    artist = artist,
                    durationSec = durationSec,
                    thumbnailUrl = thumbnailUrl ?: "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
                )
                ctrl.setMediaItem(
                    buildStreamMediaItem(tempTrack, stream.streamUrl, "${stream.codecInfo} · ${stream.bitrateKbps} KBPS")
                )
                ctrl.prepare()
                ctrl.play()
            } catch (t: Throwable) {
                toastMessage.value = "Không thể phát bài: ${t.message ?: "Lỗi luồng"}"
            }
        }
    }

    @JavascriptInterface
    fun saveOnlineTrack(
        videoId: String,
        title: String,
        artist: String,
        durationSec: Long,
        thumbnailUrl: String?,
        targetPlaylistId: String?,
        downloadNow: Boolean
    ) {
        scope.launch {
            try {
                val saved = repo.saveOnlineTrackToPlaylist(
                    videoId = videoId,
                    title = title,
                    artist = artist,
                    durationSec = durationSec,
                    thumbnailUrl = thumbnailUrl,
                    targetPlaylistId = targetPlaylistId
                )
                haptic("confirm")
                if (downloadNow && saved.cacheState != CacheState.CACHED) {
                    toastMessage.value = "Đã lưu \"$title\" — đang tải Offline..."
                    OfflineSyncService.startSync(app, saved.playlistId)
                } else {
                    toastMessage.value = "Đã thêm \"$title\" vào playlist."
                }
            } catch (t: Throwable) {
                toastMessage.value = "Không thể lưu bài hát: ${t.message}"
            }
        }
    }

    @JavascriptInterface
    fun createPlaylist(title: String) {
        scope.launch {
            val pl = repo.createCustomPlaylist(title)
            selectedPlaylistId.value = pl.id
            haptic("confirm")
            toastMessage.value = "Đã tạo playlist \"${pl.title}\"."
        }
    }

    @JavascriptInterface
    fun renamePlaylist(playlistId: String, newTitle: String) {
        scope.launch {
            repo.renamePlaylist(playlistId, newTitle)
            toastMessage.value = "Đã đổi tên playlist thành \"${newTitle.trim()}\"."
        }
    }

    @JavascriptInterface
    fun addTrackToPlaylist(trackId: String, targetPlaylistId: String) {
        scope.launch {
            val added = repo.addTrackToPlaylist(trackId, targetPlaylistId)
            haptic("confirm")
            toastMessage.value = if (added) "Đã thêm bài vào playlist." else "Bài hát đã có trong playlist này."
        }
    }

    @JavascriptInterface
    fun addTracksToPlaylist(trackIdsJson: String, targetPlaylistId: String) {
        val ids = parseStringListJson(trackIdsJson)
        if (ids.isEmpty() || targetPlaylistId.isBlank()) return
        scope.launch {
            var added = 0
            for (id in ids) {
                if (repo.addTrackToPlaylist(id, targetPlaylistId)) added++
            }
            haptic("confirm")
            toastMessage.value = if (added > 0) {
                "Đã thêm $added bài vào playlist."
            } else {
                "Các bài đã chọn đều đã có trong playlist này."
            }
        }
    }

    @JavascriptInterface
    fun moveTrackInPlaylist(playlistId: String, fromIndex: Int, toIndex: Int) {
        scope.launch {
            val moved = repo.moveTrackInPlaylist(playlistId, fromIndex, toIndex)
            if (moved) haptic("tick")
        }
    }

    @JavascriptInterface
    fun removeTrackFromPlaylist(trackId: String) {
        scope.launch {
            repo.removeTrackFromPlaylist(trackId)
            toastMessage.value = "Đã xóa bài khỏi playlist."
        }
    }

    @JavascriptInterface
    fun removeTracksFromPlaylist(trackIdsJson: String) {
        val ids = parseStringListJson(trackIdsJson)
        if (ids.isEmpty()) return
        scope.launch {
            val removed = repo.removeTracksFromPlaylist(ids)
            if (removed > 0) {
                haptic("confirm")
                toastMessage.value = "Đã xóa $removed bài khỏi playlist (nhạc đã tải vẫn được giữ lại)."
            }
        }
    }

    @JavascriptInterface
    fun deleteDownloadedTracks(videoIdsJson: String) {
        val videoIds = parseStringListJson(videoIdsJson)
        if (videoIds.isEmpty()) return
        scope.launch {
            val removed = repo.deleteDownloadedTracks(videoIds)
            if (removed > 0) {
                haptic("confirm")
                toastMessage.value = "Đã xóa offline $removed bài và chuyển sang mục Đã xóa offline."
            }
        }
    }

    @JavascriptInterface
    fun restoreRemovedOfflineTracks(trackIdsJson: String) {
        val ids = parseStringListJson(trackIdsJson)
        if (ids.isEmpty()) return
        onRequestNotificationPermission()
        scope.launch {
            val restoredIds = repo.restoreRemovedOfflineTracks(ids)
            if (restoredIds.isNotEmpty()) {
                OfflineSyncService.startSyncTracks(app, restoredIds)
                haptic("confirm")
                toastMessage.value = "Đang tải lại ${restoredIds.size} bài về Các nhạc đã tải..."
            }
        }
    }

    @JavascriptInterface
    fun permanentlyDeleteRemovedOffline(trackIdsJson: String) {
        val ids = parseStringListJson(trackIdsJson)
        if (ids.isEmpty()) return
        scope.launch {
            val removed = repo.permanentlyDeleteRemovedOffline(ids)
            if (removed > 0) {
                haptic("confirm")
                toastMessage.value = "Đã xóa hẳn $removed bài khỏi danh sách Đã xóa offline."
            }
        }
    }

    @JavascriptInterface
    fun removeTracksCache(trackIdsJson: String) {
        val trackIds = parseStringListJson(trackIdsJson)
        if (trackIds.isEmpty()) return
        scope.launch {
            val removed = repo.removeTracksCache(trackIds)
            if (removed > 0) {
                haptic("confirm")
                toastMessage.value = "Đã xóa file offline của $removed bài hát."
            }
        }
    }

    @JavascriptInterface
    fun playDownloadedTracks(startTrackId: String?, shuffle: Boolean) {
        val cleanStartId = startTrackId?.takeIf { it.isNotBlank() && it != "null" && it != "undefined" }
        pendingPlayJob?.cancel()
        pendingPlayJob = scope.launch {
            val ctrl = ensureController()
            if (ctrl == null) {
                toastMessage.value = "Không thể kết nối dịch vụ phát nhạc."
                return@launch
            }
            val downloaded = repo.getDownloadedTracks().filter { isPlayableLocalTrack(it) }
            if (downloaded.isEmpty()) {
                toastMessage.value = "Chưa có bài nhạc đã tải nào trong thiết bị."
                return@launch
            }
            val startIdx = if (cleanStartId != null) {
                val startVid = lastTracks.firstOrNull { it.id == cleanStartId }?.videoId
                downloaded.indexOfFirst {
                    it.id == cleanStartId ||
                        it.videoId == cleanStartId ||
                        (startVid != null && it.videoId == startVid)
                }.coerceAtLeast(0)
            } else if (shuffle) {
                SmartShuffleEngine.pickRandomStartIndex(downloaded.size)
            } else {
                0
            }

            ctrl.setMediaItems(downloaded.map { buildLocalMediaItem(it) }, startIdx, 0L)
            ctrl.prepare()
            ctrl.play()
            sendSessionCommand(
                ctrl,
                PlaybackService.CMD_APPLY_SMART_SHUFFLE,
                Bundle().apply { putBoolean(PlaybackService.ARG_ENABLED, shuffle) }
            )
        }
    }

    @JavascriptInterface
    fun checkNativeAppUpdate() {
        scope.launch {
            val result = apkUpdater.checkForUpdate(silent = false)
            result.onSuccess { st ->
                if (!st.availableVersion.isNullOrBlank()) {
                    toastMessage.value = "Có phiên bản App mới v${st.availableVersion}."
                }
            }
        }
    }

    @JavascriptInterface
    fun downloadAndInstallNativeUpdate() {
        scope.launch {
            val result = apkUpdater.downloadAndInstall()
            result.onSuccess { launched ->
                val status = apkUpdater.state.value.status
                if (status.isNotBlank() && !launched) {
                    toastMessage.value = status
                }
            }.onFailure { err ->
                toastMessage.value = err.message ?: apkUpdater.state.value.status.ifBlank {
                    "Không thể cập nhật phiên bản App."
                }
            }
        }
    }

    private fun parseStringListJson(rawJson: String): List<String> = runCatching {
        val arr = JSONArray(rawJson)
        val out = LinkedHashSet<String>(arr.length())
        for (i in 0 until arr.length()) {
            val value = arr.optString(i).trim()
            if (value.isNotEmpty()) out.add(value)
        }
        out.toList()
    }.getOrDefault(emptyList())

    private fun buildLocalMediaItem(track: TrackEntity): MediaItem =
        PlaybackService.buildLocalMediaItem(track)

    private fun buildStreamMediaItem(track: TrackEntity, streamUrl: String, codecLabel: String): MediaItem {
        val artworkUri = track.thumbnailUrl?.let { Uri.parse(it) }
        val extras = Bundle().apply {
            putBoolean("is_offline", false)
            putString("playlist_id", track.playlistId)
            putString("thumb_url", serializer.thumbUrlFor(track))
            putString("codec_label", codecLabel.uppercase())
        }
        return MediaItem.Builder()
            .setMediaId(track.id)
            .setUri(Uri.parse(streamUrl))
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(track.title)
                    .setArtist(track.artist)
                    .setArtworkUri(artworkUri)
                    .setExtras(extras)
                    .build()
            )
            .build()
    }

    fun release() {
        scope.cancel()
        controllerFuture?.let { MediaController.releaseFuture(it) }
    }
}
