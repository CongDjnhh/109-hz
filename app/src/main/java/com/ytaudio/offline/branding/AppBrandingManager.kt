package com.ytaudio.offline.branding

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.util.Base64
import androidx.core.content.ContextCompat
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import com.ytaudio.offline.R
import com.ytaudio.offline.ui.MainActivity

object AppBrandingManager {

    private const val PREFS_NAME = "yt_branding_prefs"
    private const val KEY_ACTIVE_PRESET = "active_launcher_preset"
    private const val MAX_SHORTCUT_BITMAP_PX = 512
    private const val TARGET_SHORTCUT_BITMAP_PX = 256
    private const val MAX_DATA_URL_CHARS = 4_500_000

    private val PRESET_ALIASES: Map<String, String> = linkedMapOf(
        "default" to ".LauncherDefault",
        "emerald" to ".LauncherEmerald",
        "crimson" to ".LauncherCrimson",
        "platinum" to ".LauncherPlatinum",
        "cobalt" to ".LauncherCobalt"
    )

    val VALID_PRESETS: Set<String> = PRESET_ALIASES.keys

    fun getActiveLauncherPreset(context: Context): String {
        val saved = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_ACTIVE_PRESET, "default")
            ?.trim()
            ?.lowercase()
        return if (saved != null && saved in PRESET_ALIASES) saved else "default"
    }

    fun applyLauncherPreset(context: Context, presetId: String): Boolean {
        val normalized = presetId.trim().lowercase()
        val targetAlias = PRESET_ALIASES[normalized] ?: return false

        val appContext = context.applicationContext
        val pm = appContext.packageManager
        val pkg = appContext.packageName

        // Enable target alias before disabling others so the app always keeps an active launcher entry.
        pm.setComponentEnabledSetting(
            ComponentName(pkg, "$pkg$targetAlias"),
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
            PackageManager.DONT_KILL_APP
        )

        PRESET_ALIASES.forEach { (id, aliasSuffix) ->
            if (id != normalized) {
                pm.setComponentEnabledSetting(
                    ComponentName(pkg, "$pkg$aliasSuffix"),
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    PackageManager.DONT_KILL_APP
                )
            }
        }

        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ACTIVE_PRESET, normalized)
            .apply()

        return true
    }

    fun pinCustomHomeShortcut(
        context: Context,
        label: String,
        imageDataUrl: String
    ): Result<String> {
        val cleanLabel = label.trim().ifBlank { "109 Hz" }.take(32)
        if (!ShortcutManagerCompat.isRequestPinShortcutSupported(context)) {
            return Result.failure(
                UnsupportedOperationException(
                    "Trình khởi chạy hiện tại không hỗ trợ ghim biểu tượng tùy chỉnh."
                )
            )
        }

        val bitmap = decodeBoundedDataUrlBitmap(imageDataUrl)
            ?: renderActiveLauncherBitmap(context)
            ?: return Result.failure(IllegalStateException("Không thể tạo ảnh biểu tượng."))

        val launchIntent = Intent(context.applicationContext, MainActivity::class.java).apply {
            action = Intent.ACTION_MAIN
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }

        val shortcut = ShortcutInfoCompat.Builder(
            context,
            "custom_brand_${System.currentTimeMillis()}"
        )
            .setShortLabel(cleanLabel)
            .setLongLabel(cleanLabel)
            .setIcon(IconCompat.createWithBitmap(bitmap))
            .setIntent(launchIntent)
            .build()

        val requested = runCatching {
            ShortcutManagerCompat.requestPinShortcut(context, shortcut, null)
        }.getOrElse { err ->
            return Result.failure(err)
        }

        return if (requested) {
            Result.success("Đã gửi yêu cầu ghim \"$cleanLabel\" ra màn hình chính.")
        } else {
            Result.failure(IllegalStateException("Trình khởi chạy đã từ chối yêu cầu ghim biểu tượng."))
        }
    }

    internal fun decodeBoundedDataUrlBitmap(imageDataUrl: String): Bitmap? {
        val trimmed = imageDataUrl.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_DATA_URL_CHARS) return null
        if (!trimmed.startsWith("data:image/", ignoreCase = true)) return null
        val markerIdx = trimmed.indexOf(";base64,", ignoreCase = true)
        if (markerIdx < 0) return null

        val rawBase64 = trimmed.substring(markerIdx + ";base64,".length)
        if (rawBase64.isBlank()) return null

        val bytes = runCatching { Base64.decode(rawBase64, Base64.DEFAULT) }.getOrNull()
            ?: return null
        if (bytes.isEmpty()) return null

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sampleSize = 1
        while (
            bounds.outWidth / sampleSize > MAX_SHORTCUT_BITMAP_PX * 2 ||
            bounds.outHeight / sampleSize > MAX_SHORTCUT_BITMAP_PX * 2
        ) {
            sampleSize *= 2
        }

        val decoded = BitmapFactory.decodeByteArray(
            bytes,
            0,
            bytes.size,
            BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
        ) ?: return null

        val side = minOf(decoded.width, decoded.height)
        val xOffset = (decoded.width - side) / 2
        val yOffset = (decoded.height - side) / 2
        val cropped = if (decoded.width != decoded.height) {
            Bitmap.createBitmap(decoded, xOffset, yOffset, side, side).also {
                if (it !== decoded) decoded.recycle()
            }
        } else {
            decoded
        }

        val finalSize = side.coerceAtMost(MAX_SHORTCUT_BITMAP_PX)
        return if (cropped.width > finalSize || cropped.height > finalSize) {
            Bitmap.createScaledBitmap(cropped, finalSize, finalSize, true).also {
                if (it !== cropped) cropped.recycle()
            }
        } else {
            cropped
        }
    }

    private fun renderActiveLauncherBitmap(context: Context): Bitmap? {
        val resId = when (getActiveLauncherPreset(context)) {
            "emerald" -> R.mipmap.ic_launcher_emerald
            "crimson" -> R.mipmap.ic_launcher_crimson
            "platinum" -> R.mipmap.ic_launcher_platinum
            "cobalt" -> R.mipmap.ic_launcher_cobalt
            else -> R.mipmap.ic_launcher
        }
        val drawable = ContextCompat.getDrawable(context, resId) ?: return null
        val bitmap = Bitmap.createBitmap(
            TARGET_SHORTCUT_BITMAP_PX,
            TARGET_SHORTCUT_BITMAP_PX,
            Bitmap.Config.ARGB_8888
        )
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, canvas.width, canvas.height)
        drawable.draw(canvas)
        return bitmap
    }
}
