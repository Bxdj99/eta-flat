package io.github.mangi.eta.agent.plugin.model

import androidx.compose.runtime.Immutable

/**
 * 插件可申请的宿主权限枚举。
 *
 * 权限名称与 manifest.json 中的 `permissions` 数组保持一一对应。
 */
internal enum class PluginPermission(
    val key: String,
    val label: String,
    val description: String,
    val isSensitive: Boolean = false,
) {
    STORAGE(
        key = "storage",
        label = "持久化键值存储",
        description = "在插件隔离空间内保存配置与状态（上限 256 KB）",
    ),
    FS(
        key = "fs",
        label = "插件私有文件",
        description = "仅限读写插件自己目录内的文件，无法访问其他目录",
    ),
    NETWORK(
        key = "network",
        label = "访问公网接口",
        description = "允许向互联网 HTTPS/HTTP 服务发起请求",
    ),
    NETWORK_LOCAL(
        key = "network.local",
        label = "访问本机与局域网",
        description = "允许请求 127.0.0.1 / PRoot 本地服务与局域网设备",
        isSensitive = true,
    ),
    TOOLS_REGISTER(
        key = "tools.register",
        label = "向模型注册工具",
        description = "为 AI 增加可调用的本地插件工具",
    ),
    CLIPBOARD(
        key = "clipboard",
        label = "读取剪贴板",
        description = "在触发插件动作时读取当前剪贴板文本",
        isSensitive = true,
    ),
    CHAT_READ(
        key = "chat.read",
        label = "读取消息内容",
        description = "读取当前输入框草稿或选中的消息正文",
        isSensitive = true,
    ),
    OVERLAY(
        key = "overlay",
        label = "悬浮窗展示",
        description = "在其他应用上层显示桌宠或插件悬浮窗",
        isSensitive = true,
    ),
    AUTH(
        key = "auth",
        label = "账号与登录态",
        description = "允许插件通过系统托管方式使用已登录站点 Cookie（限白名单域名）或 Token 凭据",
        isSensitive = true,
    );

    companion object {
        private val byKey = entries.associateBy(PluginPermission::key)

        fun fromKey(key: String): PluginPermission? = byKey[key.trim()]
    }
}

internal enum class PluginSurface(val key: String, val label: String) {
    COMPOSER_ACTIONS("composer_actions", "输入框快捷胶囊"),
    MESSAGE_ACTIONS("message_actions", "消息长按菜单"),
    PANELS("panels", "独立原生面板"),
    OVERLAY("overlay", "悬浮窗"),
}

@Immutable
internal data class PluginStaticEffect(
    val type: String,
    val text: String = "",
    val target: String = "",
)

@Immutable
internal data class PluginActionContribution(
    val id: String,
    val label: String,
    val icon: String? = null,
    val effect: PluginStaticEffect? = null,
)

@Immutable
internal data class PluginPanelContribution(
    val id: String,
    val title: String,
    val icon: String? = null,
    val viewPath: String? = null,
)

@Immutable
internal data class PluginOverlayContribution(
    val enabled: Boolean = false,
    val width: Int = 200,
    val height: Int = 260,
    val draggable: Boolean = true,
    val clickThrough: Boolean = false,
)

@Immutable
internal data class PluginContributes(
    val composerActions: List<PluginActionContribution> = emptyList(),
    val messageActions: List<PluginActionContribution> = emptyList(),
    val panels: List<PluginPanelContribution> = emptyList(),
    val overlay: PluginOverlayContribution? = null,
)

internal enum class PluginAuthType(val key: String) {
    NONE("none"),
    WEB_LOGIN("web_login"),
    TOKEN("token");

    companion object {
        private val byKey = entries.associateBy(PluginAuthType::key)

        fun fromKey(key: String?): PluginAuthType? =
            key?.trim()?.lowercase()?.let(byKey::get)
    }
}

@Immutable
internal data class PluginAuthField(
    val key: String,
    val label: String,
    val placeholder: String = "",
    val secret: Boolean = true,
    val required: Boolean = true,
)

@Immutable
internal data class PluginAuthSpec(
    val type: PluginAuthType = PluginAuthType.NONE,
    val loginUrl: String? = null,
    val cookieDomains: List<String> = emptyList(),
    val checkCookie: String? = null,
    val hint: String = "",
    val fields: List<PluginAuthField> = emptyList(),
    val desktopMode: Boolean = false,
)

@Immutable
internal data class PluginManifest(
    val schemaVersion: Int,
    val id: String,
    val name: String,
    val description: String,
    val version: String,
    val author: String,
    val entry: String? = null,
    val permissions: Set<PluginPermission> = emptySet(),
    val contributes: PluginContributes = PluginContributes(),
    val category: String = "plugin",
    val builtin: Boolean = false,
    val auth: PluginAuthSpec? = null,
)

@Immutable
internal data class PluginToolDeclaration(
    val name: String,
    val description: String,
    val parametersJson: String = "{\"type\":\"object\",\"properties\":{}}",
)

@Immutable
internal data class InstalledPluginRecord(
    val manifest: PluginManifest,
    val enabled: Boolean = true,
    val disabledSurfaces: Set<String> = emptySet(),
    val registeredTools: List<PluginToolDeclaration> = emptyList(),
    val installedAtMs: Long = 0L,
    val source: String = "local",
    val lastError: String? = null,
    val consecutiveFailures: Int = 0,
    val circuitBroken: Boolean = false,
) {
    fun isSurfaceEnabled(surface: PluginSurface): Boolean =
        enabled && surface.key !in disabledSurfaces
}

@Immutable
internal data class PendingPluginInstall(
    val stagingId: String,
    val archivePath: String,
    val manifest: PluginManifest,
    val sourceLabel: String,
    val manifestPreview: String,
    val entryPreview: String,
    val registeredTools: List<PluginToolDeclaration> = emptyList(),
    val createdAtMs: Long = 0L,
)
