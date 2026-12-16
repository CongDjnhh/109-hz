package com.ytaudio.offline.service

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.ytaudio.offline.App
import com.ytaudio.offline.data.model.TrackEntity
import com.ytaudio.offline.ui.MainActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.atomic.AtomicInteger

data class SyncStatus(
    val isRunning: Boolean = false,
    val isPaused: Boolean = false,
    val playlistId: String? = null,
    val completedCount: Int = 0,
    val totalCount: Int = 0,
    val currentTitle: String = ""
)

class OfflineSyncService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var currentJob: Job? = null
    @Volatile private var activePlaylistId: String? = null
    private val queueLock = Any()
    private val pendingPlaylists = ArrayDeque<String?>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onTimeout(startId: Int, fgsType: Int) {
        // Android 15 (API 35+) enforces a 6h/24h runtime cap on dataSync FGS.
        // Pause cleanly so tracks stay PENDING and .part files are preserved for Resume.
        currentJob?.cancel()
        currentJob = null
        _syncState.value = _syncState.value.copy(
            isRunning = false,
            isPaused = true,
            currentTitle = "Tạm dừng theo giới hạn nền Android — bấm Tiếp tục để tải tiếp"
        )
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                synchronized(queueLock) { pendingPlaylists.clear() }
                currentJob?.cancel()
                currentJob = null
                _syncState.value = SyncStatus()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_PAUSE -> {
                currentJob?.cancel()
                currentJob = null
                _syncState.value = _syncState.value.copy(
                    isRunning = false,
                    isPaused = true,
                    currentTitle = "Đã tạm dừng đồng bộ"
                )
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
        }

        val requestedPlaylistId = intent?.getStringExtra(EXTRA_PLAYLIST_ID) ?: activePlaylistId
        val shouldStartWorker: Boolean
        synchronized(queueLock) {
            val alreadyActive = currentJob?.isActive == true
            if (alreadyActive) {
                if (requestedPlaylistId != activePlaylistId && requestedPlaylistId !in pendingPlaylists) {
                    pendingPlaylists.addLast(requestedPlaylistId)
                }
                shouldStartWorker = false
            } else {
                if (requestedPlaylistId !in pendingPlaylists) {
                    pendingPlaylists.addLast(requestedPlaylistId)
                }
                shouldStartWorker = true
            }
        }

        if (!shouldStartWorker) {
            return START_NOT_STICKY
        }

        startAsForeground("Đang chuẩn bị đồng bộ playlist offline...", 0, 0)

        currentJob = serviceScope.launch {
            val repo = (application as App).repository
            var lastPlaylistId: String? = null
            var lastDone = 0
            var lastTotal = 0

            try {
                while (true) {
                    val playlistId = synchronized(queueLock) {
                        if (pendingPlaylists.isEmpty()) null else pendingPlaylists.removeFirst()
                    }
                    if (playlistId == null && lastPlaylistId != null) {
                        break
                    }
                    // Handle explicit null ("sync all") only once if it was actually queued
                    val hasMore = synchronized(queueLock) { pendingPlaylists.isNotEmpty() }
                    activePlaylistId = playlistId
                    lastPlaylistId = playlistId

                    if (playlistId != null) {
                        repo.resetFailedForRetry(playlistId)
                    }
                    val pending = repo.getPendingTracks(playlistId)
                    if (pending.isEmpty()) {
                        if (!hasMore) break
                        continue
                    }

                    val total = pending.size
                    val doneCount = AtomicInteger(0)
                    val semaphore = Semaphore(2)

                    _syncState.value = SyncStatus(
                        isRunning = true,
                        isPaused = false,
                        playlistId = playlistId,
                        completedCount = 0,
                        totalCount = total,
                        currentTitle = pending.firstOrNull()?.title.orEmpty()
                    )

                    pending.map { track ->
                        launch {
                            semaphore.withPermit {
                                _syncState.value = _syncState.value.copy(currentTitle = track.title)
                                updateNotification(
                                    "Đang lưu offline (${doneCount.get()}/$total): ${track.title}",
                                    doneCount.get(),
                                    total
                                )
                                val succeeded = cacheWithRetry(repo, track)
                                if (succeeded) {
                                    val finished = doneCount.incrementAndGet()
                                    _syncState.value = _syncState.value.copy(completedCount = finished)
                                    updateNotification("Đã lưu offline $finished/$total bài", finished, total)
                                }
                            }
                        }
                    }.joinAll()

                    lastDone = doneCount.get()
                    lastTotal = total

                    val queueEmpty = synchronized(queueLock) { pendingPlaylists.isEmpty() }
                    if (queueEmpty) break
                }

                _syncState.value = SyncStatus(
                    isRunning = false,
                    isPaused = false,
                    playlistId = lastPlaylistId,
                    completedCount = lastDone,
                    totalCount = lastTotal
                )
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            } catch (ce: CancellationException) {
                throw ce
            }
        }

        return START_NOT_STICKY
    }

    internal suspend fun cacheWithRetry(
        repo: com.ytaudio.offline.data.repository.MusicRepository,
        track: TrackEntity
    ): Boolean {
        val backoffs = longArrayOf(2000L, 5000L)
        for (attempt in 0..backoffs.size) {
            try {
                repo.cacheTrackOffline(track)
                return true
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                if (attempt < backoffs.size) {
                    delay(backoffs[attempt])
                }
            }
        }
        return false
    }

    private fun startAsForeground(contentText: String, progress: Int, max: Int) {
        val notif = buildNotification(contentText, progress, max)
        val fgType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notif, fgType)
    }

    private fun updateNotification(contentText: String, progress: Int, max: Int) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, buildNotification(contentText, progress, max))
    }

    private fun buildNotification(contentText: String, progress: Int, max: Int): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val pauseIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, OfflineSyncService::class.java).apply { action = ACTION_PAUSE },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val cancelIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, OfflineSyncService::class.java).apply { action = ACTION_CANCEL },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, App.CHANNEL_SYNC)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("109 Hz")
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_media_pause, "Tạm dừng", pauseIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Dừng hẳn", cancelIntent)
            .setProgress(max, progress, max <= 0)
            .build()
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val NOTIFICATION_ID = 4102
        private const val EXTRA_PLAYLIST_ID = "playlist_id"
        private const val ACTION_PAUSE = "com.ytaudio.offline.ACTION_PAUSE_SYNC"
        private const val ACTION_CANCEL = "com.ytaudio.offline.ACTION_CANCEL_SYNC"

        private val _syncState = MutableStateFlow(SyncStatus())
        val syncState: StateFlow<SyncStatus> = _syncState.asStateFlow()

        fun startSync(context: Context, playlistId: String? = null) {
            val intent = Intent(context, OfflineSyncService::class.java).apply {
                if (playlistId != null) putExtra(EXTRA_PLAYLIST_ID, playlistId)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun pauseSync(context: Context) {
            val intent = Intent(context, OfflineSyncService::class.java).apply {
                action = ACTION_PAUSE
            }
            context.startService(intent)
        }

        fun cancelSync(context: Context) {
            val intent = Intent(context, OfflineSyncService::class.java).apply {
                action = ACTION_CANCEL
            }
            context.startService(intent)
        }
    }
}
