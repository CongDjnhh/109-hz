package com.ytaudio.offline.bridge

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import androidx.room.withTransaction
import com.ytaudio.offline.data.db.AppDatabase
import com.ytaudio.offline.data.model.CacheState
import com.ytaudio.offline.data.model.PlaylistEntity
import com.ytaudio.offline.data.model.TrackEntity
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

internal object LocalAudioImporter {
    private const val LOCAL_PLAYLIST_ID = "local_audio_library"

    suspend fun importUris(
        context: Context,
        uris: List<Uri>,
        onError: (String) -> Unit
    ): Int {
        if (uris.isEmpty()) return 0
        val db = AppDatabase.getInstance(context)
        val existing = db.playlistDao().getById(LOCAL_PLAYLIST_ID)
        val imported = mutableListOf<TrackEntity>()
        val audioDir = File(context.filesDir, "offline_audio").apply { mkdirs() }

        uris.take(500).forEach { uri ->
            runCatching {
                val key = MessageDigest.getInstance("SHA-256")
                    .digest(uri.toString().toByteArray())
                    .take(12)
                    .joinToString("") { "%02x".format(it) }
                val old = db.trackDao().getById("${LOCAL_PLAYLIST_ID}__$key")
                if (old != null && File(old.localAudioPath.orEmpty()).isFile) return@runCatching

                val name = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
                    ?: "Bài hát $key"
                val ext = name.substringAfterLast('.', "m4a")
                    .lowercase()
                    .replace(Regex("[^a-z0-9]"), "")
                    .take(8)
                    .ifBlank { "m4a" }
                val file = File(audioDir, "local_$key.$ext")
                context.contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(file).use { output -> input.copyTo(output) }
                } ?: error("Không đọc được tệp")

                val retriever = MediaMetadataRetriever()
                val metadata = runCatching { retriever.setDataSource(context, uri); retriever }.getOrNull()
                val title = metadata?.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
                    ?.takeIf { it.isNotBlank() } ?: name.substringBeforeLast('.')
                val artist = metadata?.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST).orEmpty()
                val duration = metadata?.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull()?.div(1000) ?: 0L
                runCatching { retriever.release() }

                imported += TrackEntity(
                    id = "${LOCAL_PLAYLIST_ID}__$key",
                    playlistId = LOCAL_PLAYLIST_ID,
                    videoId = "local_$key",
                    sourceUrl = "local://$key",
                    title = title,
                    artist = artist,
                    durationSec = duration,
                    thumbnailUrl = null,
                    localAudioPath = file.absolutePath,
                    fileSizeBytes = file.length(),
                    cacheProgress = 100,
                    cacheState = CacheState.CACHED,
                    sortOrder = imported.size
                )
            }.onFailure {
                onError("Không thể nhập một số tệp âm thanh.")
            }
        }

        if (imported.isNotEmpty()) {
            db.withTransaction {
                val all = db.trackDao().getTracksForPlaylist(LOCAL_PLAYLIST_ID)
                    .associateBy { it.id }
                    .toMutableMap()
                imported.forEach { all[it.id] = it }
                val tracks = all.values
                    .sortedBy { it.title.lowercase() }
                    .mapIndexed { i, t -> t.copy(sortOrder = i) }
                db.playlistDao().upsert(
                    PlaylistEntity(
                        id = LOCAL_PLAYLIST_ID,
                        sourceUrl = "local://library",
                        title = "Nhạc trên thiết bị",
                        uploader = "Tệp cục bộ",
                        thumbnailUrl = null,
                        trackCount = tracks.size,
                        createdAt = existing?.createdAt ?: System.currentTimeMillis()
                    )
                )
                db.trackDao().upsertAll(tracks)
            }
        }
        return imported.size
    }
}
