package io.github.mangi.eta.ui.markdown.rich

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.automirrored.rounded.Redo
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.mangi.eta.R
import io.github.mangi.eta.ui.components.chat.shell.FlatCircleIconButton
import io.github.mangi.eta.ui.components.chat.shell.rememberFlatChatPalette
import io.github.mangi.eta.ui.markdown.EditorialLineHeightStyle
import io.github.mangi.eta.ui.markdown.MarkdownTone
import io.github.mangi.eta.ui.markdown.StaticMarkdown
import kotlinx.coroutines.delay
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 写作/文档全屏详情编辑弹窗：
 * - 独立无模糊 Dialog Window，零毛玻璃、零 WebView；
 * - 支持阅读模式（复用 Eta 原生 StaticMarkdown）与编辑模式无缝切换；
 * - 内置撤销/重做历史栈、实时字数统计、恢复原文、复制全文以及发回 AI 继续润色。
 */
@Composable
internal fun EtaDocumentEditorDialog(
    spec: DocumentBlockSpec,
    docKey: String,
    initialEditedContent: String,
    startInEditMode: Boolean,
    onSaveContent: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val palette = rememberFlatChatPalette()
    val host = LocalRichMarkdownHost.current
    var isEditing by remember { mutableStateOf(startInEditMode && spec.editable) }
    val history = remember(docKey) { DocumentEditHistory(initialEditedContent) }
    var currentText by remember(docKey) { mutableStateOf(initialEditedContent) }
    var historyRevision by remember { mutableIntStateOf(0) }
    var copied by remember { mutableStateOf(false) }

    @Suppress("DEPRECATION")
    val clipboard = LocalClipboardManager.current

    LaunchedEffect(copied) {
        if (copied) {
            delay(1_400L)
            copied = false
        }
    }

    val charCount = remember(currentText) { RichInteractionFormatter.countDocumentCharacters(currentText) }
    val isModified = currentText != spec.content
    val canUndo = remember(historyRevision, currentText) { history.canUndo }
    val canRedo = remember(historyRevision, currentText) { history.canRedo }

    val saveAndClose: () -> Unit = {
        onSaveContent(currentText)
        onDismiss()
    }

    Dialog(
        onDismissRequest = saveAndClose,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(palette.pageBackground)
                .windowInsetsPadding(WindowInsets.statusBars)
                .windowInsetsPadding(WindowInsets.navigationBars)
                .imePadding(),
        ) {
            // 顶部极简工具栏
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FlatCircleIconButton(
                    onClick = saveAndClose,
                    size = 38.dp,
                    contentDescription = stringResource(R.string.rich_doc_close),
                    palette = palette,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = null,
                        modifier = Modifier.size(19.dp),
                        tint = palette.textPrimary,
                    )
                }

                Spacer(modifier = Modifier.width(12.dp))

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = spec.title,
                        style = MiuixTheme.textStyles.body1.copy(
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold,
                        ),
                        color = palette.textPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = spec.kind.displayLabel(),
                        style = MiuixTheme.textStyles.footnote2.copy(fontSize = 12.sp),
                        color = palette.textSecondary,
                        maxLines = 1,
                    )
                }

                if (isEditing) {
                    IconButton(
                        onClick = {
                            if (history.canUndo) {
                                currentText = history.undo()
                                historyRevision += 1
                                onSaveContent(currentText)
                            }
                        },
                        enabled = canUndo,
                        minWidth = 34.dp,
                        minHeight = 34.dp,
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.Undo,
                            contentDescription = stringResource(R.string.rich_doc_undo),
                            modifier = Modifier.size(18.dp),
                            tint = if (canUndo) palette.textPrimary else palette.disabledForeground,
                        )
                    }

                    IconButton(
                        onClick = {
                            if (history.canRedo) {
                                currentText = history.redo()
                                historyRevision += 1
                                onSaveContent(currentText)
                            }
                        },
                        enabled = canRedo,
                        minWidth = 34.dp,
                        minHeight = 34.dp,
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.Redo,
                            contentDescription = stringResource(R.string.rich_doc_redo),
                            modifier = Modifier.size(18.dp),
                            tint = if (canRedo) palette.textPrimary else palette.disabledForeground,
                        )
                    }
                }

                if (spec.editable) {
                    IconButton(
                        onClick = { isEditing = !isEditing },
                        minWidth = 34.dp,
                        minHeight = 34.dp,
                    ) {
                        Icon(
                            imageVector = if (isEditing) Icons.AutoMirrored.Rounded.MenuBook else Icons.Rounded.Edit,
                            contentDescription = stringResource(
                                if (isEditing) R.string.rich_doc_mode_read else R.string.rich_doc_mode_edit,
                            ),
                            modifier = Modifier.size(18.dp),
                            tint = MiuixTheme.colorScheme.primary,
                        )
                    }
                }

                IconButton(
                    onClick = {
                        @Suppress("DEPRECATION")
                        clipboard.setText(AnnotatedString(currentText))
                        copied = true
                    },
                    minWidth = 34.dp,
                    minHeight = 34.dp,
                ) {
                    Icon(
                        imageVector = if (copied) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                        contentDescription = stringResource(
                            if (copied) R.string.copy_copied else R.string.copy_code,
                        ),
                        modifier = Modifier.size(17.dp),
                        tint = if (copied) MiuixTheme.colorScheme.primary else palette.textPrimary,
                    )
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(0.5.dp)
                    .background(palette.borderSubtle),
            )

            // 正文区：阅读排版 / 纯净编辑
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                if (isEditing) {
                    BasicTextField(
                        value = currentText,
                        onValueChange = { updated ->
                            currentText = updated
                            history.commit(updated)
                            historyRevision += 1
                            onSaveContent(updated)
                        },
                        textStyle = MiuixTheme.textStyles.body1.copy(
                            fontSize = 15.5.sp,
                            lineHeight = 24.sp,
                            lineHeightStyle = EditorialLineHeightStyle,
                            color = palette.textPrimary,
                        ),
                        cursorBrush = SolidColor(MiuixTheme.colorScheme.primary),
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 20.dp, vertical = 16.dp),
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 20.dp, vertical = 16.dp),
                    ) {
                        SelectionContainer {
                            StaticMarkdown(
                                content = currentText,
                                tone = MarkdownTone.Answer,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(0.5.dp)
                    .background(palette.borderSubtle),
            )

            // 底部统计与 AI 润色操作条
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(palette.surfaceElevated)
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.rich_doc_char_count, charCount),
                        style = MiuixTheme.textStyles.footnote2.copy(
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                        ),
                        color = palette.textPrimary,
                    )
                    if (isModified) {
                        Text(
                            text = stringResource(R.string.rich_doc_edited_badge),
                            style = MiuixTheme.textStyles.footnote2.copy(fontSize = 11.sp),
                            color = MiuixTheme.colorScheme.primary,
                        )
                    }
                }

                if (isModified && spec.editable) {
                    Row(
                        modifier = Modifier
                            .clip(CircleShape)
                            .border(0.5.dp, palette.borderSubtle, CircleShape)
                            .clickable {
                                currentText = spec.content
                                history.commit(spec.content)
                                historyRevision += 1
                                onSaveContent(spec.content)
                            }
                            .padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.RestartAlt,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp),
                            tint = palette.textSecondary,
                        )
                        Text(
                            text = stringResource(R.string.rich_doc_restore_original),
                            style = MiuixTheme.textStyles.footnote2.copy(
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                            ),
                            color = palette.textSecondary,
                        )
                    }
                }

                if (host != null && currentText.isNotBlank()) {
                    Row(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(palette.accentBackground)
                            .clickable {
                                onSaveContent(currentText)
                                val followUp = RichInteractionFormatter.formatDocumentFollowUpPrompt(
                                    title = spec.title,
                                    revisedContent = currentText,
                                )
                                onDismiss()
                                host.onSendPrompt(followUp)
                            }
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.AutoAwesome,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp),
                            tint = palette.accentForeground,
                        )
                        Text(
                            text = stringResource(R.string.rich_doc_send_to_ai),
                            style = MiuixTheme.textStyles.footnote2.copy(
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                            ),
                            color = palette.accentForeground,
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun DocumentBlockKind.displayLabel(): String = when (this) {
    DocumentBlockKind.Article -> stringResource(R.string.rich_doc_kind_article)
    DocumentBlockKind.Email -> stringResource(R.string.rich_doc_kind_email)
    DocumentBlockKind.Outline -> stringResource(R.string.rich_doc_kind_outline)
    DocumentBlockKind.Notes -> stringResource(R.string.rich_doc_kind_notes)
    DocumentBlockKind.CodeDoc -> stringResource(R.string.rich_doc_kind_codedoc)
    DocumentBlockKind.Generic -> stringResource(R.string.rich_doc_kind_generic)
}
