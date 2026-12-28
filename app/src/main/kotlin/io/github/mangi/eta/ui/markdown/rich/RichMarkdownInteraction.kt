package io.github.mangi.eta.ui.markdown.rich

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.mutableStateMapOf
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 富 Markdown 交互宿主：把消息流内的卡片交互（表单提交/回填、文档修订同步/发回润色）
 * 接到外层聊天界面，避免改动上游状态层与数据库结构。
 */
@Immutable
internal data class RichMarkdownInteractionHost(
    val onSendPrompt: (String) -> Unit,
    val onFillInput: (String) -> Unit,
    val revisionStore: DocumentRevisionStore,
    val formStateStore: InteractiveFormStateStore,
)

internal val LocalRichMarkdownHost = compositionLocalOf<RichMarkdownInteractionHost?> { null }
internal val LocalMarkdownMessageId = compositionLocalOf<String?> { null }

internal fun buildRichBlockKey(
    messageId: String?,
    blockId: String?,
    offset: Int,
): String {
    val msgPart = messageId?.takeIf { it.isNotBlank() } ?: "anon"
    val idPart = blockId?.takeIf { it.isNotBlank() } ?: "offset_$offset"
    return "$msgPart::$idPart"
}

@Immutable
internal data class DocumentRevisionState(
    val content: String,
    val edited: Boolean,
)

/**
 * 会话级写作文档修订存储：用 Compose Snapshot Map 记录修改后的全文，
 * 让列表卡片与全屏编辑页实时同步且滚动回收后不丢失。
 */
internal class DocumentRevisionStore {
    private val revisions = mutableStateMapOf<String, DocumentRevisionState>()

    fun getContent(docKey: String, initialContent: String): String =
        revisions[docKey]?.content ?: initialContent

    fun isEdited(docKey: String): Boolean =
        revisions[docKey]?.edited == true

    fun saveRevision(docKey: String, initialContent: String, newContent: String) {
        if (newContent == initialContent) {
            revisions.remove(docKey)
        } else {
            revisions[docKey] = DocumentRevisionState(content = newContent, edited = true)
        }
    }

    fun resetRevision(docKey: String) {
        revisions.remove(docKey)
    }
}

/**
 * 纯逻辑撤销/重做历史栈（供编辑页与单元测试使用）。
 */
internal class DocumentEditHistory(
    initialText: String,
    private val maxEntries: Int = 50,
) {
    private val history = ArrayDeque<String>().apply { addLast(initialText) }
    private var cursor = 0

    val current: String get() = history.elementAt(cursor)
    val canUndo: Boolean get() = cursor > 0
    val canRedo: Boolean get() = cursor < history.size - 1

    fun commit(nextText: String) {
        if (nextText == current) return
        while (history.size - 1 > cursor) {
            history.removeLast()
        }
        history.addLast(nextText)
        if (history.size > maxEntries.coerceAtLeast(2)) {
            history.removeFirst()
        }
        cursor = history.size - 1
    }

    fun undo(): String {
        if (canUndo) cursor -= 1
        return current
    }

    fun redo(): String {
        if (canRedo) cursor += 1
        return current
    }
}

@Immutable
internal data class SubmittedFormRecord(
    val values: Map<String, List<String>>,
    val summaryText: String,
)

internal class InteractiveFormStateStore {
    private val submitted = mutableStateMapOf<String, SubmittedFormRecord>()

    fun getSubmitted(formKey: String): SubmittedFormRecord? = submitted[formKey]

    fun markSubmitted(formKey: String, record: SubmittedFormRecord) {
        submitted[formKey] = record
    }

    fun clearSubmitted(formKey: String) {
        submitted.remove(formKey)
    }
}

/**
 * 将表单交互结果与文档润色请求整理成清晰可读的自然语言文本。
 */
internal object RichInteractionFormatter {
    fun formatFormSubmission(
        spec: InteractiveUiSpec,
        answers: Map<String, List<String>>,
    ): String = buildString {
        val header = spec.title?.trim()?.takeIf { it.isNotEmpty() }
        if (header != null) {
            append(header)
            append('\n')
        }
        var wroteAny = false
        for (control in spec.controls) {
            val rawValues = answers[control.id].orEmpty()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            if (rawValues.isEmpty()) continue

            val formattedValue = when (control.kind) {
                UiControlKind.Radio, UiControlKind.Segmented, UiControlKind.Checkbox -> {
                    val labelMap = control.options.associate { it.value to it.label }
                    rawValues.joinToString("、") { v -> labelMap[v] ?: v }
                }
                UiControlKind.Slider -> {
                    val numText = formatSliderNumber(rawValues.first())
                    val unit = control.unit?.trim()?.takeIf { it.isNotEmpty() }
                    if (unit != null) "$numText $unit" else numText
                }
                UiControlKind.TextInput -> rawValues.first()
                UiControlKind.Link -> null
            } ?: continue
            if (wroteAny) append('\n')
            append("- ")
            append(control.label)
            append("：")
            append(formattedValue)
            wroteAny = true
        }
    }.trim()

    fun formatDocumentFollowUpPrompt(
        title: String,
        revisedContent: String,
    ): String = buildString {
        append("请基于我修改后的《")
        append(title.ifBlank { "文档" })
        append("》继续润色完善：\n\n")
        append(revisedContent.trim())
    }

    fun countDocumentCharacters(text: String): Int =
        text.count { !it.isWhitespace() }

    private fun formatSliderNumber(raw: String): String {
        val f = raw.toFloatOrNull() ?: return raw
        if (!f.isFinite()) return raw
        val rounded = f.roundToInt()
        return if (abs(f - rounded) < 0.001f) {
            rounded.toString()
        } else {
            ((f * 100f).roundToInt() / 100f).toString()
        }
    }
}
