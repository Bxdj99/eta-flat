package io.github.mangi.eta.ui.markdown.rich

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.eta.R
import io.github.mangi.eta.ui.markdown.MarkdownStyle
import kotlinx.coroutines.delay
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 写作文档卡片（`eta-doc` 围栏块）。
 *
 * - 只负责消息流内的书架式概览：标题 / 类型徽章 / 修订徽章 / 预览 / 字数 / 操作条；
 * - 全屏阅读与编辑交给同包的 [EtaDocumentEditorDialog]，正文与修订通过
 *   [DocumentRevisionStore] 在卡片与弹窗之间双向同步，滚动回收不丢改动；
 * - 扁平 14dp 圆角 + 0.5dp 描边，无毛玻璃、无 WebView。
 */
@Composable
internal fun EtaDocumentCard(
    spec: DocumentBlockSpec,
    blockOffset: Int,
    style: MarkdownStyle,
    modifier: Modifier = Modifier,
) {
    val host = LocalRichMarkdownHost.current
    val messageId = LocalMarkdownMessageId.current
    val docKey = remember(messageId, spec.id, blockOffset) {
        buildRichBlockKey(messageId, spec.id, blockOffset)
    }

    val latestContent = host?.revisionStore?.getContent(docKey, spec.content) ?: spec.content
    val isEdited = host?.revisionStore?.isEdited(docKey) == true
    val charCount = remember(latestContent) {
        RichInteractionFormatter.countDocumentCharacters(latestContent)
    }

    var showEditor by remember(docKey) { mutableStateOf(false) }
    var openInEditMode by remember(docKey) { mutableStateOf(false) }
    var copied by remember(docKey) { mutableStateOf(false) }

    @Suppress("DEPRECATION")
    val clipboard = LocalClipboardManager.current

    LaunchedEffect(copied) {
        if (copied) {
            delay(1_400L)
            copied = false
        }
    }

    val preview = remember(latestContent, spec.summary, isEdited) {
        if (!isEdited && !spec.summary.isNullOrBlank()) {
            spec.summary
        } else {
            documentPreview(latestContent)
        }
    }

    val cardShape = RoundedCornerShape(14.dp)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(cardShape)
            .background(style.codeBackground, cardShape)
            .border(0.5.dp, style.subtleBorderColor, cardShape)
            .clickable {
                openInEditMode = false
                showEditor = true
            }
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Rounded.Description,
                contentDescription = null,
                modifier = Modifier.size(15.dp),
                tint = MiuixTheme.colorScheme.primary,
            )
            Spacer(modifier = Modifier.width(7.dp))
            Text(
                text = spec.title,
                style = MiuixTheme.textStyles.footnote1.copy(
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.SemiBold,
                ),
                color = style.strongColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(modifier = Modifier.width(6.dp))
            Badge(text = spec.kind.displayLabel(), style = style, accent = style.secondaryColor)
            if (isEdited) {
                Spacer(modifier = Modifier.width(4.dp))
                Badge(
                    text = stringResource(R.string.rich_doc_edited_badge),
                    style = style,
                    accent = MiuixTheme.colorScheme.primary,
                )
            }
        }

        if (!preview.isNullOrBlank()) {
            Text(
                text = preview,
                style = MiuixTheme.textStyles.footnote2.copy(
                    fontSize = 12.5.sp,
                    lineHeight = 19.sp,
                ),
                color = style.secondaryColor,
                maxLines = 4,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(R.string.rich_doc_char_count, charCount),
                style = MiuixTheme.textStyles.footnote2.copy(fontSize = 11.sp),
                color = style.markerColor,
                maxLines = 1,
            )

            Spacer(modifier = Modifier.weight(1f))

            Row(
                modifier = Modifier
                    .clip(CircleShape)
                    .border(0.5.dp, style.subtleBorderColor, CircleShape)
                    .clickable {
                        @Suppress("DEPRECATION")
                        clipboard.setText(AnnotatedString(latestContent))
                        copied = true
                    }
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(
                    imageVector = if (copied) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                    contentDescription = null,
                    modifier = Modifier.size(12.dp),
                    tint = if (copied) MiuixTheme.colorScheme.primary else style.secondaryColor,
                )
                Text(
                    text = if (copied) {
                        stringResource(R.string.copy_copied)
                    } else {
                        stringResource(R.string.rich_doc_copy)
                    },
                    style = MiuixTheme.textStyles.footnote2.copy(
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium,
                    ),
                    color = if (copied) MiuixTheme.colorScheme.primary else style.secondaryColor,
                    maxLines = 1,
                )
            }

            Row(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(style.strongColor)
                    .clickable {
                        openInEditMode = spec.editable
                        showEditor = true
                    }
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(
                    imageVector = if (spec.editable) Icons.Rounded.Edit else Icons.Rounded.Visibility,
                    contentDescription = null,
                    modifier = Modifier.size(12.dp),
                    tint = style.codeBackground,
                )
                Text(
                    text = stringResource(
                        if (spec.editable) R.string.rich_doc_open_edit else R.string.rich_doc_open_read,
                    ),
                    style = MiuixTheme.textStyles.footnote2.copy(
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    color = style.codeBackground,
                    maxLines = 1,
                )
            }
        }
    }

    if (showEditor) {
        EtaDocumentEditorDialog(
            spec = spec,
            docKey = docKey,
            initialEditedContent = latestContent,
            startInEditMode = openInEditMode,
            onSaveContent = { updated ->
                host?.revisionStore?.saveRevision(docKey, spec.content, updated)
            },
            onDismiss = { showEditor = false },
        )
    }
}

@Composable
private fun Badge(
    text: String,
    style: MarkdownStyle,
    accent: androidx.compose.ui.graphics.Color,
) {
    Text(
        text = text,
        style = MiuixTheme.textStyles.footnote2.copy(
            fontSize = 10.sp,
            fontWeight = FontWeight.Medium,
        ),
        color = accent,
        maxLines = 1,
        modifier = Modifier
            .clip(CircleShape)
            .background(accent.copy(alpha = 0.10f))
            .border(0.5.dp, accent.copy(alpha = 0.22f), CircleShape)
            .padding(horizontal = 7.dp, vertical = 2.dp),
    )
}

/** 预览摘要：按非空行取前 4 行，去掉 Markdown 标题井号，过长由 Text 省略。 */
private fun documentPreview(content: String): String? {
    val lines = content.lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .take(4)
        .map { line -> line.trimStart('#').trim().ifEmpty { line } }
        .toList()
    if (lines.isEmpty()) return null
    return lines.joinToString("\n")
}
