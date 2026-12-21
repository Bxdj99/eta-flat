package io.github.mangi.eta.ui.markdown.rich

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import kotlinx.serialization.Serializable

/**
 * 富 Markdown 扩展块的统一数据契约（不可变、可序列化）。
 */

internal enum class MermaidDiagramKind {
    Flowchart,
    Sequence,
    ClassDiagram,
    StateDiagram,
    ErDiagram,
    Gantt,
    Pie,
    Mindmap,
    Unknown,
}

@Immutable
internal data class MermaidBlockSpec(
    val code: String,
    val kind: MermaidDiagramKind,
    val title: String? = null,
    val nodeCountHint: Int = 0,
)

@Serializable
internal enum class ChartKind {
    Bar,
    Line,
    Donut,
}

@Immutable
@Serializable
internal data class ChartDataPoint(
    val label: String,
    val value: Float,
    val colorHex: String? = null,
)

@Immutable
@Serializable
internal data class ChartSeries(
    val name: String,
    val values: List<Float>,
    val colorHex: String? = null,
)

@Immutable
@Serializable
internal data class ChartBlockSpec(
    val kind: ChartKind,
    val title: String? = null,
    val subtitle: String? = null,
    val unit: String? = null,
    val labels: List<String> = emptyList(),
    val series: List<ChartSeries> = emptyList(),
    val slices: List<ChartDataPoint> = emptyList(),
)

@Serializable
internal enum class ImageGalleryLayout {
    Auto,
    Grid,
    Stack,
}

@Immutable
@Serializable
internal data class ImageGridItemSpec(
    val url: String,
    val caption: String? = null,
    val aspectRatio: Float? = null,
    val title: String? = null,
    val author: String? = null,
    val meta: String? = null,
    val referer: String? = null,
    val fallbackUrl: String? = null,
    val sourceUrl: String? = null,
)

@Immutable
@Serializable
internal data class ImageGridSpec(
    val title: String? = null,
    val items: List<ImageGridItemSpec>,
    val layout: ImageGalleryLayout = ImageGalleryLayout.Auto,
    val subtitle: String? = null,
    val badge: String? = null,
)

@Serializable
internal enum class TaskStepState {
    Pending,
    Running,
    Completed,
    Failed,
}

@Immutable
@Serializable
internal data class TaskStepSpec(
    val title: String,
    val detail: String? = null,
    val state: TaskStepState = TaskStepState.Pending,
)

@Immutable
@Serializable
internal data class TaskStatusSpec(
    val title: String,
    val summary: String? = null,
    val status: TaskStepState = TaskStepState.Running,
    val progress: Float? = null,
    val steps: List<TaskStepSpec> = emptyList(),
)

@Immutable
@Serializable
internal data class VideoCardSpec(
    val url: String,
    val title: String? = null,
    val subtitle: String? = null,
    val posterUrl: String? = null,
    val durationSeconds: Int? = null,
    val aspectRatio: Float? = null,
    val referer: String? = null,
    val sourceUrl: String? = null,
)

/**
 * 代码词法高亮色板：后台线程生成 `AnnotatedString` 时直接取用 [forTheme]，
 * 组合期也可通过 [rememberCodeHighlightPalette] 获取完全一致的颜色配置。
 */
@Immutable
internal data class CodeHighlightPalette(
    val plain: Color,
    val keyword: Color,
    val string: Color,
    val comment: Color,
    val number: Color,
    val type: Color,
    val function: Color,
    val annotation: Color,
    val punctuation: Color,
) {
    companion object {
        fun forTheme(isDark: Boolean): CodeHighlightPalette = if (isDark) {
            CodeHighlightPalette(
                plain = Color(0xFFE5E7EB),
                keyword = Color(0xFFC084FC),
                string = Color(0xFF86EFAC),
                comment = Color(0xFF7B8494),
                number = Color(0xFFFCA5A5),
                type = Color(0xFF93C5FD),
                function = Color(0xFF67E8F9),
                annotation = Color(0xFFFCD34D),
                punctuation = Color(0xFF9CA3AF),
            )
        } else {
            CodeHighlightPalette(
                plain = Color(0xFF1F2937),
                keyword = Color(0xFF7C3AED),
                string = Color(0xFF047857),
                comment = Color(0xFF6B7280),
                number = Color(0xFFB91C1C),
                type = Color(0xFF1D4ED8),
                function = Color(0xFF0E7490),
                annotation = Color(0xFFB45309),
                punctuation = Color(0xFF4B5563),
            )
        }
    }
}

@Composable
internal fun rememberCodeHighlightPalette(isDark: Boolean): CodeHighlightPalette =
    remember(isDark) { CodeHighlightPalette.forTheme(isDark) }

// ── 二期扩展：声明式交互表单（eta-ui）与可编辑写作文档（eta-doc） ────────

@Serializable
internal enum class UiControlKind {
    Radio,
    Checkbox,
    Segmented,
    Slider,
    TextInput,
    Link,
}

@Immutable
@Serializable
internal data class UiOptionSpec(
    val value: String,
    val label: String,
    val description: String? = null,
)

@Immutable
@Serializable
internal data class UiControlSpec(
    val id: String,
    val kind: UiControlKind,
    val label: String,
    val description: String? = null,
    val required: Boolean = false,
    val options: List<UiOptionSpec> = emptyList(),
    val defaultValue: String? = null,
    val defaultValues: List<String> = emptyList(),
    val min: Float = 0f,
    val max: Float = 100f,
    val step: Float = 1f,
    val unit: String? = null,
    val placeholder: String? = null,
    val multiline: Boolean = false,
    val url: String? = null,
    val buttonText: String? = null,
)

@Immutable
@Serializable
internal data class InteractiveUiSpec(
    val id: String? = null,
    val title: String? = null,
    val description: String? = null,
    val submitLabel: String? = null,
    val controls: List<UiControlSpec>,
)

@Serializable
internal enum class DocumentBlockKind {
    Article,
    Email,
    Outline,
    Notes,
    CodeDoc,
    Generic,
}

@Immutable
@Serializable
internal data class DocumentBlockSpec(
    val id: String? = null,
    val title: String,
    val kind: DocumentBlockKind = DocumentBlockKind.Generic,
    val content: String,
    val summary: String? = null,
    val editable: Boolean = true,
)
