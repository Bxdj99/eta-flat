package io.github.mangi.eta.ui.icon

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import io.github.mangi.eta.ui.MainActivity
import java.util.UUID
import kotlin.math.min

internal object CustomShortcutHelper {
    private const val SHORTCUT_ICON_SIZE_PX = 256

    fun loadSquareShortcutBitmap(context: Context, uri: Uri): Bitmap? = runCatching {
        val rawBitmap = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val source = ImageDecoder.createSource(context.contentResolver, uri)
            ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val w = info.size.width.coerceAtLeast(1)
                val h = info.size.height.coerceAtLeast(1)
                val maxSide = maxOf(w, h)
                if (maxSide > SHORTCUT_ICON_SIZE_PX * 2) {
                    val scale = (SHORTCUT_ICON_SIZE_PX * 2).toFloat() / maxSide.toFloat()
                    decoder.setTargetSize(
                        (w * scale).toInt().coerceAtLeast(1),
                        (h * scale).toInt().coerceAtLeast(1),
                    )
                }
            }
        } else {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream)
            }
        } ?: return@runCatching null

        val side = min(rawBitmap.width, rawBitmap.height).coerceAtLeast(1)
        val x = ((rawBitmap.width - side) / 2).coerceAtLeast(0)
        val y = ((rawBitmap.height - side) / 2).coerceAtLeast(0)
        val cropped = Bitmap.createBitmap(rawBitmap, x, y, side, side)
        val scaled = if (side == SHORTCUT_ICON_SIZE_PX) {
            cropped
        } else {
            Bitmap.createScaledBitmap(cropped, SHORTCUT_ICON_SIZE_PX, SHORTCUT_ICON_SIZE_PX, true)
        }
        if (cropped !== rawBitmap && cropped !== scaled) cropped.recycle()
        if (rawBitmap !== scaled) rawBitmap.recycle()
        scaled
    }.getOrNull()

    fun pinCustomShortcut(
        context: Context,
        label: String,
        iconBitmap: Bitmap,
    ): Boolean {
        val appContext = context.applicationContext
        if (!ShortcutManagerCompat.isRequestPinShortcutSupported(appContext)) {
            return false
        }
        val cleanLabel = label.trim().ifBlank { "Eta Flat" }
        val launchIntent = Intent(appContext, MainActivity::class.java).apply {
            action = Intent.ACTION_MAIN
            addCategory(Intent.CATEGORY_LAUNCHER)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val shortcut = ShortcutInfoCompat.Builder(appContext, "eta-custom-${UUID.randomUUID()}")
            .setShortLabel(cleanLabel)
            .setLongLabel(cleanLabel)
            .setIcon(IconCompat.createWithAdaptiveBitmap(iconBitmap))
            .setIntent(launchIntent)
            .build()
        return runCatching {
            ShortcutManagerCompat.requestPinShortcut(appContext, shortcut, null)
        }.getOrDefault(false)
    }
}
