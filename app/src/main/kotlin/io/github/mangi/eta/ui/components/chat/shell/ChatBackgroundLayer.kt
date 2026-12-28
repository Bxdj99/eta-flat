package io.github.mangi.eta.ui.components.chat.shell

import android.graphics.BitmapFactory
import android.os.Build
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.data.model.ChatBackgroundSettings
import io.github.mangi.eta.data.model.ChatBackgroundType
import io.github.mangi.eta.data.model.ChatMessageSurfaceStyle
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 聊天区静态背景层。
 *
 * 设计取舍（与「渐进模糊」壳层的本质区别）：
 * - 这里只画一张**静态**底图，模糊也只在解码后的位图 Image 上做单次 `Modifier.blur`；
 * - 绝不对消息卡片做 backdrop 实时采样，滚动时没有任何离屏重绘，长列表也不掉帧；
 * - 任何异常（文件缺失、解码失败、空字节）都静默降级回纯底色，绝不出现黑块或空洞。
 */
@Composable
internal fun ChatBackgroundLayer(
    settings: ChatBackgroundSettings,
    modifier: Modifier = Modifier,
) {
    val palette = rememberFlatChatPalette()
    val isDark = MiuixTheme.colorScheme.surface.luminance() < 0.5f
    val baseColor = if (isDark) palette.pageBackground else Color(0xFFFFFFFF)
    val dimAlpha = settings.dimAlpha.coerceIn(0f, 0.7f)
    val veilColor = if (isDark) Color.Black else Color(0xFFF8F9FC)

    Box(modifier = modifier.fillMaxSize()) {
        when (settings.type) {
            ChatBackgroundType.NONE -> {
                Box(modifier = Modifier.fillMaxSize().background(baseColor))
            }

            ChatBackgroundType.PRESET_GRADIENT -> {
                val preset = ChatBackgroundPresets.findPreset(settings.presetId)
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(ChatBackgroundPresets.brushFor(preset, isDark)),
                )
                if (dimAlpha > 0f) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(veilColor.copy(alpha = dimAlpha)),
                    )
                }
            }

            ChatBackgroundType.CUSTOM_IMAGE -> {
                val path = settings.customImagePath?.takeIf { it.isNotBlank() }
                val cachedInitial = if (path != null) peekCachedWallpaper(path) else null
                val bitmap by produceState<ImageBitmap?>(initialValue = cachedInitial, path) {
                    value = if (path == null) {
                        null
                    } else {
                        peekCachedWallpaper(path) ?: withContext(Dispatchers.IO) { decodeWallpaper(path) }
                    }
                }

                val image = bitmap
                if (image == null) {
                    // 文件缺失 / 解码失败 / 空字节：直接退默认纯底色，不显示错误状态。
                    Box(modifier = Modifier.fillMaxSize().background(baseColor))
                } else {
                    val blurDp = settings.blurDp.coerceIn(0f, 24f)
                    val imageModifier = if (blurDp > 0f && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        Modifier.fillMaxSize().blur(blurDp.dp)
                    } else {
                        Modifier.fillMaxSize()
                    }
                    Image(
                        bitmap = image,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = imageModifier,
                    )
                }

                if (dimAlpha > 0f) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(veilColor.copy(alpha = dimAlpha)),
                    )
                }
            }
        }
    }
}

/**
 * 消息卡片底板色。
 *
 * 返回 `null` 表示「不要底板」——即 [ChatBackgroundType.NONE] 或 [ChatMessageSurfaceStyle.TRANSPARENT] 时
 * 沿用聊天页通透排版（柔和渐变预设下直接铺在背景上，不强包白卡）。
 */
internal fun resolveChatMessageCardSurface(
    settings: ChatBackgroundSettings,
    isDark: Boolean,
): Color? {
    if (settings.type == ChatBackgroundType.NONE || settings.surfaceStyle == ChatMessageSurfaceStyle.TRANSPARENT) {
        return null
    }
    return when (settings.surfaceStyle) {
        ChatMessageSurfaceStyle.TRANSPARENT -> null
        ChatMessageSurfaceStyle.SOLID_CARD -> {
            if (isDark) Color(0xFF1C1D21) else Color(0xFFFFFFFF)
        }
        ChatMessageSurfaceStyle.TRANSLUCENT_CARD -> {
            val alpha = settings.cardAlpha.coerceIn(0.55f, 0.96f)
            if (isDark) {
                Color(0xFF18191D).copy(alpha = alpha)
            } else {
                Color(0xFFFFFFFF).copy(alpha = alpha)
            }
        }
    }
}

/**
 * 消息卡片描边色：与底板配套，无背景或无底板模式返回全透明（等价于不画描边）。
 */
internal fun resolveChatMessageCardBorder(
    settings: ChatBackgroundSettings,
    isDark: Boolean,
): Color {
    if (settings.type == ChatBackgroundType.NONE || settings.surfaceStyle == ChatMessageSurfaceStyle.TRANSPARENT) {
        return Color.Transparent
    }
    return when (settings.surfaceStyle) {
        ChatMessageSurfaceStyle.TRANSPARENT -> Color.Transparent
        ChatMessageSurfaceStyle.SOLID_CARD -> {
            if (isDark) Color.White.copy(alpha = 0.07f) else Color.Black.copy(alpha = 0.055f)
        }
        ChatMessageSurfaceStyle.TRANSLUCENT_CARD -> {
            if (isDark) Color.White.copy(alpha = 0.12f) else Color.Black.copy(alpha = 0.075f)
        }
    }
}

/** 预设渐变的展示用小色块（用于设置页的圆形色标）。 */
internal fun presetSwatchBrush(preset: ChatBackgroundPreset, isDark: Boolean): Brush =
    ChatBackgroundPresets.brushFor(preset, isDark)

@Volatile
private var cachedWallpaperKey: String? = null

@Volatile
private var cachedWallpaperBitmap: ImageBitmap? = null

private fun wallpaperCacheKey(file: File): String =
    "${file.absolutePath}|${file.lastModified()}|${file.length()}"

private fun peekCachedWallpaper(path: String): ImageBitmap? {
    val file = File(path.removePrefix("file://"))
    if (!file.isFile || file.length() <= 0L) return null
    val key = wallpaperCacheKey(file)
    return if (cachedWallpaperKey == key) cachedWallpaperBitmap else null
}

/**
 * 后台采样解码壁纸：长边限制 1920px，PNG/JPEG/WEBP 都走同一个 `BitmapFactory`。
 * 解码成功后放入单槽内存缓存，切页返回时零闪烁直出；任何异常都返回 null，由调用侧降级。
 */
private fun decodeWallpaper(path: String): ImageBitmap? = runCatching {
    val file = File(path.removePrefix("file://"))
    if (!file.isFile || file.length() <= 0L) return null
    val key = wallpaperCacheKey(file)
    if (cachedWallpaperKey == key) {
        cachedWallpaperBitmap?.let { return it }
    }

    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.absolutePath, bounds)
    val width = bounds.outWidth
    val height = bounds.outHeight
    if (width <= 0 || height <= 0) return null

    var sample = 1
    val limit = 1920
    while ((width / sample) > limit || (height / sample) > limit) {
        sample *= 2
    }

    BitmapFactory.decodeFile(
        file.absolutePath,
        BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = android.graphics.Bitmap.Config.ARGB_8888
        },
    )?.asImageBitmap()?.also { decoded ->
        cachedWallpaperKey = key
        cachedWallpaperBitmap = decoded
    }
}.getOrNull()
