package com.ytaudio.offline.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.os.Build
import android.widget.RemoteViews
import androidx.core.content.ContextCompat
import androidx.media3.common.Player
import com.ytaudio.offline.R
import com.ytaudio.offline.service.PlaybackService
import com.ytaudio.offline.service.PlaybackSnapshot
import com.ytaudio.offline.ui.MainActivity
import java.io.File

/**
 * Zero-idle-RAM Samsung One UI Glass Home Screen Widget.
 * - updatePeriodMillis = 0 (never wakes the app on a timer).
 * - Renders dynamic blurred album-art backdrop + crisp rounded cover with tiny bitmap footprint.
 */
class MusicWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        val snapshot = PlaybackService.snapshot.value
        val views = buildRemoteViews(context, snapshot)
        for (id in appWidgetIds) {
            appWidgetManager.updateAppWidget(id, views)
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action in WIDGET_CONTROL_ACTIONS) {
            val svcIntent = Intent(context, PlaybackService::class.java).setAction(action)
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ContextCompat.startForegroundService(context, svcIntent)
                } else {
                    context.startService(svcIntent)
                }
            }
            return
        }
        super.onReceive(context, intent)
    }

    companion object {
        const val ACTION_PLAY_PAUSE = "com.ytaudio.offline.widget.ACTION_PLAY_PAUSE"
        const val ACTION_PREV = "com.ytaudio.offline.widget.ACTION_PREV"
        const val ACTION_NEXT = "com.ytaudio.offline.widget.ACTION_NEXT"
        const val ACTION_SHUFFLE = "com.ytaudio.offline.widget.ACTION_SHUFFLE"
        const val ACTION_REPEAT = "com.ytaudio.offline.widget.ACTION_REPEAT"

        private val WIDGET_CONTROL_ACTIONS = setOf(
            ACTION_PLAY_PAUSE,
            ACTION_PREV,
            ACTION_NEXT,
            ACTION_SHUFFLE,
            ACTION_REPEAT
        )

        private const val PREFS_NAME = "yt_playback_prefs"
        private const val KEY_LAST_TITLE = "widget_last_title"
        private const val KEY_LAST_ARTIST = "widget_last_artist"
        private const val KEY_LAST_CODEC = "widget_last_codec"
        private const val KEY_LAST_THUMB_PATH = "widget_last_thumb_path"

        fun persistMetadata(
            context: Context,
            title: String,
            artist: String,
            codecLabel: String,
            localThumbPath: String?
        ) {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_LAST_TITLE, title)
                .putString(KEY_LAST_ARTIST, artist)
                .putString(KEY_LAST_CODEC, codecLabel)
                .putString(KEY_LAST_THUMB_PATH, localThumbPath)
                .apply()
        }

        fun updateAllWidgets(context: Context, snapshot: PlaybackSnapshot) {
            val appCtx = context.applicationContext
            val manager = AppWidgetManager.getInstance(appCtx)
            val ids = manager.getAppWidgetIds(ComponentName(appCtx, MusicWidgetProvider::class.java))
            if (ids.isEmpty()) return
            val views = buildRemoteViews(appCtx, snapshot)
            for (id in ids) {
                manager.updateAppWidget(id, views)
            }
        }

        internal fun buildRemoteViews(context: Context, snapshot: PlaybackSnapshot): RemoteViews {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val hasLiveTrack = !snapshot.trackId.isNullOrBlank()
            val title = if (hasLiveTrack) {
                snapshot.title
            } else {
                prefs.getString(KEY_LAST_TITLE, null)?.takeIf { it.isNotBlank() } ?: "109 Hz"
            }
            val artist = if (hasLiveTrack) {
                snapshot.artist
            } else {
                prefs.getString(KEY_LAST_ARTIST, null)?.takeIf { it.isNotBlank() }
                    ?: "Chạm để mở nhạc ngoại tuyến"
            }

            val shuffleOn = if (hasLiveTrack) snapshot.smartShuffle else prefs.getBoolean("smart_shuffle", false)
            val repeatMode = if (hasLiveTrack) snapshot.repeatMode else prefs.getInt("repeat_mode", Player.REPEAT_MODE_ALL)

            val views = RemoteViews(context.packageName, R.layout.widget_music_player)
            views.setTextViewText(R.id.widget_title, title)
            views.setTextViewText(R.id.widget_artist, artist)

            views.setImageViewResource(
                R.id.widget_btn_play_pause,
                if (snapshot.isPlaying) R.drawable.ic_ctrl_pause else R.drawable.ic_ctrl_play
            )
            views.setImageViewResource(
                R.id.widget_btn_shuffle,
                if (shuffleOn) R.drawable.ic_ctrl_shuffle_on else R.drawable.ic_ctrl_shuffle_off
            )
            views.setImageViewResource(
                R.id.widget_btn_repeat,
                when (repeatMode) {
                    Player.REPEAT_MODE_ONE -> R.drawable.ic_ctrl_repeat_one
                    Player.REPEAT_MODE_ALL -> R.drawable.ic_ctrl_repeat_all
                    else -> R.drawable.ic_ctrl_repeat_off
                }
            )

            val thumbFile = resolveThumbFile(context, snapshot.thumbUrl, prefs.getString(KEY_LAST_THUMB_PATH, null))
            val squareArt = thumbFile?.let { decodeSquareBitmap(it, 168) }
            if (squareArt != null) {
                val roundedArt = roundCorners(squareArt, 30f)
                val blurredBackdrop = buildBlurredBackdrop(squareArt, 280, 140, 44f)
                squareArt.recycle()
                views.setImageViewBitmap(R.id.widget_artwork, roundedArt)
                views.setImageViewBitmap(R.id.widget_backdrop, blurredBackdrop)
            } else {
                views.setImageViewResource(R.id.widget_artwork, R.drawable.ic_launcher_foreground)
                views.setImageViewBitmap(R.id.widget_backdrop, null)
            }

            val openAppIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            val openAppPi = PendingIntent.getActivity(
                context,
                100,
                openAppIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_header_area, openAppPi)
            views.setOnClickPendingIntent(R.id.widget_artwork, openAppPi)

            views.setOnClickPendingIntent(R.id.widget_btn_shuffle, widgetBroadcastPi(context, ACTION_SHUFFLE, 101))
            views.setOnClickPendingIntent(R.id.widget_btn_prev, widgetBroadcastPi(context, ACTION_PREV, 102))
            views.setOnClickPendingIntent(R.id.widget_btn_play_pause, widgetBroadcastPi(context, ACTION_PLAY_PAUSE, 103))
            views.setOnClickPendingIntent(R.id.widget_btn_next, widgetBroadcastPi(context, ACTION_NEXT, 104))
            views.setOnClickPendingIntent(R.id.widget_btn_repeat, widgetBroadcastPi(context, ACTION_REPEAT, 105))

            return views
        }

        private fun widgetBroadcastPi(context: Context, action: String, reqCode: Int): PendingIntent {
            val intent = Intent(context, MusicWidgetProvider::class.java).setAction(action)
            return PendingIntent.getBroadcast(
                context,
                reqCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        private fun resolveThumbFile(context: Context, thumbUrl: String?, persistedPath: String?): File? {
            if (!thumbUrl.isNullOrBlank() && thumbUrl.contains("/thumbs/")) {
                val fileName = thumbUrl.substringAfterLast("/thumbs/").substringBefore('?')
                if (fileName.isNotBlank() && !fileName.contains("..")) {
                    val f = File(File(context.filesDir, "offline_thumbs"), fileName)
                    if (f.isFile && f.length() > 0L) return f
                }
            }
            if (!persistedPath.isNullOrBlank()) {
                val f = File(persistedPath)
                if (f.isFile && f.length() > 0L) return f
            }
            return null
        }

        private fun decodeSquareBitmap(file: File, targetPx: Int): Bitmap? {
            return runCatching {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(file.absolutePath, bounds)
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
                var sample = 1
                while (bounds.outWidth / (sample * 2) >= targetPx && bounds.outHeight / (sample * 2) >= targetPx) {
                    sample *= 2
                }
                val opts = BitmapFactory.Options().apply { inSampleSize = sample }
                val raw = BitmapFactory.decodeFile(file.absolutePath, opts) ?: return null
                val size = minOf(raw.width, raw.height)
                val xOff = (raw.width - size) / 2
                val yOff = (raw.height - size) / 2
                val cropped = Bitmap.createBitmap(raw, xOff, yOff, size, size)
                if (cropped !== raw) raw.recycle()
                val scaled = Bitmap.createScaledBitmap(cropped, targetPx, targetPx, true)
                if (scaled !== cropped) cropped.recycle()
                scaled
            }.getOrNull()
        }

        private fun roundCorners(src: Bitmap, radiusPx: Float): Bitmap {
            val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(out)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = BitmapShader(src, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            }
            canvas.drawRoundRect(
                RectF(0f, 0f, src.width.toFloat(), src.height.toFloat()),
                radiusPx,
                radiusPx,
                paint
            )
            return out
        }

        /**
         * Downscales cover art to 18x18 then bilinearly upscales to create a silky ambient
         * color-matched blur in <2ms with zero RenderScript/native overhead.
         */
        private fun buildBlurredBackdrop(src: Bitmap, width: Int, height: Int, radiusPx: Float): Bitmap {
            val tiny = Bitmap.createScaledBitmap(src, 18, 18, true)
            val soft = Bitmap.createScaledBitmap(tiny, width, height, true)
            tiny.recycle()
            val rounded = roundCorners(soft, radiusPx)
            soft.recycle()
            return rounded
        }
    }
}
