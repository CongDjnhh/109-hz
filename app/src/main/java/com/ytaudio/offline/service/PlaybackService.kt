package com.ytaudio.offline.service

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.ShuffleOrder
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import com.ytaudio.offline.App
import com.ytaudio.offline.audio.SmartShuffleEngine
import com.ytaudio.offline.audio.SmartTrackRef
import com.ytaudio.offline.data.model.CacheState
import com.ytaudio.offline.data.model.TrackEntity
import com.ytaudio.offline.data.network.OkHttpDownloader
import com.ytaudio.offline.ui.MainActivity
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class PlaybackSnapshot(
    val trackId: String? = null,
    val playlistId: String? = null,
    val title: String = "Chưa phát bài nào",
    val artist: String = "Chọn hoặc dán link playlist YouTube",
    val thumbUrl: String? = null,
    val codecLabel: String = "",
    val isOffline: Boolean = false,
    val isPlaying: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val smartShuffle: Boolean = false,
    val repeatMode: Int = Player.REPEAT_MODE_ALL,
    val speed: Float = 1.0f,
    val sleepMode: String = "OFF",
    val sleepRemainingSec: Long = 0L,
    val crossfadeSec: Int = 0,
    val lastError: String? = null
)

class PlaybackService : MediaSessionService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var mediaSession: MediaSession? = null
    private var player: ExoPlayer? = null
    private var sleepTimerJob: Job? = null
    private var sleepEndOfTrack: Boolean = false
    private var tickerJob: Job? = null
    private var crossfadeSec: Int = 0
    val isTickerActive: Boolean
        get() = tickerJob?.isActive == true
    private var baseHeadroomVolume: Float = 1.0f

    private val prefs by lazy {
        getSharedPreferences("yt_playback_prefs", Context.MODE_PRIVATE)
    }

    @OptIn(UnstableApi::class)
    override fun onCreate() {
        super.onCreate()

        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()

        // 32-bit float PCM pipeline avoids 16-bit quantization/clipping distortion
        val renderersFactory = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean
            ): AudioSink {
                return DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(true)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .build()
            }
        }.setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)

        val httpFactory = DefaultHttpDataSource.Factory()
            .setUserAgent(OkHttpDownloader.USER_AGENT)
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(20_000)
        val mediaSourceFactory = DefaultMediaSourceFactory(DefaultDataSource.Factory(this, httpFactory))

        val exo = ExoPlayer.Builder(this, renderersFactory)
            .setMediaSourceFactory(mediaSourceFactory)
            .setAudioAttributes(audioAttributes, true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build()

        val savedSpeed = prefs.getFloat("playback_speed", 1.0f).coerceIn(0.75f, 2.0f)
        val savedRepeat = prefs.getInt("repeat_mode", Player.REPEAT_MODE_ALL)
        val savedShuffle = prefs.getBoolean("smart_shuffle", false)
        crossfadeSec = prefs.getInt("crossfade_sec", 0).coerceIn(0, 12)

        exo.setPlaybackSpeed(savedSpeed)
        exo.repeatMode = savedRepeat
        exo.shuffleModeEnabled = savedShuffle

        val effects = (application as App).audioEffects
        effects.onRecommendedVolumeScaleChanged = { scale ->
            baseHeadroomVolume = scale
            serviceScope.launch {
                if (sleepTimerJob == null) {
                    player?.volume = baseHeadroomVolume
                }
            }
        }
        baseHeadroomVolume = effects.computeHeadroomScale(effects.state.value)
        exo.volume = baseHeadroomVolume

        if (exo.audioSessionId > 0) {
            effects.attachToSession(exo.audioSessionId)
        }

        exo.addListener(object : Player.Listener {
            override fun onAudioSessionIdChanged(audioSessionId: Int) {
                effects.attachToSession(audioSessionId)
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying && _snapshot.value.lastError != null) {
                    _snapshot.value = _snapshot.value.copy(lastError = null)
                }
                if (isPlaying) {
                    startPlaybackTicker(exo)
                } else {
                    stopPlaybackTicker()
                    saveLastPosition()
                }
                emitSnapshot()
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                if (_snapshot.value.lastError != null) {
                    _snapshot.value = _snapshot.value.copy(lastError = null)
                }
                mediaItem?.mediaId?.takeIf { it.isNotBlank() }?.let { id ->
                    serviceScope.launch(Dispatchers.IO) {
                        runCatching { (application as App).repository.recordTrackPlayed(id) }
                    }
                }
                emitSnapshot()
                saveLastPosition()
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (sleepEndOfTrack && !playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM) {
                    sleepEndOfTrack = false
                    exo.pauseAtEndOfMediaItems = false
                    _snapshot.value = _snapshot.value.copy(sleepMode = "OFF", sleepRemainingSec = 0L)
                    emitSnapshot()
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY && _snapshot.value.lastError != null) {
                    _snapshot.value = _snapshot.value.copy(lastError = null)
                }
                if (sleepEndOfTrack && playbackState == Player.STATE_ENDED) {
                    sleepEndOfTrack = false
                    exo.pauseAtEndOfMediaItems = false
                    _snapshot.value = _snapshot.value.copy(sleepMode = "OFF", sleepRemainingSec = 0L)
                }
                emitSnapshot()
            }

            override fun onPlayerError(error: PlaybackException) {
                val detail = error.cause?.localizedMessage?.takeIf { it.isNotBlank() }
                    ?: error.localizedMessage
                    ?: error.errorCodeName
                _snapshot.value = _snapshot.value.copy(
                    isPlaying = false,
                    lastError = "${error.errorCodeName}: $detail"
                )
                emitSnapshot()
            }

            override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
                emitSnapshot()
            }

            override fun onRepeatModeChanged(repeatMode: Int) {
                emitSnapshot()
            }
        })

        player = exo

        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val callback = object : MediaSession.Callback {
            override fun onConnect(
                session: MediaSession,
                controller: MediaSession.ControllerInfo
            ): MediaSession.ConnectionResult {
                val sessionCommands = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
                    .add(SessionCommand(CMD_APPLY_SMART_SHUFFLE, Bundle.EMPTY))
                    .add(SessionCommand(CMD_CYCLE_REPEAT, Bundle.EMPTY))
                    .add(SessionCommand(CMD_SET_SPEED, Bundle.EMPTY))
                    .add(SessionCommand(CMD_SET_SLEEP_TIMER, Bundle.EMPTY))
                    .add(SessionCommand(CMD_SET_CROSSFADE, Bundle.EMPTY))
                    .add(SessionCommand(CMD_EMIT_SNAPSHOT, Bundle.EMPTY))
                    .add(SessionCommand(CMD_RESTORE_SESSION, Bundle.EMPTY))
                    .build()
                return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                    .setAvailableSessionCommands(sessionCommands)
                    .build()
            }

            override fun onCustomCommand(
                session: MediaSession,
                controller: MediaSession.ControllerInfo,
                customCommand: SessionCommand,
                args: Bundle
            ): ListenableFuture<SessionResult> {
                when (customCommand.customAction) {
                    CMD_APPLY_SMART_SHUFFLE -> applySmartShuffle(args.getBoolean(ARG_ENABLED, false))
                    CMD_CYCLE_REPEAT -> cycleRepeatMode()
                    CMD_SET_SPEED -> setPlaybackSpeed(args.getFloat(ARG_SPEED, 1.0f))
                    CMD_SET_SLEEP_TIMER -> setSleepTimer(args.getString(ARG_SLEEP_MODE, "OFF"))
                    CMD_SET_CROSSFADE -> setCrossfadeSeconds(args.getInt(ARG_CROSSFADE_SEC, 0))
                    CMD_EMIT_SNAPSHOT -> emitSnapshot()
                    CMD_RESTORE_SESSION -> restoreLastSessionIfEmpty()
                }
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }

            override fun onPlaybackResumption(
                mediaSession: MediaSession,
                controller: MediaSession.ControllerInfo
            ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
                val future = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
                serviceScope.launch {
                    val restored = loadSavedSessionItems()
                    if (restored != null) {
                        future.set(restored)
                    } else {
                        future.set(MediaSession.MediaItemsWithStartPosition(emptyList(), C.INDEX_UNSET, C.TIME_UNSET))
                    }
                }
                return future
            }
        }

        mediaSession = MediaSession.Builder(this, exo)
            .setSessionActivity(openAppIntent)
            .setCallback(callback)
            .build()

        emitSnapshot()
        restoreLastSessionIfEmpty()
    }

    @OptIn(UnstableApi::class)
    private suspend fun loadSavedSessionItems(): MediaSession.MediaItemsWithStartPosition? {
        val savedPlId = prefs.getString("last_playlist_id", null) ?: return null
        val savedTrackId = prefs.getString("last_track_id", null) ?: return null
        val savedPos = prefs.getLong("last_position_ms", 0L).coerceAtLeast(0L)
        val repo = (application as? App)?.repository ?: return null
        val tracks = runCatching { repo.getTracksForPlaylist(savedPlId) }.getOrNull().orEmpty()
        val cached = tracks.filter { isPlayableLocalTrack(it) }
        val startIdx = cached.indexOfFirst { it.id == savedTrackId }
        if (cached.isEmpty() || startIdx < 0) return null
        return MediaSession.MediaItemsWithStartPosition(
            cached.map { buildLocalMediaItem(it) },
            startIdx,
            savedPos
        )
    }

    @OptIn(UnstableApi::class)
    fun restoreLastSessionIfEmpty() {
        val exo = player ?: return
        if (exo.mediaItemCount > 0) return
        serviceScope.launch {
            if (exo.mediaItemCount > 0) return@launch
            val restored = loadSavedSessionItems() ?: return@launch
            if (exo.mediaItemCount == 0 && restored.mediaItems.isNotEmpty()) {
                exo.setMediaItems(restored.mediaItems, restored.startIndex, restored.startPositionMs)
                exo.prepare()
                exo.pause()
                emitSnapshot()
            }
        }
    }

    private fun startPlaybackTicker(exo: ExoPlayer) {
        if (tickerJob?.isActive == true) return
        tickerJob = serviceScope.launch {
            var ticks = 0
            while (exo.isPlaying) {
                applyCrossfadeEnvelope(exo)
                emitSnapshot()
                ticks++
                if (ticks % 12 == 0) {
                    saveLastPosition()
                }
                delay(250L)
            }
        }
    }

    private fun stopPlaybackTicker() {
        tickerJob?.cancel()
        tickerJob = null
    }

    @OptIn(UnstableApi::class)
    fun applySmartShuffle(enabled: Boolean) {
        val exo = player ?: return
        prefs.edit().putBoolean("smart_shuffle", enabled).apply()
        exo.shuffleModeEnabled = enabled
        if (enabled && exo.mediaItemCount > 1) {
            val refs = (0 until exo.mediaItemCount).map { idx ->
                val item = exo.getMediaItemAt(idx)
                SmartTrackRef(
                    id = item.mediaId,
                    artist = item.mediaMetadata.artist?.toString().orEmpty()
                )
            }
            val order = SmartShuffleEngine.buildSmartShuffleOrder(refs, exo.currentMediaItemIndex)
            exo.setShuffleOrder(ShuffleOrder.DefaultShuffleOrder(order, System.currentTimeMillis()))
        }
        emitSnapshot()
    }

    fun setPlaybackSpeed(speed: Float) {
        val clamped = speed.coerceIn(0.75f, 2.0f)
        prefs.edit().putFloat("playback_speed", clamped).apply()
        player?.setPlaybackSpeed(clamped)
        emitSnapshot()
    }

    fun cycleRepeatMode() {
        val exo = player ?: return
        val next = when (exo.repeatMode) {
            Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
            Player.REPEAT_MODE_ONE -> Player.REPEAT_MODE_OFF
            else -> Player.REPEAT_MODE_ALL
        }
        exo.repeatMode = next
        prefs.edit().putInt("repeat_mode", next).apply()
        emitSnapshot()
    }

    fun setCrossfadeSeconds(seconds: Int) {
        crossfadeSec = seconds.coerceIn(0, 12)
        prefs.edit().putInt("crossfade_sec", crossfadeSec).apply()
        if (crossfadeSec == 0 && sleepTimerJob == null) {
            player?.volume = baseHeadroomVolume
        }
        emitSnapshot()
    }

    private fun applyCrossfadeEnvelope(exo: ExoPlayer) {
        if (sleepTimerJob != null) return
        val fadeMs = crossfadeSec * 1000L
        if (fadeMs <= 0L || !exo.isPlaying) {
            if (exo.volume != baseHeadroomVolume) exo.volume = baseHeadroomVolume
            return
        }
        val dur = exo.duration
        val pos = exo.currentPosition
        if (dur <= fadeMs * 2L || pos < 0L) {
            exo.volume = baseHeadroomVolume
            return
        }
        val remaining = dur - pos
        val gain = when {
            pos < fadeMs -> (pos.toFloat() / fadeMs.toFloat()).coerceIn(0.08f, 1.0f)
            remaining < fadeMs -> (remaining.toFloat() / fadeMs.toFloat()).coerceIn(0.08f, 1.0f)
            else -> 1.0f
        }
        exo.volume = baseHeadroomVolume * gain
    }

    @OptIn(UnstableApi::class)
    fun setSleepTimer(mode: String) {
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        sleepEndOfTrack = false
        player?.pauseAtEndOfMediaItems = false
        player?.volume = baseHeadroomVolume

        when (mode) {
            "END_OF_TRACK" -> {
                sleepEndOfTrack = true
                player?.pauseAtEndOfMediaItems = true
                _snapshot.value = _snapshot.value.copy(sleepMode = "END_OF_TRACK", sleepRemainingSec = 0L)
            }
            "15M", "30M", "60M" -> {
                val mins = mode.removeSuffix("M").toLongOrNull() ?: 15L
                var remaining = mins * 60L
                _snapshot.value = _snapshot.value.copy(sleepMode = mode, sleepRemainingSec = remaining)
                sleepTimerJob = serviceScope.launch {
                    while (remaining > 0L) {
                        delay(1000L)
                        remaining--
                        if (remaining <= 2L) {
                            player?.volume = baseHeadroomVolume * (remaining.toFloat() / 3f).coerceIn(0.1f, 1.0f)
                        }
                        _snapshot.value = _snapshot.value.copy(sleepRemainingSec = remaining)
                    }
                    player?.pause()
                    player?.volume = baseHeadroomVolume
                    _snapshot.value = _snapshot.value.copy(sleepMode = "OFF", sleepRemainingSec = 0L)
                }
            }
            else -> {
                _snapshot.value = _snapshot.value.copy(sleepMode = "OFF", sleepRemainingSec = 0L)
            }
        }
    }

    private fun saveLastPosition() {
        val exo = player ?: return
        val item = exo.currentMediaItem ?: return
        val extras = item.mediaMetadata.extras
        val playlistId = extras?.getString("playlist_id")
        prefs.edit()
            .putString("last_track_id", item.mediaId)
            .putString("last_playlist_id", playlistId)
            .putLong("last_position_ms", exo.currentPosition.coerceAtLeast(0L))
            .apply()
    }

    fun emitSnapshot() {
        val exo = player ?: return
        val item = exo.currentMediaItem
        val extras = item?.mediaMetadata?.extras
        val cur = _snapshot.value
        _snapshot.value = cur.copy(
            trackId = item?.mediaId,
            playlistId = extras?.getString("playlist_id"),
            title = item?.mediaMetadata?.title?.toString() ?: cur.title,
            artist = item?.mediaMetadata?.artist?.toString() ?: cur.artist,
            thumbUrl = extras?.getString("thumb_url"),
            codecLabel = extras?.getString("codec_label").orEmpty(),
            isOffline = extras?.getBoolean("is_offline", false) ?: false,
            isPlaying = exo.isPlaying,
            positionMs = exo.currentPosition.coerceAtLeast(0L),
            durationMs = exo.duration.coerceAtLeast(0L),
            smartShuffle = exo.shuffleModeEnabled,
            repeatMode = exo.repeatMode,
            speed = exo.playbackParameters.speed,
            crossfadeSec = crossfadeSec
        )
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? {
        return mediaSession
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val exo = player
        if (exo == null || !exo.playWhenReady || exo.mediaItemCount == 0 ||
            exo.playbackState == Player.STATE_ENDED
        ) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        saveLastPosition()
        tickerJob?.cancel()
        sleepTimerJob?.cancel()
        serviceScope.cancel()
        val effects = (application as? App)?.audioEffects
        if (effects != null) {
            effects.onRecommendedVolumeScaleChanged = null
            effects.release()
        }
        mediaSession?.run {
            player.release()
            release()
            mediaSession = null
        }
        player = null
        super.onDestroy()
    }

    companion object {
        const val CMD_APPLY_SMART_SHUFFLE = "com.ytaudio.offline.CMD_APPLY_SMART_SHUFFLE"
        const val CMD_CYCLE_REPEAT = "com.ytaudio.offline.CMD_CYCLE_REPEAT"
        const val CMD_SET_SPEED = "com.ytaudio.offline.CMD_SET_SPEED"
        const val CMD_SET_SLEEP_TIMER = "com.ytaudio.offline.CMD_SET_SLEEP_TIMER"
        const val CMD_SET_CROSSFADE = "com.ytaudio.offline.CMD_SET_CROSSFADE"
        const val CMD_EMIT_SNAPSHOT = "com.ytaudio.offline.CMD_EMIT_SNAPSHOT"
        const val CMD_RESTORE_SESSION = "com.ytaudio.offline.CMD_RESTORE_SESSION"

        const val ARG_ENABLED = "enabled"
        const val ARG_SPEED = "speed"
        const val ARG_SLEEP_MODE = "sleep_mode"
        const val ARG_CROSSFADE_SEC = "crossfade_sec"

        private val _snapshot = MutableStateFlow(PlaybackSnapshot())
        val snapshot: StateFlow<PlaybackSnapshot> = _snapshot.asStateFlow()

        internal fun isPlayableLocalTrack(track: TrackEntity): Boolean {
            if (track.cacheState != CacheState.CACHED || track.localAudioPath.isNullOrBlank()) return false
            val f = File(track.localAudioPath)
            return f.isFile && f.length() >= 1024L
        }

        internal fun buildLocalMediaItem(track: TrackEntity): MediaItem {
            val fileUri = Uri.fromFile(File(track.localAudioPath!!))
            val thumbFile = track.localThumbPath?.let { File(it) }?.takeIf { it.isFile && it.length() > 0L }
            val artworkUri = thumbFile?.let { Uri.fromFile(it) } ?: track.thumbnailUrl?.let { Uri.parse(it) }
            val thumbUrl = thumbFile?.let { "https://appassets.androidplatform.net/thumbs/${it.name}" } ?: track.thumbnailUrl
            val codecLabel = if (track.bitrateKbps > 0 && !track.codecInfo.isNullOrBlank()) {
                "${track.codecInfo.uppercase()} · ${track.bitrateKbps} KBPS"
            } else {
                track.codecInfo?.uppercase() ?: "OFFLINE"
            }
            val extras = Bundle().apply {
                putBoolean("is_offline", true)
                putString("playlist_id", track.playlistId)
                putString("thumb_url", thumbUrl)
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
    }
}
