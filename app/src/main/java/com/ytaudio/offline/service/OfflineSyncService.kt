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

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                currentJob?.cancel()
                _syncState.value = SyncStatus()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_PAUSE -> {
                currentJob?.cancel()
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

        val playlistId = intent?.getStringExtra(EXTRA_PLAYLIST_ID) ?: activePlaylistId
        activePlaylistId = playlistId
        startAsForeground("Đang chuẩn bị đồng bộ playlist offline...", 0, 0)

        currentJob?.cancel()
        currentJob = serviceScope.launch {
            val repo = (application as App).repository
            if (playlistId != null) {
                repo.resetFailedForRetry(playlistId)
            }
            val pending = repo.getPendingTracks(playlistId)
            if (pending.isEmpty()) {
                _syncState.value = SyncStatus()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return@launch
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
                        cacheWithRetry(repo, track)
                        val finished = doneCount.incrementAndGet()
                        _syncState.value = _syncState.value.copy(completedCount = finished)
                        updateNotification("Đã lưu offline $finished/$total bài", finished, total)
                    }
                }
            }.joinAll()

            _syncState.value = SyncStatus(
                isRunning = false,
                isPaused = false,
                playlistId = playlistId,
                completedCount = doneCount.get(),
                totalCount = total
            )
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }

        return START_NOT_STICKY
    }

    private suspend fun cacheWithRetry(
        repo: com.ytaudio.offline.data.repository.MusicRepository,
        track: TrackEntity
    ) {
        val backoffs = longArrayOf(2000L, 5000L)
        for (attempt in 0..backoffs.size) {
            val res = runCatching { repo.cacheTrackOffline(track) }
            if (res.isSuccess) return
            if (attempt < backoffs.size) {
                delay(backoffs[attempt])
            }
        }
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
