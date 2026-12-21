package io.github.mangi.eta.agent.plugin.model

import androidx.compose.runtime.Immutable
import io.github.mangi.eta.ui.markdown.rich.ChartBlockSpec
import io.github.mangi.eta.ui.markdown.rich.TaskStatusSpec

/**
 * 声明式原生插件视图节点树（@Immutable）。
 *
 * 复用 Eta Flat 现有的 [ChartBlockSpec] 与 [TaskStatusSpec]，保证 P1 独立面板与 P2 工具卡片共用同一渲染器。
 */
internal enum class PluginTone {
    NORMAL,
    MUTED,
    GOOD,
    WARN,
    BAD,
    INFO;

    companion object {
        fun parse(raw: String?): PluginTone = when (raw?.trim()?.lowercase()) {
            "muted", "secondary" -> MUTED
            "good", "success", "positive" -> GOOD
            "warn", "warning", "caution" -> WARN
            "bad", "danger", "error", "negative" -> BAD
            "info", "note" -> INFO
            else -> NORMAL
        }
    }
}

@Immutable
internal sealed interface PluginViewNode {
    @Immutable
    data class Column(
        val title: String? = null,
        val gapDp: Int = 10,
        val paddingDp: Int = 0,
        val children: List<PluginViewNode> = emptyList(),
    ) : PluginViewNode

    @Immutable
    data class Row(
        val gapDp: Int = 8,
        val children: List<PluginViewNode> = emptyList(),
    ) : PluginViewNode

    @Immutable
    data class Text(
        val text: String,
        val sizeSp: Int = 14,
        val bold: Boolean = false,
        val tone: PluginTone = PluginTone.NORMAL,
    ) : PluginViewNode

    @Immutable
    data class Metric(
        val label: String,
        val value: String,
        val caption: String? = null,
        val tone: PluginTone = PluginTone.NORMAL,
    ) : PluginViewNode

    @Immutable
    data class KeyValueItem(
        val label: String,
        val value: String,
        val tone: PluginTone = PluginTone.NORMAL,
    )

    @Immutable
    data class KeyValue(
        val items: List<KeyValueItem>,
    ) : PluginViewNode

    @Immutable
    data class Progress(
        val label: String? = null,
        val value: Float,
        val max: Float = 100f,
        val caption: String? = null,
        val tone: PluginTone = PluginTone.INFO,
    ) : PluginViewNode

    @Immutable
    data class Callout(
        val text: String,
        val tone: PluginTone = PluginTone.INFO,
    ) : PluginViewNode

    @Immutable
    data class ListRowItem(
        val title: String,
        val subtitle: String? = null,
        val trailing: String? = null,
        val tone: PluginTone = PluginTone.NORMAL,
        val action: String? = null,
    )

    @Immutable
    data class ListBlock(
        val items: List<ListRowItem>,
    ) : PluginViewNode

    @Immutable
    data class Table(
        val columns: List<String>,
        val rows: List<List<String>>,
    ) : PluginViewNode

    @Immutable
    data class Chart(
        val spec: ChartBlockSpec,
    ) : PluginViewNode

    @Immutable
    data class Steps(
        val spec: TaskStatusSpec,
    ) : PluginViewNode

    @Immutable
    data class ButtonItem(
        val text: String,
        val action: String,
        val primary: Boolean = false,
    )

    @Immutable
    data class Button(
        val text: String,
        val action: String,
        val primary: Boolean = false,
    ) : PluginViewNode

    @Immutable
    data class Actions(
        val items: List<ButtonItem>,
    ) : PluginViewNode

    @Immutable
    data class Slider(
        val label: String? = null,
        val min: Float,
        val max: Float,
        val step: Float,
        val value: Float,
        val suffix: String = "",
        val action: String,
    ) : PluginViewNode

    @Immutable
    data class Switch(
        val label: String,
        val detail: String? = null,
        val checked: Boolean,
        val action: String,
    ) : PluginViewNode

    @Immutable
    data class OptionEntry(
        val label: String,
        val value: String,
        val description: String? = null,
    )

    @Immutable
    data class Options(
        val action: String,
        val multi: Boolean = false,
        val selected: List<String> = emptyList(),
        val options: List<OptionEntry>,
    ) : PluginViewNode

    @Immutable
    data class TextInput(
        val label: String,
        val value: String = "",
        val placeholder: String = "",
        val submitLabel: String = "确认",
        val action: String,
    ) : PluginViewNode

    @Immutable
    data class Image(
        val src: String,
        val heightDp: Int = 180,
        val generation: Int = 0,
        val caption: String? = null,
    ) : PluginViewNode

    @Immutable
    data object Divider : PluginViewNode

    @Immutable
    data class Spacer(val sizeDp: Int = 8) : PluginViewNode

    @Immutable
    data class Fallback(val message: String) : PluginViewNode
}

@Immutable
internal data class PluginViewDocument(
    val root: PluginViewNode,
    val title: String? = null,
    val truncated: Boolean = false,
    val warnings: List<String> = emptyList(),
)
