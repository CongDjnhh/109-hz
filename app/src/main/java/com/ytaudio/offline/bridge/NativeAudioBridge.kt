package com.ytaudio.offline.bridge

import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.HapticFeedbackConstants
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.core.content.ContextCompat
import androidx.room.withTransaction
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import com.ytaudio.offline.App
import com.ytaudio.offline.audio.SmartShuffleEngine
import com.ytaudio.offline.audio.SmartTrackRef
import com.ytaudio.offline.data.model.CacheState
import com.ytaudio.offline.data.model.PlaylistEntity
import com.ytaudio.offline.data.model.TrackEntity
import com.ytaudio.offline.data.db.AppDatabase
import com.ytaudio.offline.data.network.AudioQualityPref
import com.ytaudio.offline.data.network.YouTubeExtractor
import com.ytaudio.offline.ota.OtaState
import com.ytaudio.offline.service.OfflineSyncService
import com.ytaudio.offline.service.PlaybackService
import com.ytaudio.offline.service.PlaybackSnapshot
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
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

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
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val selectedPlaylistId = MutableStateFlow<String?>(null)
    private val isImporting = MutableStateFlow(false)
    private val toastMessage = MutableStateFlow<String?>(null)
    private val qualityPref = MutableStateFlow(repo.getQualityPref())
    private val searchResults = MutableStateFlow<List<com.ytaudio.offline.data.network.ResolvedTrack>>(emptyList())
    private val isSearching = MutableStateFlow(false)
    private val lyricsLoading = MutableStateFlow(false)
    private val ephemeralLyrics = MutableStateFlow<Pair<String, com.ytaudio.offline.data.network.LyricsResult>?>(null)

    private var searchJob: Job? = null
    private var lyricsJob: Job? = null

    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var controller: MediaController? = null
    private var pendingControllerWaiter: CompletableDeferred<MediaController?>? = null
    private var pendingPlayJob: Job? = null
    private var lastPlaylists: List<PlaylistEntity> = emptyList()
    private var lastTracks: List<TrackEntity> = emptyList()
    private var lastReportedPlaybackError: String? = null
    private val thumbExistsCache = ConcurrentHashMap<String, Boolean>()

    @JavascriptInterface
    fun exportLibraryBackup(): String = runCatching {
        JSONObject().put("format", "109hz-library").put("version", 1).put("createdAt", System.currentTimeMillis()).apply {
            put("playlists", JSONArray().also { array -> lastPlaylists.forEach { p ->
                array.put(JSONObject().put("id", p.id).put("sourceUrl", p.sourceUrl).put("title", p.title)
                    .put("uploader", p.uploader).put("thumbnailUrl", p.thumbnailUrl ?: JSONObject.NULL)
                    .put("trackCount", p.trackCount).put("createdAt", p.createdAt))
            } })
            put("tracks", JSONArray().also { array -> lastTracks.forEach { t ->
                array.put(JSONObject().put("id", t.id).put("playlistId", t.playlistId).put("videoId", t.videoId)
                    .put("sourceUrl", t.sourceUrl).put("title", t.title).put("artist", t.artist)
                    .put("durationSec", t.durationSec).put("thumbnailUrl", t.thumbnailUrl ?: JSONObject.NULL)
                    .put("localAudioPath", t.localAudioPath ?: JSONObject.NULL).put("localThumbPath", t.localThumbPath ?: JSONObject.NULL)
                    .put("codecInfo", t.codecInfo ?: JSONObject.NULL).put("bitrateKbps", t.bitrateKbps)
                    .put("fileSizeBytes", t.fileSizeBytes).put("cacheState", t.cacheState.name)
                    .put("sortOrder", t.sortOrder).put("isFavorite", t.isFavorite)
                    .put("lastPlayedAt", t.lastPlayedAt).put("playCount", t.playCount)
                    .put("lyricsSynced", t.lyricsSynced ?: JSONObject.NULL)
                    .put("lyricsPlain", t.lyricsPlain ?: JSONObject.NULL))
            } })
        }.toString()
    }.getOrElse { "" }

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
            val db = AppDatabase.getInstance(app)
            val playlistId = "local_audio_library"
            val existing = db.playlistDao().getById(playlistId)
            val imported = mutableListOf<TrackEntity>()
            uris.take(500).forEach { uri ->
                runCatching {
                    val key = MessageDigest.getInstance("SHA-256").digest(uri.toString().toByteArray())
                        .take(12).joinToString("") { "%02x".format(it) }
                    val old = db.trackDao().getById("${playlistId}__$key")
                    if (old != null && File(old.localAudioPath.orEmpty()).isFile) return@runCatching
                    val name = app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                        ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
                        ?: "Bài hát $key"
                    val ext = name.substringAfterLast('.', "m4a").lowercase().replace(Regex("[^a-z0-9]"), "").take(8).ifBlank { "m4a" }
                    val file = File(File(app.filesDir, "offline_audio"), "local_$key.$ext")
                    app.contentResolver.openInputStream(uri)?.use { input -> FileOutputStream(file).use { output -> input.copyTo(output) } }
                        ?: error("Không đọc được tệp")
                    val retriever = MediaMetadataRetriever()
                    val metadata = runCatching { retriever.setDataSource(app, uri); retriever }.getOrNull()
                    val title = metadata?.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
                        ?.takeIf { it.isNotBlank() } ?: name.substringBeforeLast('.')
                    val artist = metadata?.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST).orEmpty()
                    val duration = metadata?.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.div(1000) ?: 0L
                    runCatching { retriever.release() }
                    imported += TrackEntity(id = "${playlistId}__$key", playlistId = playlistId, videoId = "local_$key",
                        sourceUrl = "local://$key", title = title, artist = artist, durationSec = duration,
                        thumbnailUrl = null, localAudioPath = file.absolutePath, fileSizeBytes = file.length(),
                        cacheProgress = 100, cacheState = CacheState.CACHED, sortOrder = imported.size)
                }.onFailure { toastMessage.value = "Không thể nhập một số tệp âm thanh." }
            }
            if (imported.isNotEmpty()) {
                db.withTransaction {
                    val all = db.trackDao().getTracksForPlaylist(playlistId).associateBy { it.id }.toMutableMap()
                    imported.forEach { all[it.id] = it }
                    val tracks = all.values.sortedBy { it.title.lowercase() }.mapIndexed { i, t -> t.copy(sortOrder = i) }
                    db.playlistDao().upsert(PlaylistEntity(playlistId, "local://library", "Nhạc trên thiết bị", "Tệp cục bộ", null,
                        tracks.size, existing?.createdAt ?: System.currentTimeMillis()))
                    db.trackDao().upsertAll(tracks)
                }
                toastMessage.value = "Đã nhập ${imported.size} bài nhạc từ thiết bị."
            }
        }
    }

    init {
        connectController()
        observeStateForJs()
        scope.launch {
            ota.checkAvailableSilently()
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
            val extraFlow = combine(searchResults, isSearching, lyricsLoading, ephemeralLyrics) { sr, searching, lyrLoad, ephLyr ->
                listOf(sr, searching, lyrLoad, ephLyr)
            }
            combine(
                repo.observePlaylists(),
                repo.observeAllTracks(),
                selectedPlaylistId,
                OfflineSyncService.syncState,
                effects.state,
                ota.state,
                isImporting,
                toastMessage,
                qualityPref,
                extraFlow
            ) { values ->
                @Suppress("UNCHECKED_CAST")
                val playlists = values[0] as List<PlaylistEntity>
                @Suppress("UNCHECKED_CAST")
                val allTracks = values[1] as List<TrackEntity>
                val selPlId = values[2] as String?
                val sync = values[3] as SyncStatus
                val dsp = values[4] as com.ytaudio.offline.audio.DspState
                val otaState = values[5] as OtaState
                val importing = values[6] as Boolean
                val toast = values[7] as String?
                val quality = values[8] as AudioQualityPref
                @Suppress("UNCHECKED_CAST")
                val extras = values[9] as List<Any?>
                @Suppress("UNCHECKED_CAST")
                val sr = extras[0] as List<com.ytaudio.offline.data.network.ResolvedTrack>
                val searching = extras[1] as Boolean
                val lyrLoad = extras[2] as Boolean
                @Suppress("UNCHECKED_CAST")
                val ephLyr = extras[3] as Pair<String, com.ytaudio.offline.data.network.LyricsResult>?

                lastPlaylists = playlists
                lastTracks = allTracks
                thumbExistsCache.clear()

                val queueSnapshot = captureQueueSnapshot()
                val playback = PlaybackService.snapshot.value
                withContext(Dispatchers.Default) {
                    buildStateJson(
                        playlists, allTracks, selPlId, sync, playback, dsp, otaState, importing, toast, quality,
                        sr, searching, lyrLoad, ephLyr, queueSnapshot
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
                    buildPlaybackJson(playback, tracksRef)
                }
                pushPlaybackToWeb(jsonStr)
            }
        }
    }

    private data class QueueSnapshot(
        val items: List<JSONObject>,
        val currentIndex: Int
    )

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

    private fun buildPlaybackJson(playback: PlaybackSnapshot, allTracks: List<TrackEntity>): String {
        val currentTrackEntity = playback.trackId?.let { tid -> allTracks.firstOrNull { it.id == tid } }
        val activeThumb = currentTrackEntity?.let { thumbUrlFor(it) } ?: playback.thumbUrl
        val curVideoId = currentTrackEntity?.videoId ?: playback.trackId?.removePrefix("online_")
        val isPlayerFav = currentTrackEntity?.isFavorite
            ?: (curVideoId != null && allTracks.any { it.videoId == curVideoId && it.isFavorite })
        return JSONObject()
            .put("trackId", playback.trackId ?: JSONObject.NULL)
            .put("playlistId", playback.playlistId ?: JSONObject.NULL)
            .put("title", playback.title)
            .put("artist", playback.artist)
            .put("thumbnail", activeThumb ?: JSONObject.NULL)
            .put("codecLabel", playback.codecLabel)
            .put("isOffline", playback.isOffline)
            .put("isFavorite", isPlayerFav)
            .put("isPlaying", playback.isPlaying)
            .put("positionMs", playback.positionMs)
            .put("durationMs", playback.durationMs)
            .put("smartShuffle", playback.smartShuffle)
            .put("repeatMode", playback.repeatMode)
            .put("speed", playback.speed.toDouble())
            .put("sleepMode", playback.sleepMode)
            .put("sleepRemainingSec", playback.sleepRemainingSec)
            .put("crossfadeSec", playback.crossfadeSec)
            .toString()
    }

    private fun pushStateToWeb(jsonStr: String) {
        val js = "window.__onNativeState && window.__onNativeState(JSON.parse(${JSONObject.quote(jsonStr)}));"
        webView.post {
            webView.evaluateJavascript(js, null)
        }
    }

    private fun buildStateJson(
        playlists: List<PlaylistEntity>,
        allTracks: List<TrackEntity>,
        selPlId: String?,
        sync: SyncStatus,
        playback: PlaybackSnapshot,
        dsp: com.ytaudio.offline.audio.DspState,
        otaState: OtaState,
        importing: Boolean,
        toast: String?,
        quality: AudioQualityPref,
        sr: List<com.ytaudio.offline.data.network.ResolvedTrack>,
        searching: Boolean,
        lyrLoad: Boolean,
        ephLyr: Pair<String, com.ytaudio.offline.data.network.LyricsResult>?,
        queueSnapshot: QueueSnapshot = QueueSnapshot(emptyList(), -1)
    ): String {
        val activePlaylistId = selPlId?.takeIf { id -> playlists.any { it.id == id } }
            ?: playlists.firstOrNull()?.id

        val root = JSONObject()
        root.put("activePlaylistId", activePlaylistId ?: JSONObject.NULL)
        root.put("isImporting", importing)
        root.put("toast", toast ?: JSONObject.NULL)
        root.put("audioQuality", quality.name)
        root.put("cacheBytes", repo.cacheManager.totalCacheBytes())

        val plArr = JSONArray()
        playlists.forEach { pl ->
            val plTracks = allTracks.filter { it.playlistId == pl.id }
            val cachedCount = plTracks.count { it.cacheState == CacheState.CACHED }
            val failedCount = plTracks.count { it.cacheState == CacheState.FAILED }
            val cover = plTracks.firstOrNull { !it.localThumbPath.isNullOrBlank() }?.let { thumbUrlFor(it) }
                ?: pl.thumbnailUrl
            plArr.put(
                JSONObject()
                    .put("id", pl.id)
                    .put("title", pl.title)
                    .put("uploader", pl.uploader)
                    .put("sourceUrl", pl.sourceUrl)
                    .put("thumbnail", cover ?: JSONObject.NULL)
                    .put("trackCount", plTracks.size)
                    .put("cachedCount", cachedCount)
                    .put("failedCount", failedCount)
            )
        }
        root.put("playlists", plArr)

        val trArr = JSONArray()
        if (activePlaylistId != null) {
            allTracks.filter { it.playlistId == activePlaylistId }.forEach { tr ->
                trArr.put(trackToJson(tr))
            }
        }
        root.put("tracks", trArr)

        val favArr = JSONArray()
        allTracks.filter { it.isFavorite }
            .groupBy { it.videoId }
            .map { (_, rows) -> rows.firstOrNull { it.cacheState == CacheState.CACHED } ?: rows.first() }
            .forEach { tr ->
                favArr.put(trackToJson(tr))
            }
        root.put("favorites", favArr)

        val histArr = JSONArray()
        allTracks.filter { it.lastPlayedAt > 0L }
            .sortedByDescending { it.lastPlayedAt }
            .groupBy { it.videoId }
            .map { (_, rows) -> rows.firstOrNull { it.cacheState == CacheState.CACHED } ?: rows.first() }
            .take(40)
            .forEach { tr ->
                histArr.put(trackToJson(tr))
            }
        root.put("history", histArr)

        val queueArr = JSONArray()
        queueSnapshot.items.forEach { queueArr.put(it) }
        root.put("queue", queueArr)
        root.put("currentQueueIndex", queueSnapshot.currentIndex)

        root.put(
            "sync",
            JSONObject()
                .put("isRunning", sync.isRunning)
                .put("isPaused", sync.isPaused)
                .put("playlistId", sync.playlistId ?: JSONObject.NULL)
                .put("completedCount", sync.completedCount)
                .put("totalCount", sync.totalCount)
                .put("currentTitle", sync.currentTitle)
        )

        val currentTrackEntity = playback.trackId?.let { tid -> allTracks.firstOrNull { it.id == tid } }
        val activeThumb = currentTrackEntity?.let { thumbUrlFor(it) } ?: playback.thumbUrl
        val curVideoId = currentTrackEntity?.videoId ?: playback.trackId?.removePrefix("online_")
        val isPlayerFav = currentTrackEntity?.isFavorite
            ?: (curVideoId != null && allTracks.any { it.videoId == curVideoId && it.isFavorite })

        root.put(
            "player",
            JSONObject()
                .put("trackId", playback.trackId ?: JSONObject.NULL)
                .put("playlistId", playback.playlistId ?: JSONObject.NULL)
                .put("title", playback.title)
                .put("artist", playback.artist)
                .put("thumbnail", activeThumb ?: JSONObject.NULL)
                .put("codecLabel", playback.codecLabel)
                .put("isOffline", playback.isOffline)
                .put("isFavorite", isPlayerFav)
                .put("isPlaying", playback.isPlaying)
                .put("positionMs", playback.positionMs)
                .put("durationMs", playback.durationMs)
                .put("smartShuffle", playback.smartShuffle)
                .put("repeatMode", playback.repeatMode)
                .put("speed", playback.speed.toDouble())
                .put("sleepMode", playback.sleepMode)
                .put("sleepRemainingSec", playback.sleepRemainingSec)
                .put("crossfadeSec", playback.crossfadeSec)
        )

        // Synced/Plain lyrics for currently playing track
        val activeSynced = currentTrackEntity?.lyricsSynced
            ?: ephLyr?.takeIf { it.first == playback.trackId }?.second?.syncedLyrics
        val activePlain = currentTrackEntity?.lyricsPlain
            ?: ephLyr?.takeIf { it.first == playback.trackId }?.second?.plainLyrics
        root.put(
            "lyrics",
            JSONObject()
                .put("trackId", playback.trackId ?: JSONObject.NULL)
                .put("isLoading", lyrLoad)
                .put("synced", activeSynced ?: JSONObject.NULL)
                .put("plain", activePlain ?: JSONObject.NULL)
        )

        // Online search results
        root.put("isSearching", searching)
        val searchArr = JSONArray()
        sr.forEach { item ->
            val cachedMatch = allTracks.firstOrNull { it.videoId == item.videoId && it.cacheState == CacheState.CACHED }
            val isFavMatch = allTracks.any { it.videoId == item.videoId && it.isFavorite }
            searchArr.put(
                JSONObject()
                    .put("videoId", item.videoId)
                    .put("title", item.title)
                    .put("artist", item.artist)
                    .put("durationSec", item.durationSec)
                    .put("durationText", YouTubeExtractor.formatDuration(item.durationSec))
                    .put("thumbnail", item.thumbnailUrl ?: JSONObject.NULL)
                    .put("isCached", cachedMatch != null)
                    .put("isFavorite", isFavMatch)
            )
        }
        root.put("searchResults", searchArr)

        // 109 Hz Wrapped listening stats
        val uniqueTracks = allTracks.distinctBy { it.videoId }
        val totalPlays = uniqueTracks.sumOf { it.playCount }
        val totalMinutes = uniqueTracks.sumOf { (it.playCount.toLong() * it.durationSec) } / 60L
        val topArtistsArr = JSONArray()
        uniqueTracks
            .filter { it.playCount > 0 || it.isFavorite }
            .groupBy { it.artist.ifBlank { "YouTube" } }
            .map { (artist, list) -> Triple(artist, list.sumOf { it.playCount }, list.firstOrNull()?.let { thumbUrlFor(it) }) }
            .sortedByDescending { it.second }
            .take(6)
            .forEach { (artist, plays, thumb) ->
                topArtistsArr.put(
                    JSONObject()
                        .put("artist", artist)
                        .put("plays", plays)
                        .put("thumbnail", thumb ?: JSONObject.NULL)
                )
            }
        val topTracksArr = JSONArray()
        uniqueTracks
            .filter { it.playCount > 0 }
            .sortedByDescending { it.playCount }
            .take(5)
            .forEach { tr -> topTracksArr.put(trackToJson(tr)) }
        root.put(
            "stats",
            JSONObject()
                .put("totalPlays", totalPlays)
                .put("totalMinutes", totalMinutes)
                .put("cachedCount", uniqueTracks.count { it.cacheState == CacheState.CACHED })
                .put("totalUniqueTracks", uniqueTracks.size)
                .put("favoriteCount", uniqueTracks.count { it.isFavorite })
                .put("topArtists", topArtistsArr)
                .put("topTracks", topTracksArr)
        )

        val bandsArr = JSONArray()
        dsp.bands.forEach { b ->
            bandsArr.put(
                JSONObject()
                    .put("index", b.index)
                    .put("freqHz", b.centerFreqHz)
                    .put("levelMb", b.levelMb)
                    .put("minMb", b.minMb)
                    .put("maxMb", b.maxMb)
            )
        }
        root.put(
            "dsp",
            JSONObject()
                .put("enabled", dsp.enabled)
                .put("presetId", dsp.presetId)
                .put("bassStrength", dsp.bassStrength)
                .put("loudnessGainMb", dsp.loudnessGainMb)
                .put("bands", bandsArr)
        )

        root.put(
            "ota",
            JSONObject()
                .put("manifestUrl", otaState.manifestUrl)
                .put("activeVersion", otaState.activeVersion)
                .put("availableVersion", otaState.availableVersion ?: JSONObject.NULL)
                .put("availableNotes", otaState.availableNotes)
                .put("isCustomBundleActive", otaState.isCustomBundleActive)
                .put("isChecking", otaState.isChecking)
                .put("lastStatus", otaState.lastStatus)
        )

        return root.toString()
    }

    private fun trackToJson(tr: TrackEntity): JSONObject =
        JSONObject()
            .put("id", tr.id)
            .put("playlistId", tr.playlistId)
            .put("videoId", tr.videoId)
            .put("title", tr.title)
            .put("artist", tr.artist)
            .put("durationSec", tr.durationSec)
            .put("durationText", YouTubeExtractor.formatDuration(tr.durationSec))
            .put("thumbnail", thumbUrlFor(tr) ?: JSONObject.NULL)
            .put("codec", tr.codecInfo ?: "")
            .put("bitrateKbps", tr.bitrateKbps)
            .put("fileSizeBytes", tr.fileSizeBytes)
            .put("cacheProgress", tr.cacheProgress)
            .put("cacheState", tr.cacheState.name)
            .put("isFavorite", tr.isFavorite)
            .put("lastPlayedAt", tr.lastPlayedAt)
            .put("playCount", tr.playCount)
            .put("error", tr.errorMessage ?: JSONObject.NULL)

    private fun thumbUrlFor(track: TrackEntity): String? {
        val rawPath = track.localThumbPath?.takeIf { it.isNotBlank() }
        if (rawPath != null) {
            val exists = thumbExistsCache.getOrPut(rawPath) {
                val f = File(rawPath)
                f.isFile && f.length() > 0L
            }
            if (exists) {
                return "https://appassets.androidplatform.net/thumbs/${File(rawPath).name}"
            }
        }
        return track.thumbnailUrl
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
            val imp = isImporting.value
            val toast = toastMessage.value
            val qual = qualityPref.value
            val sr = searchResults.value
            val searching = isSearching.value
            val lyrLoad = lyricsLoading.value
            val ephLyr = ephemeralLyrics.value
            val json = withContext(Dispatchers.Default) {
                buildStateJson(
                    playlists, tracks, selPl, sync, playback, dsp, otaSt, imp, toast, qual,
                    sr, searching, lyrLoad, ephLyr, qSnap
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
                repo.importYouTubeLink(url)
            }.onSuccess { playlist ->
                selectedPlaylistId.value = playlist.id
                OfflineSyncService.startSync(app, playlist.id)
                toastMessage.value = "Đã thêm \"${playlist.title}\" (${playlist.trackCount} bài) và bắt đầu lưu offline."
            }.onFailure { err ->
                toastMessage.value = "Lỗi: ${err.message ?: "Không đọc được link"}"
            }
            isImporting.value = false
        }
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
                OfflineSyncService.startSync(app, track.playlistId)
                toastMessage.value = "Đang tải lại: ${track.title}"
            }
        }
    }

    @JavascriptInterface
    fun removeTrackCache(trackId: String) {
        scope.launch {
            repo.removeSingleTrackCache(trackId)
            toastMessage.value = "Đã xóa bản cache của bài hát khỏi bộ nhớ."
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
            ctrl.addMediaItem(insertPos, buildLocalMediaItem(tr))
            toastMessage.value = "Đã thêm \"${tr.title}\" vào phát tiếp theo."
        }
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
    fun clearSearchResults() {
        searchJob?.cancel()
        searchResults.value = emptyList()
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
    fun removeTrackFromPlaylist(trackId: String) {
        scope.launch {
            repo.removeTrackFromPlaylist(trackId)
            toastMessage.value = "Đã xóa bài khỏi playlist."
        }
    }

    @JavascriptInterface
    fun fetchLyrics(trackId: String) {
        lyricsJob?.cancel()
        lyricsJob = scope.launch {
            lyricsLoading.value = true
            try {
                val stored = repo.fetchAndSaveLyrics(trackId)
                if (stored != null) return@launch

                // Fallback for online-streamed tracks not yet saved to Room
                val snap = PlaybackService.snapshot.value
                if (snap.trackId == trackId && snap.title.isNotBlank()) {
                    val res = com.ytaudio.offline.data.network.LyricsClient.fetchLyrics(
                        rawTitle = snap.title,
                        rawArtist = snap.artist,
                        durationSec = snap.durationMs / 1000L
                    )
                    if (res != null) {
                        ephemeralLyrics.value = trackId to res
                    } else {
                        toastMessage.value = "Chưa tìm thấy lời bài hát này trên LRCLIB."
                    }
                } else {
                    toastMessage.value = "Chưa tìm thấy lời bài hát này trên LRCLIB."
                }
            } catch (_: Throwable) {
                toastMessage.value = "Không thể tải lời bài hát lúc này."
            } finally {
                lyricsLoading.value = false
            }
        }
    }

    private fun buildLocalMediaItem(track: TrackEntity): MediaItem {
        val fileUri = Uri.fromFile(File(track.localAudioPath!!))
        val artworkUri = track.localThumbPath?.let { File(it) }?.takeIf { it.exists() }?.let { Uri.fromFile(it) }
            ?: track.thumbnailUrl?.let { Uri.parse(it) }
        val codecLabel = if (track.bitrateKbps > 0 && !track.codecInfo.isNullOrBlank()) {
            "${track.codecInfo.uppercase()} · ${track.bitrateKbps} KBPS"
        } else {
            track.codecInfo?.uppercase() ?: "OFFLINE"
        }
        val extras = Bundle().apply {
            putBoolean("is_offline", true)
            putString("playlist_id", track.playlistId)
            putString("thumb_url", thumbUrlFor(track))
            putString("codec_label", codecLabel)
        }
        return MediaItem.Builder()
            .setMediaId(track.id)
            .setUri(fileUri)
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

    private fun buildStreamMediaItem(track: TrackEntity, streamUrl: String, codecLabel: String): MediaItem {
        val artworkUri = track.thumbnailUrl?.let { Uri.parse(it) }
        val extras = Bundle().apply {
            putBoolean("is_offline", false)
            putString("playlist_id", track.playlistId)
            putString("thumb_url", thumbUrlFor(track))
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
