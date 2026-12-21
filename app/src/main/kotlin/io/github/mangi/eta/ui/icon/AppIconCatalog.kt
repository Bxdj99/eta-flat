package io.github.mangi.eta.ui.icon

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.runtime.Immutable
import androidx.core.content.ContextCompat
import io.github.mangi.eta.R

@Immutable
internal data class AppIconPreset(
    val id: String,
    val aliasClassName: String,
    @param:StringRes val labelRes: Int,
    @param:DrawableRes val mipmapRes: Int,
)

internal object AppIconCatalog {
    const val DEFAULT_ID = "default"

    val presets: List<AppIconPreset> = listOf(
        AppIconPreset(
            id = "default",
            aliasClassName = "io.github.mangi.eta.ui.LauncherIconDefault",
            labelRes = R.string.app_icon_default,
            mipmapRes = R.mipmap.ic_launcher,
        ),
        AppIconPreset(
            id = "obsidian",
            aliasClassName = "io.github.mangi.eta.ui.LauncherIconObsidian",
            labelRes = R.string.app_icon_obsidian,
            mipmapRes = R.mipmap.ic_launcher_obsidian,
        ),
        AppIconPreset(
            id = "liquid_glass",
            aliasClassName = "io.github.mangi.eta.ui.LauncherIconLiquidGlass",
            labelRes = R.string.app_icon_liquid_glass,
            mipmapRes = R.mipmap.ic_launcher_liquid_glass,
        ),
        AppIconPreset(
            id = "aurora",
            aliasClassName = "io.github.mangi.eta.ui.LauncherIconAurora",
            labelRes = R.string.app_icon_aurora,
            mipmapRes = R.mipmap.ic_launcher_aurora,
        ),
        AppIconPreset(
            id = "sunset",
            aliasClassName = "io.github.mangi.eta.ui.LauncherIconSunset",
            labelRes = R.string.app_icon_sunset,
            mipmapRes = R.mipmap.ic_launcher_sunset,
        ),
        AppIconPreset(
            id = "mint",
            aliasClassName = "io.github.mangi.eta.ui.LauncherIconMint",
            labelRes = R.string.app_icon_mint,
            mipmapRes = R.mipmap.ic_launcher_mint,
        ),
        AppIconPreset(
            id = "terminal",
            aliasClassName = "io.github.mangi.eta.ui.LauncherIconTerminal",
            labelRes = R.string.app_icon_terminal,
            mipmapRes = R.mipmap.ic_launcher_terminal,
        ),
        AppIconPreset(
            id = "minimal",
            aliasClassName = "io.github.mangi.eta.ui.LauncherIconMinimal",
            labelRes = R.string.app_icon_minimal,
            mipmapRes = R.mipmap.ic_launcher_minimal,
        ),
    )

    fun findById(id: String?): AppIconPreset =
        presets.firstOrNull { it.id == id } ?: presets.first()

    fun renderPreviewBitmap(context: Context, preset: AppIconPreset, sizePx: Int = 160): Bitmap? =
        runCatching {
            val drawable = ContextCompat.getDrawable(context, preset.mipmapRes) ?: return@runCatching null
            val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            drawable.setBounds(0, 0, sizePx, sizePx)
            drawable.draw(canvas)
            bitmap
        }.getOrNull()
}
