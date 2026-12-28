package io.github.mangi.eta.ui.components.chat.shell

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import java.io.File
import java.io.FileOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 聊天自定义壁纸本地存储：
 * 从相册 Uri 按长边不超过 1920px 采样解码并落盘至应用私有目录，
 * 避免原图过大引起 OOM 或后续系统收回临时图库 Uri 读取权限导致黑屏。
 */
internal object ChatBackgroundStorage {
    private const val DIR_NAME = "chat_backgrounds"
    private const val MAX_EDGE_PX = 1920
    private const val JPEG_QUALITY = 88

    suspend fun importWallpaper(context: Context, sourceUri: Uri): String? = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val resolver = appContext.contentResolver
        val dir = File(appContext.filesDir, DIR_NAME).apply { mkdirs() }

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching {
            resolver.openInputStream(sourceUri)?.use { input ->
                BitmapFactory.decodeStream(input, null, bounds)
            }
        }
        val rawW = bounds.outWidth
        val rawH = bounds.outHeight
        if (rawW <= 0 || rawH <= 0) return@withContext null

        var sample = 1
        while ((rawW / sample) > MAX_EDGE_PX || (rawH / sample) > MAX_EDGE_PX) {
            sample *= 2
        }
        val decoded = runCatching {
            resolver.openInputStream(sourceUri)?.use { input ->
                BitmapFactory.decodeStream(
                    input,
                    null,
                    BitmapFactory.Options().apply { inSampleSize = sample },
                )
            }
        }.getOrNull() ?: return@withContext null

        val targetFile = File(dir, "wallpaper_${System.currentTimeMillis()}.jpg")
        val tempFile = File(dir, ".${targetFile.name}.tmp")
        val saved = runCatching {
            val scaled = downscaleIfNeeded(decoded, MAX_EDGE_PX)
            FileOutputStream(tempFile).use { out ->
                scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
            }
            if (scaled !== decoded) scaled.recycle()
            decoded.recycle()
            if (targetFile.exists()) targetFile.delete()
            tempFile.renameTo(targetFile)
        }.getOrDefault(false)

        if (!saved) {
            runCatching { tempFile.delete() }
            runCatching { decoded.recycle() }
            return@withContext null
        }

        dir.listFiles()?.forEach { existing ->
            if (existing.isFile && existing.absolutePath != targetFile.absolutePath) {
                runCatching { existing.delete() }
            }
        }
        targetFile.absolutePath
    }

    suspend fun clearCustomWallpaper(context: Context) = withContext(Dispatchers.IO) {
        val dir = File(context.applicationContext.filesDir, DIR_NAME)
        dir.listFiles()?.forEach { existing ->
            if (existing.isFile) runCatching { existing.delete() }
        }
    }

    private fun downscaleIfNeeded(bitmap: Bitmap, maxEdge: Int): Bitmap {
        val w = bitmap.width
        val h = bitmap.height
        val longest = maxOf(w, h)
        if (longest <= maxEdge || longest <= 0) return bitmap
        val ratio = maxEdge.toFloat() / longest.toFloat()
        val dstW = (w * ratio).toInt().coerceAtLeast(1)
        val dstH = (h * ratio).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, dstW, dstH, true)
    }
}
