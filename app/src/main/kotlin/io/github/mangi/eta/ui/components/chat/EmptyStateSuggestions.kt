package io.github.mangi.eta.ui.components.chat

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.CompareArrows
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.DocumentScanner
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Translate
import androidx.compose.material.icons.rounded.Tune
import io.github.mangi.eta.data.model.AppearanceSettings
import io.github.mangi.eta.data.model.EmptyStateSuggestionMode

@Immutable
internal data class EmptySuggestionEntry(
    val id: String,
    val title: String,
    val icon: ImageVector,
    val prompt: String,
    val sendImmediately: Boolean,
    val requiresScreenAccess: Boolean = false,
)

internal object EmptyStateSuggestionCatalog {
    private const val RECENT_CRASH_WINDOW_MS = 24L * 60L * 60L * 1000L

    fun resolveForDisplay(
        appearance: AppearanceSettings,
        hasScreenAccess: Boolean,
        recentCrashTimestampMs: Long?,
        nowMs: Long,
        batchSeed: Int,
        zhUi: Boolean,
    ): List<EmptySuggestionEntry> {
        return when (appearance.emptyStateSuggestionMode) {
            EmptyStateSuggestionMode.HIDDEN -> emptyList()
            EmptyStateSuggestionMode.CUSTOM -> appearance.customQuickPrompts
                .take(6)
                .map { custom ->
                    EmptySuggestionEntry(
                        id = "custom-${custom.id}",
                        title = custom.title,
                        icon = Icons.Rounded.AutoAwesome,
                        prompt = custom.prompt,
                        sendImmediately = custom.sendImmediately,
                    )
                }
            EmptyStateSuggestionMode.SMART -> {
                val pool = smartPool(zhUi = zhUi).filter { entry ->
                    !entry.requiresScreenAccess || hasScreenAccess
                }
                val hasFreshCrash = recentCrashTimestampMs != null &&
                    (nowMs - recentCrashTimestampMs) in 0L..RECENT_CRASH_WINDOW_MS
                val result = mutableListOf<EmptySuggestionEntry>()
                if (hasFreshCrash) {
                    result += EmptySuggestionEntry(
                        id = "fresh_crash_doctor",
                        title = if (zhUi) "诊断上次异常崩溃原因" else "Diagnose recent crash",
                        icon = Icons.Rounded.BugReport,
                        prompt = if (zhUi) {
                            "请使用 \$eta-flat-doctor 检查我最近的崩溃日志并给出排查建议。"
                        } else {
                            "Please use \$eta-flat-doctor to inspect my latest crash report and explain how to fix it."
                        },
                        sendImmediately = true,
                    )
                }
                val need = (4 - result.size).coerceAtLeast(0)
                if (pool.isNotEmpty() && need > 0) {
                    val start = ((batchSeed % pool.size) + pool.size) % pool.size
                    for (offset in 0 until minOf(need, pool.size)) {
                        val candidate = pool[(start + offset) % pool.size]
                        if (result.none { it.id == candidate.id }) {
                            result += candidate
                        }
                    }
                }
                result
            }
        }
    }

    private fun smartPool(zhUi: Boolean): List<EmptySuggestionEntry> = if (zhUi) {
        listOf(
            EmptySuggestionEntry(
                id = "self_doctor",
                title = "一键自检 Eta 环境与配置",
                icon = Icons.Rounded.Tune,
                prompt = "请使用 \$eta-flat-doctor 只读检查我的 Eta Flat 当前环境、权限与配置状态，并给出精简排查建议。",
                sendImmediately = true,
            ),
            EmptySuggestionEntry(
                id = "image_search_template",
                title = "联网搜图并整理画廊：",
                icon = Icons.Rounded.Image,
                prompt = "帮我联网搜索高清图片并用 eta-gallery 整理展示：",
                sendImmediately = false,
            ),
            EmptySuggestionEntry(
                id = "web_summary_template",
                title = "总结网页或长文要点：",
                icon = Icons.Rounded.Language,
                prompt = "请帮我打开并提炼这篇网页的核心内容与结论：",
                sendImmediately = false,
            ),
            EmptySuggestionEntry(
                id = "code_helper_template",
                title = "写一段脚本或修 Bug：",
                icon = Icons.Rounded.Code,
                prompt = "帮我编写或排查下面这段代码/脚本：",
                sendImmediately = false,
            ),
            EmptySuggestionEntry(
                id = "device_health",
                title = "查看设备存储与内存占用",
                icon = Icons.Rounded.Memory,
                prompt = "请检查当前设备的内存占用、可用存储空间及后台负载，给出简明结论。",
                sendImmediately = true,
            ),
            EmptySuggestionEntry(
                id = "plugin_builder_template",
                title = "制作或修复 Eta 插件：",
                icon = Icons.Rounded.Extension,
                prompt = "使用 \$plugin-builder 帮我创建或移植一个 .etaplugin 插件：",
                sendImmediately = false,
            ),
            EmptySuggestionEntry(
                id = "polish_copy_template",
                title = "润色或改写这段文案：",
                icon = Icons.Rounded.Edit,
                prompt = "请按清晰、自然、不油腻的风格帮我润色这段内容：",
                sendImmediately = false,
            ),
            EmptySuggestionEntry(
                id = "translate_template",
                title = "中英对照地道翻译：",
                icon = Icons.Rounded.Translate,
                prompt = "请将以下内容地道翻译（保留专业术语）：",
                sendImmediately = false,
            ),
            EmptySuggestionEntry(
                id = "compare_options_template",
                title = "对比多个方案帮我选：",
                icon = Icons.AutoMirrored.Rounded.CompareArrows,
                prompt = "我想在几个方案之间做选择，先了解我的需求并给出对比选项：",
                sendImmediately = false,
            ),
            EmptySuggestionEntry(
                id = "shell_cmd_template",
                title = "生成一条终端/ADB 命令：",
                icon = Icons.Rounded.Terminal,
                prompt = "帮我写一条可直接执行的命令并说明注意事项：",
                sendImmediately = false,
            ),
            EmptySuggestionEntry(
                id = "analyze_screen",
                title = "分析当前屏幕内容",
                icon = Icons.Rounded.DocumentScanner,
                prompt = "观察当前屏幕正在显示的内容，帮我提炼重点或给出下一步建议。",
                sendImmediately = true,
                requiresScreenAccess = true,
            ),
            EmptySuggestionEntry(
                id = "today_brief",
                title = "查一下今天科技圈热点",
                icon = Icons.Rounded.AutoAwesome,
                prompt = "帮我联网检索今天值得关注的 5 条科技与 AI 动态，附简短点评。",
                sendImmediately = true,
            ),
        )
    } else {
        listOf(
            EmptySuggestionEntry(
                id = "self_doctor",
                title = "Run Eta environment diagnostics",
                icon = Icons.Rounded.Tune,
                prompt = "Please run \$eta-flat-doctor to inspect my Eta Flat setup, permissions, and configs (read-only).",
                sendImmediately = true,
            ),
            EmptySuggestionEntry(
                id = "image_search_template",
                title = "Search images into gallery: ",
                icon = Icons.Rounded.Image,
                prompt = "Search the web for high-res images and present them with eta-gallery: ",
                sendImmediately = false,
            ),
            EmptySuggestionEntry(
                id = "web_summary_template",
                title = "Summarize a webpage: ",
                icon = Icons.Rounded.Language,
                prompt = "Open and summarize the key takeaways from: ",
                sendImmediately = false,
            ),
            EmptySuggestionEntry(
                id = "code_helper_template",
                title = "Write a script or fix a bug: ",
                icon = Icons.Rounded.Code,
                prompt = "Help me write or debug this code/script: ",
                sendImmediately = false,
            ),
            EmptySuggestionEntry(
                id = "device_health",
                title = "Check memory and storage usage",
                icon = Icons.Rounded.Memory,
                prompt = "Check current device memory pressure and available storage and summarize concisely.",
                sendImmediately = true,
            ),
            EmptySuggestionEntry(
                id = "plugin_builder_template",
                title = "Build or port an Eta plugin: ",
                icon = Icons.Rounded.Extension,
                prompt = "Use \$plugin-builder to create or port an .etaplugin package for: ",
                sendImmediately = false,
            ),
            EmptySuggestionEntry(
                id = "polish_copy_template",
                title = "Polish or rewrite text: ",
                icon = Icons.Rounded.Edit,
                prompt = "Rewrite the following text to be clear and natural: ",
                sendImmediately = false,
            ),
            EmptySuggestionEntry(
                id = "translate_template",
                title = "Translate naturally: ",
                icon = Icons.Rounded.Translate,
                prompt = "Translate the following content naturally while keeping technical terms accurate: ",
                sendImmediately = false,
            ),
            EmptySuggestionEntry(
                id = "compare_options_template",
                title = "Compare options & help me decide: ",
                icon = Icons.AutoMirrored.Rounded.CompareArrows,
                prompt = "Help me compare options and choose the best approach for: ",
                sendImmediately = false,
            ),
            EmptySuggestionEntry(
                id = "shell_cmd_template",
                title = "Craft a shell / ADB command: ",
                icon = Icons.Rounded.Terminal,
                prompt = "Write a safe shell/ADB command and briefly explain what it does: ",
                sendImmediately = false,
            ),
            EmptySuggestionEntry(
                id = "analyze_screen",
                title = "Analyze current screen",
                icon = Icons.Rounded.DocumentScanner,
                prompt = "Inspect the current screen content and summarize key points or next actions.",
                sendImmediately = true,
                requiresScreenAccess = true,
            ),
            EmptySuggestionEntry(
                id = "today_brief",
                title = "Today's tech & AI highlights",
                icon = Icons.Rounded.AutoAwesome,
                prompt = "Search the web for 5 notable tech and AI updates today with concise takeaways.",
                sendImmediately = true,
            ),
        )
    }
}
