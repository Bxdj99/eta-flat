package io.github.mangi.eta.ui.components.chat

import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.FormatQuote
import androidx.compose.material.icons.rounded.Share
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mangi.eta.R
import io.github.mangi.eta.ui.app.LocalAppearanceSettings
import io.github.mangi.eta.ui.components.LocalSpeechPlayback
import io.github.mangi.eta.ui.components.LocalSpeechPlaybackEnabled
import io.github.mangi.eta.ui.components.StatusError
import io.github.mangi.eta.ui.components.chat.shell.FlatChatPalette
import io.github.mangi.eta.ui.components.chat.shell.rememberFlatChatPalette
import io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop
import io.github.mangi.eta.ui.model.AgentChatMessageUi
import io.github.mangi.eta.ui.model.AgentMessageUi
import io.github.mangi.eta.ui.model.UserMessageUi
import io.github.mangi.eta.ui.state.PluginMessageActionEntry
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.glass.GlassBottomSheet
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Immutable
internal data class MessageActionSheetTarget(
    val message: AgentChatMessageUi,
    val canEdit: Boolean,
    val canRegenerate: Boolean,
    val canBranch: Boolean,
    val canDelete: Boolean,
    val actionsEnabled: Boolean,
)

@Composable
internal fun ChatMessageActionSheet(
    target: MessageActionSheetTarget?,
    pluginActions: List<PluginMessageActionEntry>,
    onDismiss: () -> Unit,
    onQuoteMessage: (messageId: String, role: String, content: String) -> Unit,
    onEditMessage: (String) -> Unit,
    onRegenerateMessage: (String) -> Unit,
    onBranchMessage: (String) -> Unit,
    onDeleteMessage: (String) -> Unit,
    onRunPluginAction: (entry: PluginMessageActionEntry, messageId: String, role: String, content: String) -> Unit,
) {
    val activeTarget = target
    val show = activeTarget != null
    GlassBottomSheet(
        show = show,
        backdrop = currentGlassOverlayBackdrop(),
        progressiveBlur = LocalAppearanceSettings.current.progressiveBlurEnabled,
        title = null,
        onDismissRequest = onDismiss,
    ) { innerPadding ->
        if (activeTarget != null) {
            ChatMessageActionSheetContent(
                target = activeTarget,
                pluginActions = pluginActions,
                contentPadding = innerPadding,
                onDismiss = onDismiss,
                onQuoteMessage = onQuoteMessage,
                onEditMessage = onEditMessage,
                onRegenerateMessage = onRegenerateMessage,
                onBranchMessage = onBranchMessage,
                onDeleteMessage = onDeleteMessage,
                onRunPluginAction = onRunPluginAction,
            )
        }
    }
}

@Composable
private fun ChatMessageActionSheetContent(
    target: MessageActionSheetTarget,
    pluginActions: List<PluginMessageActionEntry>,
    contentPadding: PaddingValues,
    onDismiss: () -> Unit,
    onQuoteMessage: (messageId: String, role: String, content: String) -> Unit,
    onEditMessage: (String) -> Unit,
    onRegenerateMessage: (String) -> Unit,
    onBranchMessage: (String) -> Unit,
    onDeleteMessage: (String) -> Unit,
    onRunPluginAction: (entry: PluginMessageActionEntry, messageId: String, role: String, content: String) -> Unit,
) {
    val context = LocalContext.current
    @Suppress("DEPRECATION")
    val clipboardManager = LocalClipboardManager.current
    val haptic = LocalHapticFeedback.current
    val palette = rememberFlatChatPalette()
    val density = LocalDensity.current
    val maxSheetHeight = with(density) { LocalWindowInfo.current.containerSize.height.toDp() } * 0.78f

    val message = target.message
    val role = if (message is UserMessageUi) "user" else "assistant"
    val rawText = when (message) {
        is UserMessageUi -> extractReadableMessageText(message.content)
        is AgentMessageUi -> message.content
        else -> ""
    }
    val hasText = rawText.isNotBlank()
    val preview = buildQuotedPreview(rawText, maxChars = 160)

    val speechController = LocalSpeechPlayback.current
    val speechEnabled = LocalSpeechPlaybackEnabled.current && speechController != null && hasText
    val speechState = speechController?.state?.collectAsStateWithLifecycle()?.value
    val isSpeakingThis = speechState?.messageId == message.id

    val copiedToast = stringResource(R.string.copy_copied)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = maxSheetHeight)
            .verticalScroll(rememberScrollState())
            .padding(contentPadding)
            .navigationBarsPadding()
            .padding(horizontal = 4.dp)
            .padding(bottom = 22.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (preview.isNotBlank()) {
            Text(
                text = preview,
                style = MiuixTheme.textStyles.body2.copy(fontSize = 13.5.sp, lineHeight = 19.sp),
                color = palette.textSecondary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
            )
        }

        if (hasText || speechEnabled) {
            SheetActionGroup(palette = palette) {
                var needsDivider = false
                if (hasText) {
                    SheetActionRow(
                        icon = ChatActionIcons.Copy,
                        label = stringResource(R.string.ui_copy_4edd1d),
                        palette = palette,
                        onClick = {
                            @Suppress("DEPRECATION")
                            clipboardManager.setText(AnnotatedString(rawText))
                            haptic.performHapticFeedback(HapticFeedbackType.Confirm)
                            Toast.makeText(context, copiedToast, Toast.LENGTH_SHORT).show()
                            onDismiss()
                        },
                    )
                    needsDivider = true
                    SheetGroupDivider(palette)
                    SheetActionRow(
                        icon = Icons.Rounded.FormatQuote,
                        label = stringResource(R.string.chat_action_quote_follow_up),
                        palette = palette,
                        onClick = {
                            onDismiss()
                            onQuoteMessage(message.id, role, rawText)
                        },
                    )
                    SheetGroupDivider(palette)
                    SheetActionRow(
                        icon = Icons.Rounded.Share,
                        label = stringResource(R.string.chat_action_share),
                        palette = palette,
                        onClick = {
                            onDismiss()
                            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_TEXT, rawText)
                            }
                            runCatching {
                                context.startActivity(Intent.createChooser(sendIntent, null))
                            }
                        },
                    )
                }
                if (speechEnabled && speechController != null) {
                    if (needsDivider) SheetGroupDivider(palette)
                    SheetActionRow(
                        icon = if (isSpeakingThis) ChatActionIcons.Stop else ChatActionIcons.Volume,
                        label = stringResource(
                            if (isSpeakingThis) R.string.speech_read_stop else R.string.speech_read_aloud,
                        ),
                        palette = palette,
                        onClick = {
                            if (isSpeakingThis) {
                                speechController.stop()
                            } else {
                                speechController.speak(message.id, rawText)
                            }
                            onDismiss()
                        },
                    )
                }
            }
        }

        val showManageGroup = target.actionsEnabled && (
            target.canEdit || target.canRegenerate || target.canBranch || target.canDelete
        )
        if (showManageGroup) {
            SheetActionGroup(palette = palette) {
                var hasAbove = false
                if (target.canEdit) {
                    SheetActionRow(
                        icon = ChatActionIcons.Edit,
                        label = stringResource(R.string.ui_edit_a7f814),
                        palette = palette,
                        onClick = {
                            onDismiss()
                            onEditMessage(message.id)
                        },
                    )
                    hasAbove = true
                }
                if (target.canRegenerate) {
                    if (hasAbove) SheetGroupDivider(palette)
                    SheetActionRow(
                        icon = ChatActionIcons.Refresh,
                        label = stringResource(R.string.ui_regenerate_2e1905),
                        subtitle = stringResource(R.string.chat_action_regenerate_summary),
                        palette = palette,
                        onClick = {
                            onDismiss()
                            onRegenerateMessage(message.id)
                        },
                    )
                    hasAbove = true
                }
                if (target.canBranch) {
                    if (hasAbove) SheetGroupDivider(palette)
                    SheetActionRow(
                        icon = ChatActionIcons.Branch,
                        label = stringResource(R.string.conversation_branch),
                        subtitle = stringResource(R.string.chat_action_branch_summary),
                        palette = palette,
                        onClick = {
                            onDismiss()
                            onBranchMessage(message.id)
                        },
                    )
                    hasAbove = true
                }
                if (target.canDelete) {
                    if (hasAbove) SheetGroupDivider(palette)
                    SheetActionRow(
                        icon = ChatActionIcons.Trash,
                        label = stringResource(R.string.ui_delete_3755f5),
                        tint = StatusError,
                        palette = palette,
                        onClick = {
                            onDismiss()
                            onDeleteMessage(message.id)
                        },
                    )
                }
            }
        }

        if (pluginActions.isNotEmpty() && hasText) {
            SheetActionGroup(palette = palette) {
                pluginActions.forEachIndexed { idx, entry ->
                    if (idx > 0) SheetGroupDivider(palette)
                    SheetActionRow(
                        icon = Icons.Rounded.Extension,
                        label = entry.title,
                        subtitle = entry.pluginName,
                        palette = palette,
                        onClick = {
                            onDismiss()
                            onRunPluginAction(entry, message.id, role, rawText)
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun SheetActionGroup(
    palette: FlatChatPalette,
    content: @Composable () -> Unit,
) {
    val shape = RoundedCornerShape(20.dp)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(palette.surfaceElevated, shape)
            .border(0.5.dp, palette.borderSubtle, shape),
    ) {
        content()
    }
}

@Composable
private fun SheetGroupDivider(palette: FlatChatPalette) {
    HorizontalDivider(
        thickness = 0.5.dp,
        color = palette.borderSubtle,
        modifier = Modifier.padding(horizontal = 16.dp),
    )
}

@Composable
private fun SheetActionRow(
    icon: ImageVector,
    label: String,
    palette: FlatChatPalette,
    subtitle: String? = null,
    tint: Color? = null,
    onClick: () -> Unit,
) {
    val fg = tint ?: palette.textPrimary
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 18.dp, vertical = if (subtitle != null) 13.dp else 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
            tint = fg,
        )
        Spacer(modifier = Modifier.width(14.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = label,
                style = MiuixTheme.textStyles.body1.copy(
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Normal,
                ),
                color = fg,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MiuixTheme.textStyles.footnote1.copy(fontSize = 12.sp),
                    color = palette.textSecondary,
                )
            }
        }
    }
}
