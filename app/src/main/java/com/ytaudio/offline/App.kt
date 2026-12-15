package com.ytaudio.offline

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import com.ytaudio.offline.audio.AudioEffectsController
import com.ytaudio.offline.data.db.AppDatabase
import com.ytaudio.offline.data.network.OkHttpDownloader
import com.ytaudio.offline.data.repository.MusicRepository
import com.ytaudio.offline.ota.OtaUiUpdater
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.localization.Localization

class App : Application() {

    lateinit var database: AppDatabase
        private set

    lateinit var repository: MusicRepository
        private set

    lateinit var audioEffects: AudioEffectsController
        private set

    lateinit var otaUpdater: OtaUiUpdater
        private set

    override fun onCreate() {
        super.onCreate()
        NewPipe.init(OkHttpDownloader.instance, Localization("vi", "VN"))
        createNotificationChannels()
        database = AppDatabase.getInstance(this)
        repository = MusicRepository(this, database)
        audioEffects = AudioEffectsController(this)
        otaUpdater = OtaUiUpdater(this)
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            val syncChannel = NotificationChannel(
                CHANNEL_SYNC,
                "Đồng bộ nhạc offline",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Hiển thị tiến trình lưu đệm danh sách phát vào bộ nhớ nội bộ của ứng dụng"
            }
            nm.createNotificationChannel(syncChannel)
        }
    }

    companion object {
        const val CHANNEL_SYNC = "offline_sync_channel"
    }
}
