package io.github.mangi.eta.ui.icon

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager

internal object AppIconManager {

    fun currentActiveId(context: Context, fallbackId: String): String {
        val pm = context.packageManager
        val pkg = context.packageName
        AppIconCatalog.presets.forEach { preset ->
            val state = runCatching {
                pm.getComponentEnabledSetting(ComponentName(pkg, preset.aliasClassName))
            }.getOrDefault(PackageManager.COMPONENT_ENABLED_STATE_DEFAULT)
            if (state == PackageManager.COMPONENT_ENABLED_STATE_ENABLED) {
                return preset.id
            }
        }
        return AppIconCatalog.findById(fallbackId).id
    }

    /**
     * 先启用目标 alias，再禁用其余 alias，始终附带 `DONT_KILL_APP`，
     * 并保持 `.ui.MainActivity` 本体长期处于启用状态，确保通知与分享跳转绝不失效。
     */
    fun applyIcon(context: Context, iconId: String): Boolean {
        val target = AppIconCatalog.findById(iconId)
        val pm = context.packageManager
        val pkg = context.packageName
        return runCatching {
            pm.setComponentEnabledSetting(
                ComponentName(pkg, target.aliasClassName),
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                PackageManager.DONT_KILL_APP,
            )
            AppIconCatalog.presets.forEach { preset ->
                if (preset.id != target.id) {
                    pm.setComponentEnabledSetting(
                        ComponentName(pkg, preset.aliasClassName),
                        PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                        PackageManager.DONT_KILL_APP,
                    )
                }
            }
            true
        }.getOrDefault(false)
    }
}
