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
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import com.ytaudio.offline.App
import com.ytaudio.offline.R
import com.ytaudio.offline.audio.SmartShuffleEngine
import com.ytaudio.offline.audio.SmartTrackRef
import com.ytaudio.offline.data.model.CacheState
import com.ytaudio.offline.data.model.TrackEntity
import com.ytaudio.offline.data.network.OkHttpDownloader
import com.ytaudio.offline.ui.MainActivity
import com.ytaudio.offline.widget.MusicWidgetProvider
import java.io.File
import kotlin.math.cos
import kotlin.math.sin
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

object CrossfadeCurve {
    fun equalPowerGains(progress: Float): Pair<Float, Float> {
        val t = if (progress.isNaN()) 0f else progress.coerceIn(0f, 1f)
        val angle = t.toDouble() * (Math.PI / 2.0)
        val fadeOut = cos(angle).toFloat().coerceIn(0f, 1f)
        val fadeIn = sin(angle).toFloat().coerceIn(0f, 1f)
        return fadeOut to fadeIn
    }
}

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
    private var primaryPlayerListener: Player.Listener? = null
    private var crossfadePlayer: ExoPlayer? = null
    private var crossfadeErrorListener: Player.Listener? = null
    private var crossfadeTargetIndex: Int = C.INDEX_UNSET
    private var crossfadeTargetMediaId: String? = null
    private var crossfadeSourceMediaId: String? = null
    private var lastHandedOffMediaId: String? = null
    private var isCrossfadeHandingOff: Boolean = false
    private var isActivelyCrossfading: Boolean = false
    private var unshuffledQueueItems: List<MediaItem>? = null
    private var playbackAudioAttributes: AudioAttributes? = null
    private var sleepTimerJob: Job? = null
    private var sleepEndOfTrack: Boolean = false
    private var tickerJob: Job? = null
    private var crossfadeSec: Int = 0
    val isTickerActive: Boolean
        get() = tickerJob?.isActive == true
    internal val hasActiveCrossfadePlayer: Boolean
        get() = crossfadePlayer != null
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
        playbackAudioAttributes = audioAttributes

        // 32-bit float PCM pipeline avoids 16-bit quantization/clipping distortion
        val renderersFactory = createAudioRenderersFactory()
        val mediaSourceFactory = createMediaSourceFactory()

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
                if (sleepTimerJob == null && !isActivelyCrossfading) {
                    player?.volume = baseHeadroomVolume
                }
            }
        }
        baseHeadroomVolume = effects.computeHeadroomScale(effects.state.value)
        exo.volume = baseHeadroomVolume

        if (exo.audioSessionId > 0) {
            effects.attachToSession(exo.audioSessionId)
        }

        val listener = createPrimaryPlayerListener(exo)
        primaryPlayerListener = listener
        exo.addListener(listener)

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
                    .add(SessionCommand(CMD_TOGGLE_SHUFFLE, Bundle.EMPTY))
                    .add(SessionCommand(CMD_APPLY_SMART_SHUFFLE, Bundle.EMPTY))
                    .add(SessionCommand(CMD_SYNC_IDENTITY_SHUFFLE, Bundle.EMPTY))
                    .add(SessionCommand(CMD_CYCLE_REPEAT, Bundle.EMPTY))
                    .add(SessionCommand(CMD_SET_SPEED, Bundle.EMPTY))
                    .add(SessionCommand(CMD_SET_SLEEP_TIMER, Bundle.EMPTY))
                    .add(SessionCommand(CMD_SET_CROSSFADE, Bundle.EMPTY))
                    .add(SessionCommand(CMD_EMIT_SNAPSHOT, Bundle.EMPTY))
                    .add(SessionCommand(CMD_RESTORE_SESSION, Bundle.EMPTY))
                    .build()
                return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                    .setAvailableSessionCommands(sessionCommands)
                    .setMediaButtonPreferences(
                        buildMediaButtonPreferences(
                            shuffleOn = player?.shuffleModeEnabled ?: false,
                            repeatMode = player?.repeatMode ?: Player.REPEAT_MODE_ALL
                        )
                    )
                    .build()
            }

            override fun onCustomCommand(
                session: MediaSession,
                controller: MediaSession.ControllerInfo,
                customCommand: SessionCommand,
                args: Bundle
            ): ListenableFuture<SessionResult> {
                when (customCommand.customAction) {
                    CMD_TOGGLE_SHUFFLE -> applySmartShuffle(!(player?.shuffleModeEnabled ?: false))
                    CMD_APPLY_SMART_SHUFFLE -> applySmartShuffle(args.getBoolean(ARG_ENABLED, false))
                    CMD_SYNC_IDENTITY_SHUFFLE -> syncIdentityShuffleOrder()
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
            .setMediaButtonPreferences(buildMediaButtonPreferences(savedShuffle, savedRepeat))
            .build()

        emitSnapshot()
        syncExternalControls()
        restoreLastSessionIfEmpty()
    }

    @OptIn(UnstableApi::class)
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val result = super.onStartCommand(intent, flags, startId)
        val action = intent?.action ?: return result
        when (action) {
            MusicWidgetProvider.ACTION_PLAY_PAUSE -> handleWidgetPlayPause()
            MusicWidgetProvider.ACTION_PREV -> {
                val exo = player ?: return result
                if (exo.hasPreviousMediaItem()) exo.seekToPreviousMediaItem() else exo.seekTo(0L)
                if (!exo.isPlaying && exo.mediaItemCount > 0) exo.play()
            }
            MusicWidgetProvider.ACTION_NEXT -> {
                val exo = player ?: return result
                if (exo.hasNextMediaItem()) exo.seekToNextMediaItem()
                if (!exo.isPlaying && exo.mediaItemCount > 0) exo.play()
            }
            MusicWidgetProvider.ACTION_SHUFFLE -> applySmartShuffle(!(player?.shuffleModeEnabled ?: false))
            MusicWidgetProvider.ACTION_REPEAT -> cycleRepeatMode()
        }
        return result
    }

    @OptIn(UnstableApi::class)
    private fun handleWidgetPlayPause() {
        val exo = player ?: return
        if (exo.mediaItemCount > 0) {
            if (exo.isPlaying) exo.pause() else exo.play()
            return
        }
        serviceScope.launch {
            val restored = loadSavedSessionItems()
            if (restored != null && restored.mediaItems.isNotEmpty()) {
                exo.setMediaItems(restored.mediaItems, restored.startIndex, restored.startPositionMs)
                exo.prepare()
                exo.play()
                emitSnapshot()
                syncExternalControls()
            }
        }
    }

    @OptIn(UnstableApi::class)
    private fun syncExternalControls() {
        val exo = player
        val shuffleOn = exo?.shuffleModeEnabled ?: prefs.getBoolean("smart_shuffle", false)
        val repeatMode = exo?.repeatMode ?: prefs.getInt("repeat_mode", Player.REPEAT_MODE_ALL)
        mediaSession?.setMediaButtonPreferences(buildMediaButtonPreferences(shuffleOn, repeatMode))
        MusicWidgetProvider.updateAllWidgets(this, _snapshot.value)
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

    @OptIn(UnstableApi::class)
    private fun createAudioRenderersFactory(): DefaultRenderersFactory {
        return object : DefaultRenderersFactory(this) {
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
    }

    @OptIn(UnstableApi::class)
    private fun createMediaSourceFactory(): DefaultMediaSourceFactory {
        val httpFactory = DefaultHttpDataSource.Factory()
            .setUserAgent(OkHttpDownloader.USER_AGENT)
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(20_000)
        return DefaultMediaSourceFactory(DefaultDataSource.Factory(this, httpFactory))
    }

    @OptIn(UnstableApi::class)
    private fun createPrimaryPlayerListener(exo: ExoPlayer): Player.Listener {
        val effects = (application as App).audioEffects
        return object : Player.Listener {
            override fun onAudioSessionIdChanged(audioSessionId: Int) {
                if (player !== exo) return
                effects.attachToSession(audioSessionId)
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (player !== exo) return
                if (isPlaying && _snapshot.value.lastError != null) {
                    _snapshot.value = _snapshot.value.copy(lastError = null)
                }
                if (isPlaying) {
                    startPlaybackTicker(exo)
                } else {
                    cancelCrossfade(restorePrimaryVolume = sleepTimerJob == null)
                    stopPlaybackTicker()
                    saveLastPosition()
                }
                emitSnapshot()
                syncExternalControls()
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int
            ) {
                if (player !== exo || isCrossfadeHandingOff) return
                if (reason == Player.DISCONTINUITY_REASON_SEEK ||
                    reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT ||
                    reason == Player.DISCONTINUITY_REASON_SKIP ||
                    reason == Player.DISCONTINUITY_REASON_REMOVE
                ) {
                    lastHandedOffMediaId = null
                    cancelCrossfade(restorePrimaryVolume = sleepTimerJob == null)
                }
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                if (player !== exo) return
                if (_snapshot.value.lastError != null) {
                    _snapshot.value = _snapshot.value.copy(lastError = null)
                }
                if (!isCrossfadeHandingOff) {
                    val secondary = crossfadePlayer
                    if (secondary != null) {
                        if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO &&
                            mediaItem?.mediaId != null &&
                            mediaItem.mediaId == crossfadeTargetMediaId
                        ) {
                            promoteCrossfadePlayerToPrimary(exo)
                            return
                        } else {
                            lastHandedOffMediaId = null
                            cancelCrossfade(restorePrimaryVolume = sleepTimerJob == null)
                        }
                    } else if (mediaItem?.mediaId != lastHandedOffMediaId) {
                        lastHandedOffMediaId = null
                    }
                }
                mediaItem?.mediaId?.takeIf { it.isNotBlank() }?.let { id ->
                    serviceScope.launch(Dispatchers.IO) {
                        runCatching { (application as App).repository.recordTrackPlayed(id) }
                    }
                }
                emitSnapshot()
                saveLastPosition()
                syncExternalControls()
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (player !== exo) return
                if (!playWhenReady) {
                    cancelCrossfade(restorePrimaryVolume = sleepTimerJob == null)
                }
                if (sleepEndOfTrack && !playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM) {
                    sleepEndOfTrack = false
                    exo.pauseAtEndOfMediaItems = false
                    _snapshot.value = _snapshot.value.copy(sleepMode = "OFF", sleepRemainingSec = 0L)
                    emitSnapshot()
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (player !== exo) return
                if (playbackState == Player.STATE_READY && _snapshot.value.lastError != null) {
                    _snapshot.value = _snapshot.value.copy(lastError = null)
                }
                if (playbackState == Player.STATE_ENDED || playbackState == Player.STATE_IDLE) {
                    cancelCrossfade(restorePrimaryVolume = sleepTimerJob == null)
                }
                if (sleepEndOfTrack && playbackState == Player.STATE_ENDED) {
                    sleepEndOfTrack = false
                    exo.pauseAtEndOfMediaItems = false
                    _snapshot.value = _snapshot.value.copy(sleepMode = "OFF", sleepRemainingSec = 0L)
                }
                emitSnapshot()
            }

            override fun onPlayerError(error: PlaybackException) {
                if (player !== exo) return
                lastHandedOffMediaId = null
                cancelCrossfade(restorePrimaryVolume = sleepTimerJob == null)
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
                if (player !== exo) return
                cancelCrossfade(restorePrimaryVolume = sleepTimerJob == null)
                emitSnapshot()
                syncExternalControls()
            }

            override fun onRepeatModeChanged(repeatMode: Int) {
                if (player !== exo) return
                if (repeatMode == Player.REPEAT_MODE_ONE) {
                    cancelCrossfade(restorePrimaryVolume = sleepTimerJob == null)
                }
                emitSnapshot()
                syncExternalControls()
            }
        }
    }

    private fun startPlaybackTicker(exo: ExoPlayer) {
        if (tickerJob?.isActive == true && player === exo) return
        tickerJob?.cancel()
        tickerJob = serviceScope.launch {
            var elapsedSinceSnapshotMs = 0L
            var elapsedSinceSaveMs = 0L
            while (player === exo && exo.isPlaying) {
                val crossfadingNow = applyCrossfadeEnvelope(exo)
                if (player !== exo) break
                val stepMs = if (crossfadingNow) CROSSFADE_STEP_MS else SNAPSHOT_INTERVAL_MS
                if (elapsedSinceSnapshotMs == 0L || elapsedSinceSnapshotMs >= SNAPSHOT_INTERVAL_MS) {
                    emitSnapshot()
                    elapsedSinceSnapshotMs = 0L
                }
                if (elapsedSinceSaveMs >= POSITION_SAVE_INTERVAL_MS) {
                    saveLastPosition()
                    elapsedSinceSaveMs = 0L
                }
                delay(stepMs)
                elapsedSinceSnapshotMs += stepMs
                elapsedSinceSaveMs += stepMs
            }
        }
    }

    private fun stopPlaybackTicker() {
        tickerJob?.cancel()
        tickerJob = null
    }

    @OptIn(UnstableApi::class)
    fun syncIdentityShuffleOrder() {
        val exo = player ?: return
        if (exo.shuffleModeEnabled && exo.mediaItemCount > 1) {
            exo.setShuffleOrder(ShuffleOrder.DefaultShuffleOrder(IntArray(exo.mediaItemCount) { it }, 0L))
        }
    }

    @OptIn(UnstableApi::class)
    fun applySmartShuffle(enabled: Boolean) {
        val exo = player ?: return
        prefs.edit().putBoolean("smart_shuffle", enabled).apply()
        val curIdx = exo.currentMediaItemIndex
        val count = exo.mediaItemCount

        if (enabled && count > 1 && curIdx in 0 until count) {
            val items = (0 until count).map { exo.getMediaItemAt(it) }
            if (unshuffledQueueItems == null || unshuffledQueueItems?.size != items.size) {
                unshuffledQueueItems = items
            }
            val refs = items.map { item ->
                val extras = item.mediaMetadata.extras
                SmartTrackRef(
                    id = item.mediaId,
                    artist = item.mediaMetadata.artist?.toString().orEmpty(),
                    lastPlayedAt = extras?.getLong("last_played_at", 0L) ?: 0L,
                    playCount = extras?.getInt("play_count", 0) ?: 0
                )
            }
            val order = SmartShuffleEngine.buildSmartShuffleOrder(refs, curIdx)
            val upcoming = order.drop(1).map { items[it] }

            cancelCrossfade(restorePrimaryVolume = sleepTimerJob == null)
            isCrossfadeHandingOff = true
            try {
                if (curIdx + 1 < exo.mediaItemCount) {
                    exo.removeMediaItems(curIdx + 1, exo.mediaItemCount)
                }
                if (curIdx > 0) {
                    exo.removeMediaItems(0, curIdx)
                }
                exo.addMediaItems(upcoming)
                exo.shuffleModeEnabled = true
                // Identity shuffle order so ExoPlayer follows our physically reordered smart-shuffled queue
                exo.setShuffleOrder(ShuffleOrder.DefaultShuffleOrder(IntArray(exo.mediaItemCount) { it }, 0L))
            } finally {
                isCrossfadeHandingOff = false
            }
        } else if (!enabled) {
            val savedOriginal = unshuffledQueueItems
            unshuffledQueueItems = null
            exo.shuffleModeEnabled = false
            if (savedOriginal != null && savedOriginal.size > 1 && curIdx in 0 until count) {
                val curMediaId = exo.currentMediaItem?.mediaId
                val origPos = savedOriginal.indexOfFirst { it.mediaId == curMediaId }
                if (origPos >= 0) {
                    val before = savedOriginal.subList(0, origPos)
                    val after = savedOriginal.subList(origPos + 1, savedOriginal.size)
                    cancelCrossfade(restorePrimaryVolume = sleepTimerJob == null)
                    isCrossfadeHandingOff = true
                    try {
                        if (curIdx + 1 < exo.mediaItemCount) {
                            exo.removeMediaItems(curIdx + 1, exo.mediaItemCount)
                        }
                        if (curIdx > 0) {
                            exo.removeMediaItems(0, curIdx)
                        }
                        if (before.isNotEmpty()) exo.addMediaItems(0, before)
                        if (after.isNotEmpty()) exo.addMediaItems(after)
                    } finally {
                        isCrossfadeHandingOff = false
                    }
                }
            }
        } else {
            exo.shuffleModeEnabled = enabled
        }
        emitSnapshot()
        syncExternalControls()
    }

    fun setPlaybackSpeed(speed: Float) {
        val clamped = speed.coerceIn(0.75f, 2.0f)
        prefs.edit().putFloat("playback_speed", clamped).apply()
        player?.setPlaybackSpeed(clamped)
        crossfadePlayer?.setPlaybackSpeed(clamped)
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
        if (crossfadeSec == 0) {
            cancelCrossfade(restorePrimaryVolume = sleepTimerJob == null)
        }
        emitSnapshot()
    }

    private fun isLocalFileMediaItem(item: MediaItem?): Boolean {
        val uri = item?.localConfiguration?.uri ?: return false
        if (!uri.scheme.equals("file", ignoreCase = true)) return false
        val path = uri.path ?: return false
        val f = File(path)
        return f.isFile && f.length() >= 1024L
    }

    @OptIn(UnstableApi::class)
    private fun startCrossfadeSecondaryPlayer(
        primary: ExoPlayer,
        nextIndex: Int,
        nextItem: MediaItem
    ): ExoPlayer? {
        releaseCrossfadePlayerOnly()
        val attrs = playbackAudioAttributes ?: AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()
        return runCatching {
            val queueItems = (0 until primary.mediaItemCount).map { primary.getMediaItemAt(it) }
            if (nextIndex !in queueItems.indices) return null

            // handleAudioFocus = false while overlapping; focus transfers cleanly on hot player swap
            val secondary = ExoPlayer.Builder(this, createAudioRenderersFactory())
                .setMediaSourceFactory(createMediaSourceFactory())
                .setAudioAttributes(attrs, false)
                .setHandleAudioBecomingNoisy(true)
                .setWakeMode(C.WAKE_MODE_LOCAL)
                .build()
            secondary.volume = 0f
            secondary.repeatMode = primary.repeatMode
            secondary.shuffleModeEnabled = primary.shuffleModeEnabled
            secondary.setPlaybackSpeed(primary.playbackParameters.speed)

            val errListener = object : Player.Listener {
                override fun onPlayerError(error: PlaybackException) {
                    if (crossfadePlayer === secondary) {
                        releaseCrossfadePlayerOnly()
                    }
                }
            }
            crossfadeErrorListener = errListener
            secondary.addListener(errListener)

            secondary.setMediaItems(queueItems, nextIndex, 0L)
            if (primary.shuffleModeEnabled && queueItems.size > 1) {
                val refs = queueItems.map { item ->
                    SmartTrackRef(
                        id = item.mediaId,
                        artist = item.mediaMetadata.artist?.toString().orEmpty()
                    )
                }
                val order = SmartShuffleEngine.buildSmartShuffleOrder(refs, nextIndex)
                secondary.setShuffleOrder(ShuffleOrder.DefaultShuffleOrder(order, System.currentTimeMillis()))
            }
            secondary.prepare()
            secondary.play()

            crossfadePlayer = secondary
            crossfadeTargetIndex = nextIndex
            crossfadeTargetMediaId = nextItem.mediaId
            crossfadeSourceMediaId = primary.currentMediaItem?.mediaId
            secondary
        }.onFailure {
            releaseCrossfadePlayerOnly()
        }.getOrNull()
    }

    /**
     * Hot-swaps the already-playing secondary ExoPlayer into the active MediaSession
     * so track audio continues with 0ms seek/buffer gap instead of restarting on primary.
     */
    @OptIn(UnstableApi::class)
    private fun promoteCrossfadePlayerToPrimary(oldPrimary: ExoPlayer) {
        val secondary = crossfadePlayer ?: return
        val targetMediaId = crossfadeTargetMediaId
        val attrs = playbackAudioAttributes ?: AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()

        isCrossfadeHandingOff = true
        try {
            crossfadePlayer = null
            crossfadeTargetIndex = C.INDEX_UNSET
            crossfadeTargetMediaId = null
            crossfadeSourceMediaId = null
            isActivelyCrossfading = false
            lastHandedOffMediaId = targetMediaId

            primaryPlayerListener?.let { oldPrimary.removeListener(it) }
            crossfadeErrorListener?.let { secondary.removeListener(it) }
            crossfadeErrorListener = null

            oldPrimary.volume = 0f
            oldPrimary.setAudioAttributes(attrs, false)

            if (sleepTimerJob == null) {
                secondary.volume = baseHeadroomVolume
            }
            secondary.setAudioAttributes(attrs, true)

            val newListener = createPrimaryPlayerListener(secondary)
            primaryPlayerListener = newListener
            secondary.addListener(newListener)

            player = secondary
            mediaSession?.setPlayer(secondary)

            val effects = (application as? App)?.audioEffects
            if (effects != null && secondary.audioSessionId > 0) {
                effects.attachToSession(secondary.audioSessionId)
            }

            runCatching {
                oldPrimary.stop()
                oldPrimary.release()
            }

            if (secondary.isPlaying) {
                startPlaybackTicker(secondary)
            }

            targetMediaId?.takeIf { it.isNotBlank() }?.let { id ->
                serviceScope.launch(Dispatchers.IO) {
                    runCatching { (application as App).repository.recordTrackPlayed(id) }
                }
            }
            emitSnapshot()
            saveLastPosition()
            syncExternalControls()
        } finally {
            isCrossfadeHandingOff = false
        }
    }

    private fun releaseCrossfadePlayerOnly() {
        val secondary = crossfadePlayer
        val errListener = crossfadeErrorListener
        crossfadePlayer = null
        crossfadeErrorListener = null
        crossfadeTargetIndex = C.INDEX_UNSET
        crossfadeTargetMediaId = null
        crossfadeSourceMediaId = null
        isActivelyCrossfading = false
        if (secondary != null) {
            runCatching {
                if (errListener != null) secondary.removeListener(errListener)
                secondary.volume = 0f
                secondary.stop()
                secondary.release()
            }
        }
    }

    private fun cancelCrossfade(restorePrimaryVolume: Boolean) {
        releaseCrossfadePlayerOnly()
        if (restorePrimaryVolume) {
            player?.let { exo ->
                if (exo.volume != baseHeadroomVolume) {
                    exo.volume = baseHeadroomVolume
                }
            }
        }
    }

    private fun applyCrossfadeEnvelope(exo: ExoPlayer): Boolean {
        if (sleepTimerJob != null) {
            if (crossfadePlayer != null) releaseCrossfadePlayerOnly()
            return false
        }
        val fadeMs = crossfadeSec * 1000L
        if (fadeMs <= 0L || !exo.isPlaying) {
            cancelCrossfade(restorePrimaryVolume = true)
            return false
        }
        val dur = exo.duration
        val pos = exo.currentPosition
        if (dur == C.TIME_UNSET || dur <= fadeMs * 2L || pos < 0L) {
            cancelCrossfade(restorePrimaryVolume = true)
            return false
        }

        val remaining = dur - pos
        val currentMediaId = exo.currentMediaItem?.mediaId

        if (remaining <= fadeMs) {
            val progress = ((fadeMs - remaining).toFloat() / fadeMs.toFloat()).coerceIn(0f, 1f)
            val (fadeOut, fadeIn) = CrossfadeCurve.equalPowerGains(progress)
            val canDualOverlap = !sleepEndOfTrack &&
                exo.repeatMode != Player.REPEAT_MODE_ONE &&
                exo.hasNextMediaItem()
            val nextIndex = if (canDualOverlap) exo.nextMediaItemIndex else C.INDEX_UNSET
            val nextItem = if (nextIndex != C.INDEX_UNSET && nextIndex in 0 until exo.mediaItemCount) {
                exo.getMediaItemAt(nextIndex)
            } else {
                null
            }

            if (canDualOverlap && nextItem != null && isLocalFileMediaItem(nextItem)) {
                if (remaining <= CROSSFADE_HANDOFF_MS && crossfadePlayer != null && crossfadeTargetIndex == nextIndex) {
                    promoteCrossfadePlayerToPrimary(exo)
                    return false
                }
                isActivelyCrossfading = true
                val needsNewSecondary = crossfadePlayer == null ||
                    crossfadeTargetIndex != nextIndex ||
                    crossfadeTargetMediaId != nextItem.mediaId ||
                    crossfadeSourceMediaId != currentMediaId
                val secondary = if (needsNewSecondary) {
                    startCrossfadeSecondaryPlayer(exo, nextIndex, nextItem)
                } else {
                    crossfadePlayer
                }
                if (secondary != null) {
                    exo.volume = baseHeadroomVolume * fadeOut
                    secondary.volume = baseHeadroomVolume * fadeIn
                    return true
                }
            }

            // Fallback: clean cosine fade-out for non-local tracks, single-item queues, or REPEAT_MODE_ONE
            if (crossfadePlayer != null) releaseCrossfadePlayerOnly()
            isActivelyCrossfading = true
            exo.volume = baseHeadroomVolume * fadeOut.coerceAtLeast(0.05f)
            return true
        }

        if (crossfadePlayer != null) {
            releaseCrossfadePlayerOnly()
        }

        if (pos < fadeMs && currentMediaId != lastHandedOffMediaId) {
            isActivelyCrossfading = true
            val progress = (pos.toFloat() / fadeMs.toFloat()).coerceIn(0f, 1f)
            val (_, fadeIn) = CrossfadeCurve.equalPowerGains(progress)
            exo.volume = baseHeadroomVolume * fadeIn.coerceAtLeast(0.05f)
            return true
        }

        isActivelyCrossfading = false
        if (exo.volume != baseHeadroomVolume) {
            exo.volume = baseHeadroomVolume
        }
        return remaining <= fadeMs + SNAPSHOT_INTERVAL_MS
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
                cancelCrossfade(restorePrimaryVolume = true)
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
        val thumbUrl = extras?.getString("thumb_url")
        val thumbFile = thumbUrl?.takeIf { it.contains("/thumbs/") }?.let {
            File(File(filesDir, "offline_thumbs"), it.substringAfterLast("/thumbs/").substringBefore('?'))
        }?.takeIf { it.isFile }?.absolutePath
        MusicWidgetProvider.persistMetadata(
            context = this,
            title = item.mediaMetadata.title?.toString().orEmpty(),
            artist = item.mediaMetadata.artist?.toString().orEmpty(),
            codecLabel = extras?.getString("codec_label").orEmpty(),
            localThumbPath = thumbFile
        )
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
        cancelCrossfade(restorePrimaryVolume = false)
        tickerJob?.cancel()
        sleepTimerJob?.cancel()
        serviceScope.cancel()
        _snapshot.value = _snapshot.value.copy(isPlaying = false)
        MusicWidgetProvider.updateAllWidgets(this, _snapshot.value)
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
        const val CMD_TOGGLE_SHUFFLE = "com.ytaudio.offline.CMD_TOGGLE_SHUFFLE"
        const val CMD_APPLY_SMART_SHUFFLE = "com.ytaudio.offline.CMD_APPLY_SMART_SHUFFLE"
        const val CMD_SYNC_IDENTITY_SHUFFLE = "com.ytaudio.offline.CMD_SYNC_IDENTITY_SHUFFLE"
        const val CMD_CYCLE_REPEAT = "com.ytaudio.offline.CMD_CYCLE_REPEAT"
        const val CMD_SET_SPEED = "com.ytaudio.offline.CMD_SET_SPEED"
        const val CMD_SET_SLEEP_TIMER = "com.ytaudio.offline.CMD_SET_SLEEP_TIMER"
        const val CMD_SET_CROSSFADE = "com.ytaudio.offline.CMD_SET_CROSSFADE"
        const val CMD_EMIT_SNAPSHOT = "com.ytaudio.offline.CMD_EMIT_SNAPSHOT"
        const val CMD_RESTORE_SESSION = "com.ytaudio.offline.CMD_RESTORE_SESSION"

        @OptIn(UnstableApi::class)
        internal fun buildMediaButtonPreferences(
            shuffleOn: Boolean,
            repeatMode: Int
        ): List<CommandButton> {
            val shuffleButton = CommandButton.Builder(
                if (shuffleOn) CommandButton.ICON_SHUFFLE_ON else CommandButton.ICON_SHUFFLE_OFF
            )
                .setDisplayName(if (shuffleOn) "Tắt trộn bài" else "Trộn ngẫu nhiên")
                .setSessionCommand(SessionCommand(CMD_TOGGLE_SHUFFLE, Bundle.EMPTY))
                .setCustomIconResId(if (shuffleOn) R.drawable.ic_ctrl_shuffle_on else R.drawable.ic_ctrl_shuffle_off)
                .setSlots(CommandButton.SLOT_BACK_SECONDARY)
                .build()

            val (repeatIconConst, repeatIconRes, repeatLabel) = when (repeatMode) {
                Player.REPEAT_MODE_ONE -> Triple(
                    CommandButton.ICON_REPEAT_ONE,
                    R.drawable.ic_ctrl_repeat_one,
                    "Lặp 1 bài"
                )
                Player.REPEAT_MODE_ALL -> Triple(
                    CommandButton.ICON_REPEAT_ALL,
                    R.drawable.ic_ctrl_repeat_all,
                    "Lặp tất cả"
                )
                else -> Triple(
                    CommandButton.ICON_REPEAT_OFF,
                    R.drawable.ic_ctrl_repeat_off,
                    "Tắt lặp"
                )
            }
            val repeatButton = CommandButton.Builder(repeatIconConst)
                .setDisplayName(repeatLabel)
                .setSessionCommand(SessionCommand(CMD_CYCLE_REPEAT, Bundle.EMPTY))
                .setCustomIconResId(repeatIconRes)
                .setSlots(CommandButton.SLOT_FORWARD_SECONDARY)
                .build()

            return listOf(shuffleButton, repeatButton)
        }

        const val ARG_ENABLED = "enabled"
        const val ARG_SPEED = "speed"
        const val ARG_SLEEP_MODE = "sleep_mode"
        const val ARG_CROSSFADE_SEC = "crossfade_sec"

        private const val CROSSFADE_STEP_MS = 50L
        private const val SNAPSHOT_INTERVAL_MS = 250L
        private const val POSITION_SAVE_INTERVAL_MS = 3_000L
        private const val CROSSFADE_HANDOFF_MS = 120L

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
                putLong("last_played_at", track.lastPlayedAt)
                putInt("play_count", track.playCount)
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
