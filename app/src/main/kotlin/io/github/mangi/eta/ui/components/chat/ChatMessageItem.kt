package io.github.mangi.eta.ui.components.chat

import android.content.ContentUris
import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.provider.MediaStore
import android.util.Base64
import android.util.LruCache
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.text.contextmenu.builder.item
import androidx.compose.foundation.text.contextmenu.modifier.appendTextContextMenuComponents
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.rememberSelectionState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Compress
import androidx.compose.material.icons.rounded.Lightbulb
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.device.BoundedRootCommandExecutor
import io.github.mangi.eta.agent.device.RootAccess
import io.github.mangi.eta.agent.imagegen.ImageGenToolCatalog
import io.github.mangi.eta.agent.model.AgentFileReferencePromptCodec
import io.github.mangi.eta.agent.overlay.toolDisplayName
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.ui.app.LocalAppearanceSettings
import io.github.mangi.eta.ui.components.chat.shell.resolveChatMessageCardBorder
import io.github.mangi.eta.ui.components.chat.shell.resolveChatMessageCardSurface
import io.github.mangi.eta.ui.markdown.EditorialLineHeightStyle
import io.github.mangi.eta.ui.markdown.MarkdownTone
import io.github.mangi.eta.ui.markdown.StaticMarkdown
import io.github.mangi.eta.ui.markdown.StreamingMarkdown
import io.github.mangi.eta.ui.markdown.StreamingMarkdownState
import io.github.mangi.eta.ui.markdown.THINKING_LINE_HEIGHT_SP
import io.github.mangi.eta.ui.markdown.rich.LocalMarkdownMessageId
import io.github.mangi.eta.ui.model.AgentChatMessageUi
import io.github.mangi.eta.ui.model.AgentMessageUi
import io.github.mangi.eta.ui.model.RunTraceMessageUi
import io.github.mangi.eta.ui.model.SuggestionChipsMessageUi
import io.github.mangi.eta.ui.model.SystemNoticeCode
import io.github.mangi.eta.ui.model.SystemNoticeMessageUi
import io.github.mangi.eta.ui.model.ThinkingMessageUi
import io.github.mangi.eta.ui.model.ToolActivityMessageUi
import io.github.mangi.eta.ui.model.ToolSummaryMessageUi
import io.github.mangi.eta.ui.model.UserMessageUi
import io.github.mangi.eta.ui.components.SpeechReadAloudButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TooltipBox
import top.yukonga.miuix.kmp.squircle.squircleBorder
import top.yukonga.miuix.kmp.squircle.squircleSurface
import top.yukonga.miuix.kmp.theme.MiuixTheme
import io.github.mangi.eta.ui.components.ChatImagePreviewer
import io.github.mangi.eta.ui.components.LocalChatImagePreviewer
import io.github.mangi.eta.ui.components.color
import io.github.mangi.eta.ui.components.iconForTool
import io.github.mangi.eta.ui.components.label
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue

private val chatImageBitmapCache = object : LruCache<String, ImageBitmap>(48 * 1024 * 1024) {
    override fun sizeOf(key: String, value: ImageBitmap): Int =
        (value.width * value.height * 4).coerceAtLeast(1)
}

internal sealed interface ChatImageLoadState {
    data object Loading : ChatImageLoadState
    data class Loaded(val bitmap: ImageBitmap) : ChatImageLoadState
    data object Failed : ChatImageLoadState
}

@Composable
internal fun rememberDataUrlBitmap(dataUrl: String): ImageBitmap? =
    rememberChatImageBitmap(source = dataUrl, maxDimensionPx = 1600)

/**
 * 统一聊天图片解码器：
 * - `data:image/...;base64,...` 同步命中/写入 LRU 缓存，保持现有用户预览图零首帧闪烁；
 * - 本地原图文件（含 AI 生图 1K~4K 高清图）与网络图片在 IO 线程按 [maxDimensionPx] 采样解码，避免主线程卡顿与 OOM。
 */
@Composable
internal fun rememberChatImageBitmap(
    source: String,
    maxDimensionPx: Int = 1600,
    referer: String? = null,
    fallbackUrl: String? = null,
): ImageBitmap? =
    (rememberChatImageState(
        source = source,
        maxDimensionPx = maxDimensionPx,
        referer = referer,
        fallbackUrl = fallbackUrl,
    ) as? ChatImageLoadState.Loaded)?.bitmap

@Composable
internal fun rememberChatImageState(
    source: String,
    maxDimensionPx: Int = 1600,
    retryNonce: Int = 0,
    referer: String? = null,
    fallbackUrl: String? = null,
): ChatImageLoadState {
    val cacheKey = remember(source, maxDimensionPx, referer, fallbackUrl) {
        "$maxDimensionPx|$source|${referer.orEmpty()}|${fallbackUrl.orEmpty()}"
    }
    val initialState = remember(cacheKey, retryNonce) {
        if (source.isBlank()) {
            ChatImageLoadState.Failed
        } else if (retryNonce == 0) {
            val cached = chatImageBitmapCache.get(cacheKey)
                ?: if (source.startsWith("data:", ignoreCase = true)) {
                    decodeDataUrlBitmap(source)?.also { chatImageBitmapCache.put(cacheKey, it) }
                } else {
                    null
                }
            when {
                cached != null -> ChatImageLoadState.Loaded(cached)
                source.startsWith("data:", ignoreCase = true) -> ChatImageLoadState.Failed
                else -> ChatImageLoadState.Loading
            }
        } else {
            if (source.startsWith("data:", ignoreCase = true)) {
                decodeDataUrlBitmap(source)?.let {
                    chatImageBitmapCache.put(cacheKey, it)
                    ChatImageLoadState.Loaded(it)
                } ?: ChatImageLoadState.Failed
            } else {
                ChatImageLoadState.Loading
            }
        }
    }
    var state by remember(cacheKey, retryNonce) { mutableStateOf(initialState) }
    val appContext = LocalContext.current.applicationContext
    LaunchedEffect(cacheKey, retryNonce) {
        if (state !is ChatImageLoadState.Loading) return@LaunchedEffect
        val decoded = if (ChatNetworkImageLoader.isHttpUrl(source)) {
            ChatNetworkImageLoader.loadBitmap(
                context = appContext,
                url = source,
                maxDimensionPx = maxDimensionPx,
                forceRefresh = retryNonce > 0,
                referer = referer,
                fallbackUrl = fallbackUrl,
            )
        } else {
            withContext(Dispatchers.IO) {
                decodeLocalFileBitmap(appContext, source, maxDimensionPx)
            }
        }
        state = if (decoded != null) {
            chatImageBitmapCache.put(cacheKey, decoded)
            ChatImageLoadState.Loaded(decoded)
        } else {
            ChatImageLoadState.Failed
        }
    }
    return state
}

internal fun decodeDataUrlBitmap(dataUrl: String): ImageBitmap? {
    val base64 = dataUrl.substringAfter("base64,", "")
    if (base64.isBlank()) return null
    return runCatching {
        val bytes = Base64.decode(base64, Base64.NO_WRAP)
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
    }.getOrNull()
}

private fun decodeLocalFileBitmap(
    context: Context,
    source: String,
    maxDimensionPx: Int,
): ImageBitmap? {
    val trimmed = source.trim()
    if (trimmed.isEmpty()) return null
    val limit = maxDimensionPx.coerceAtLeast(256)

    if (trimmed.startsWith("content://", ignoreCase = true)) {
        return decodeContentUriBitmap(context, Uri.parse(trimmed), limit)
    }

    val cleanPath = trimmed.removePrefix("file://").trim()
    val file = File(cleanPath)
    if (file.isFile && file.canRead()) {
        ChatNetworkImageLoader.decodeSampledFile(file, limit)?.let { return it }
    }

    // 若缺少直接文件系统读取权限，尝试通过 MediaStore 按 _data 路径查询并解码
    decodeViaMediaStorePath(context, cleanPath, limit)?.let { return it }

    // 若已授予 Root，将外部可读小图安全复制到 App 私有缓存再解码
    if (RootAccess.isGranted && cleanPath.startsWith("/")) {
        decodeViaRootCachedCopy(context, cleanPath, limit)?.let { return it }
    }
    return null
}

private fun decodeContentUriBitmap(context: Context, uri: Uri, maxDimensionPx: Int): ImageBitmap? =
    runCatching {
        val source = ImageDecoder.createSource(context.contentResolver, uri)
        ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val w = info.size.width
            val h = info.size.height
            if (w > maxDimensionPx || h > maxDimensionPx) {
                val scale = minOf(
                    maxDimensionPx.toFloat() / w.coerceAtLeast(1),
                    maxDimensionPx.toFloat() / h.coerceAtLeast(1),
                )
                decoder.setTargetSize(
                    (w * scale).toInt().coerceAtLeast(1),
                    (h * scale).toInt().coerceAtLeast(1),
                )
            }
        }.asImageBitmap()
    }.getOrNull()

private fun decodeViaMediaStorePath(
    context: Context,
    path: String,
    maxDimensionPx: Int,
): ImageBitmap? = runCatching {
    val projection = arrayOf(MediaStore.Images.Media._ID)
    val selection = "${MediaStore.Images.Media.DATA} = ?"
    context.contentResolver.query(
        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
        projection,
        selection,
        arrayOf(path),
        null,
    )?.use { cursor ->
        if (cursor.moveToFirst()) {
            val id = cursor.getLong(0)
            val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
            return@runCatching decodeContentUriBitmap(context, uri, maxDimensionPx)
        }
    }
    null
}.getOrNull()

private fun decodeViaRootCachedCopy(
    context: Context,
    path: String,
    maxDimensionPx: Int,
): ImageBitmap? = runCatching {
    val cacheDir = File(context.cacheDir, "chat_local_images").apply { mkdirs() }
    val cachedFile = File(cacheDir, ChatNetworkImageLoader.sha256Hex(path))
    if (cachedFile.isFile && cachedFile.length() > 0L) {
        ChatNetworkImageLoader.decodeSampledFile(cachedFile, maxDimensionPx)?.let { return@runCatching it }
        cachedFile.delete()
    }
    val quotedPath = "'" + path.replace("'", "'\"'\"'") + "'"
    val quotedOut = "'" + cachedFile.absolutePath.replace("'", "'\"'\"'") + "'"
    val result = BoundedRootCommandExecutor(AndroidAgentLogger).use { exec ->
        exec.execute(
            "test -f $quotedPath && size=$(stat -c %s $quotedPath 2>/dev/null || wc -c < $quotedPath) && " +
                "[ \"\${size:-0}\" -gt 0 ] && [ \"\${size:-0}\" -le 16777216 ] && cp $quotedPath $quotedOut && chmod 644 $quotedOut",
            timeoutMillis = 4_000L,
        )
    }
    if (!result.ok || !cachedFile.isFile) {
        cachedFile.delete()
        return@runCatching null
    }
    ChatNetworkImageLoader.decodeSampledFile(cachedFile, maxDimensionPx)
}.getOrNull()

/**
 * 等待首个文本片段时的轻量反馈。
 */
@Composable
fun AITypingIndicator(modifier: Modifier = Modifier) {
    val infiniteTransition = rememberInfiniteTransition(label = "dots")
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        repeat(3) { index ->
            val delay = index * 150
            val alpha by infiniteTransition.animateFloat(
                initialValue = 0.3f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(
                    animation = tween(600, delayMillis = delay, easing = FastOutSlowInEasing),
                    repeatMode = RepeatMode.Reverse
                ),
                label = "alpha"
            )
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .graphicsLayer(alpha = alpha)
                    .background(MiuixTheme.colorScheme.onSurfaceVariantSummary, CircleShape)
            )
        }
    }
}

/**
 * 只有正在执行的状态才持有无限动画。历史思考和工具条目保持静态，避免长会话里
 * 每个已完成节点都持续产生帧时钟与状态更新。
 */
@Composable
internal fun rememberActivePulse(
    active: Boolean,
    label: String,
): Float {
    if (!active) return 1f
    val transition = rememberInfiniteTransition(label = label)
    val alpha by transition.animateFloat(
        initialValue = 0.58f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(820, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "${label}_alpha",
    )
    return alpha
}

@Composable
internal fun ChatMessageItem(
    message: AgentChatMessageUi,
    onSuggestionClick: (String) -> Unit,
    onRunTraceClick: () -> Unit,
    onOpenBrowser: () -> Unit,
    showBrowserShortcut: Boolean,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    assistantOverlay: Boolean = false,
    mergeTopWithWorkProcess: Boolean = false,
    retainedStreamingState: StreamingMarkdownState? = null,
    showCopyAction: Boolean = true,
    showMessageActions: Boolean = false,
    showBranchAction: Boolean = false,
    messageActionsEnabled: Boolean = true,
    isEditing: Boolean = false,
    onEditMessage: (String) -> Unit = {},
    onDeleteMessage: (String) -> Unit = {},
    onRegenerateMessage: (String) -> Unit = {},
    onBranchMessage: (String) -> Unit = {},
    onSelectReplyCandidate: (String, Int) -> Unit = { _, _ -> },
    onEditGeneratedImage: ((String) -> Unit)? = null,
    onOpenMessageMenu: ((AgentChatMessageUi) -> Unit)? = null,
    onQuoteSelectedText: ((String, String, String) -> Unit)? = null,
) {
    when (message) {
        is UserMessageUi -> UserMessageBubble(
            message = message,
            assistantOverlay = assistantOverlay,
            isEditing = isEditing,
            onOpenMenu = if (!assistantOverlay && onOpenMessageMenu != null) {
                { onOpenMessageMenu(message) }
            } else {
                null
            },
            onQuoteText = if (!assistantOverlay && onQuoteSelectedText != null) {
                { selected -> onQuoteSelectedText(message.id, "user", selected) }
            } else {
                null
            },
            modifier = modifier,
        )
        is AgentMessageUi -> AgentMessageBlock(
            message = message,
            allowSpeech = true,
            assistantOverlay = assistantOverlay,
            mergeTopWithWorkProcess = mergeTopWithWorkProcess,
            retainedStreamingState = retainedStreamingState,
            showCopyAction = showCopyAction,
            showMessageActions = showMessageActions,
            showBranchAction = showBranchAction,
            onBranch = { onBranchMessage(message.id) },
            messageActionsEnabled = messageActionsEnabled,
            onDelete = { onDeleteMessage(message.id) },
            onRegenerate = { onRegenerateMessage(message.id) },
            onEdit = { onEditMessage(message.id) },
            onSelectCandidate = { onSelectReplyCandidate(message.id, it) },
            onOpenMenu = if (!assistantOverlay && onOpenMessageMenu != null) {
                { onOpenMessageMenu(message) }
            } else {
                null
            },
            onQuoteText = if (!assistantOverlay && onQuoteSelectedText != null) {
                { selected -> onQuoteSelectedText(message.id, "assistant", selected) }
            } else {
                null
            },
            modifier = modifier,
        )
        is SystemNoticeMessageUi -> if (message.code == SystemNoticeCode.ContextCompaction) {
            ContextCompactionMarker(message = message, modifier = modifier)
        } else {
            AgentMessageBlock(
                message = AgentMessageUi(
                    id = message.id,
                    content = buildString {
                        append(
                            stringResource(
                                when (message.code) {
                                    SystemNoticeCode.Stopped -> R.string.system_notice_stopped
                                    SystemNoticeCode.EmptyResult -> R.string.system_notice_empty_result
                                    SystemNoticeCode.ContextCompaction -> R.string.context_compaction
                                    SystemNoticeCode.ModelRetry -> R.string.system_notice_model_retry
                                    SystemNoticeCode.RuntimeFailed -> R.string.system_notice_runtime_failed
                                    SystemNoticeCode.Interrupted -> R.string.system_notice_interrupted
                                },
                            ),
                        )
                        message.detail?.takeIf(String::isNotBlank)?.let { detail ->
                            append("\n\n")
                            append(detail)
                        }
                    },
                    renderMarkdown = false,
                ),
                assistantOverlay = false,
                retainedStreamingState = null,
                showCopyAction = showCopyAction,
                showMessageActions = showMessageActions,
                messageActionsEnabled = messageActionsEnabled,
                onDelete = { onDeleteMessage(message.id) },
                onRegenerate = { onRegenerateMessage(message.id) },
                modifier = modifier,
            )
        }
        is ThinkingMessageUi -> ThinkingRow(
            message = message,
            retainedStreamingState = retainedStreamingState,
            modifier = modifier,
            compact = compact,
        )
        is RunTraceMessageUi -> RunTraceRow(message = message, onClick = onRunTraceClick, modifier = modifier)
        is ToolActivityMessageUi -> if (message.toolName == ImageGenToolCatalog.TOOL_NAME) {
            GeneratedImageMessageCard(
                message = message,
                assistantOverlay = assistantOverlay,
                onEditImage = onEditGeneratedImage,
                modifier = modifier,
            )
        } else {
            ToolActivityInline(
                message = message,
                onOpenBrowser = onOpenBrowser,
                showBrowserShortcut = showBrowserShortcut,
                modifier = modifier,
                compact = compact,
            )
        }
        is ToolSummaryMessageUi -> ToolSummaryInline(message = message, modifier = modifier, compact = compact)
        is SuggestionChipsMessageUi -> SuggestionChipsRow(message = message, onSuggestionClick = onSuggestionClick, modifier = modifier)
    }
}

// ── 用户消息：轻盈美观气泡 ──────────────────────────────────────────────

private object EtaQuoteSelectionMenuKey
private object EtaMoreSelectionMenuKey

@Composable
private fun MessageSelectableText(
    fallbackContent: String,
    onQuoteText: ((String) -> Unit)?,
    onOpenMenu: (() -> Unit)?,
    content: @Composable () -> Unit,
) {
    if (onQuoteText == null && onOpenMenu == null) {
        SelectionContainer { content() }
        return
    }
    val selectionState = rememberSelectionState()
    val quoteLabel = stringResource(R.string.chat_action_quote_follow_up)
    val moreLabel = stringResource(R.string.chat_action_more)
    Box(
        modifier = Modifier.appendTextContextMenuComponents {
            if (onQuoteText != null) {
                item(key = EtaQuoteSelectionMenuKey, label = quoteLabel) {
                    val selected = selectionState.selectedTexts
                        .joinToString("\n") { it.text }
                        .trim()
                        .ifBlank { fallbackContent }
                    close()
                    selectionState.clear()
                    if (selected.isNotBlank()) {
                        onQuoteText(selected)
                    }
                }
            }
            if (onOpenMenu != null) {
                item(key = EtaMoreSelectionMenuKey, label = moreLabel) {
                    close()
                    selectionState.clear()
                    onOpenMenu()
                }
            }
        },
    ) {
        SelectionContainer(state = selectionState) {
            content()
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun UserMessageBubble(
    message: UserMessageUi,
    assistantOverlay: Boolean,
    isEditing: Boolean,
    onOpenMenu: (() -> Unit)?,
    onQuoteText: ((String) -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val haptic = LocalHapticFeedback.current
    val visiblePrompt = remember(message.content) {
        AgentFileReferencePromptCodec.parse(message.content)
    }
    val showTimestamp = !assistantOverlay && LocalAppearanceSettings.current.showMessageTimestamp
    val timestampText = remember(message.createdAt, showTimestamp) {
        if (showTimestamp && message.createdAt > 0L) formatMessageTimestamp(message.createdAt) else ""
    }
    val editedText = stringResource(R.string.ui_edited_c36776)
    val bubbleFooterText = when {
        timestampText.isNotEmpty() && message.isEdited -> "$timestampText · $editedText"
        timestampText.isNotEmpty() -> timestampText
        message.isEdited -> editedText
        else -> ""
    }
    val isDark = MiuixTheme.colorScheme.background.luminance() < 0.5f
    val overlayBubbleColor = if (isDark) Color(0xFF37393D) else Color(0xFFE5E7EA)
    val imagePreviewer = LocalChatImagePreviewer.current
    val hasTextBubble = visiblePrompt.references.isNotEmpty() || visiblePrompt.request.isNotBlank()
    val bubbleContent: @Composable () -> Unit = {
        if (visiblePrompt.references.isNotEmpty()) {
            SentFileReferenceFlow(
                references = visiblePrompt.references,
                modifier = Modifier.padding(
                    bottom = if (visiblePrompt.request.isNotBlank()) 8.dp else 0.dp,
                ),
            )
        }
        if (visiblePrompt.request.isNotBlank()) {
            MessageSelectableText(
                fallbackContent = visiblePrompt.request,
                onQuoteText = if (assistantOverlay) null else onQuoteText,
                onOpenMenu = if (assistantOverlay) null else onOpenMenu,
            ) {
                Text(
                    text = visiblePrompt.request,
                    style = MiuixTheme.textStyles.body1.copy(
                        lineHeight = 23.sp,
                        lineHeightStyle = EditorialLineHeightStyle,
                    ),
                    color = MiuixTheme.colorScheme.onSurface,
                )
            }
        }
        if (bubbleFooterText.isNotEmpty()) {
            Text(
                text = bubbleFooterText,
                style = MiuixTheme.textStyles.footnote2.copy(fontSize = 11.sp),
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.72f),
                modifier = Modifier.padding(top = 4.dp),
            )
        }
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(
                start = if (assistantOverlay) 16.dp else 20.dp,
                end = if (assistantOverlay) 16.dp else 20.dp,
                top = if (assistantOverlay) 4.dp else 16.dp,
                bottom = if (assistantOverlay) 4.dp else 6.dp,
            ),
        horizontalArrangement = Arrangement.End,
    ) {
        val longPressModifier = if (!assistantOverlay && onOpenMenu != null) {
            Modifier.combinedClickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = {},
                onLongClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    onOpenMenu()
                },
            )
        } else {
            Modifier
        }
        Column(
            modifier = longPressModifier,
            horizontalAlignment = Alignment.End,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (message.images.isNotEmpty()) {
                UserMessageImages(
                    messageId = message.id,
                    images = message.images,
                    assistantOverlay = assistantOverlay,
                    highlightBorder = isEditing && !hasTextBubble,
                    highlightColor = MiuixTheme.colorScheme.primary,
                    previewer = imagePreviewer.takeUnless { assistantOverlay },
                )
            }
            if (hasTextBubble) {
                val bubbleShape = if (assistantOverlay) OverlayUserBubbleShape else UserBubbleShape
                val chatBg = LocalAppearanceSettings.current.chatBackground
                val isDarkSurface = MiuixTheme.colorScheme.surface.luminance() < 0.5f
                val bgCardSurface = if (assistantOverlay) null else resolveChatMessageCardSurface(chatBg, isDarkSurface)
                val bgColor = when {
                    assistantOverlay -> overlayBubbleColor
                    bgCardSurface != null -> if (isDarkSurface) Color(0xFF282B33).copy(alpha = bgCardSurface.alpha) else Color(0xFFF0F2F6).copy(alpha = bgCardSurface.alpha)
                    else -> MiuixTheme.colorScheme.surfaceContainerHigh
                }
                Column(
                    modifier = Modifier
                        .widthIn(max = 316.dp)
                        .clip(bubbleShape)
                        .background(
                            color = bgColor,
                            shape = bubbleShape,
                        )
                        .then(
                            if (isEditing) {
                                Modifier.border(
                                    width = 1.dp,
                                    color = MiuixTheme.colorScheme.primary,
                                    shape = bubbleShape,
                                )
                            } else if (bgCardSurface != null) {
                                Modifier.border(
                                    width = 0.5.dp,
                                    color = resolveChatMessageCardBorder(chatBg, isDarkSurface),
                                    shape = bubbleShape,
                                )
                            } else {
                                Modifier
                            },
                        )
                        .padding(
                            horizontal = if (assistantOverlay) 14.dp else 16.dp,
                            vertical = if (assistantOverlay) 9.dp else 10.5.dp,
                        ),
                ) {
                    bubbleContent()
                }
            } else if (bubbleFooterText.isNotEmpty()) {
                Text(
                    text = bubbleFooterText,
                    style = MiuixTheme.textStyles.footnote2.copy(fontSize = 11.sp),
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.72f),
                )
            }
        }
    }
}

/** 单行时左侧呈完整半胶囊弧度，右下角保留利落的 4dp 对话收角。 */
private val UserBubbleShape = RoundedCornerShape(
    topStart = 22.dp,
    topEnd = 22.dp,
    bottomEnd = 4.dp,
    bottomStart = 22.dp,
)

private val OverlayUserBubbleShape = RoundedCornerShape(
    topStart = 14.dp,
    topEnd = 14.dp,
    bottomEnd = 4.dp,
    bottomStart = 14.dp,
)

/**
 * 用户消息的图片附件独立于文字气泡右对齐排布，避免单张缩略图撑在宽文字气泡左上角留出大片空白。
 * 单图按原图比例自适应尺寸，多图采用紧凑圆角图组，点击进入全屏预览。
 */
@Composable
private fun UserMessageImages(
    messageId: String,
    images: List<String>,
    assistantOverlay: Boolean,
    highlightBorder: Boolean,
    highlightColor: Color,
    previewer: ChatImagePreviewer?,
) {
    val outlineColor = MiuixTheme.colorScheme.outline.copy(alpha = 0.55f)
    val borderWidth = if (highlightBorder) 1.dp else 0.5.dp
    val borderColor = if (highlightBorder) highlightColor else outlineColor
    val single = images.size == 1
    val cornerRadius = when {
        assistantOverlay -> 10.dp
        single -> 16.dp
        else -> 14.dp
    }
    // 普通 HashMap 只在点击瞬间或飞行绘制时读取，列表滚动更新坐标不触发任何组合状态写入。
    val itemBounds = remember(messageId) { HashMap<Int, Rect>() }

    if (single) {
        val bitmap = rememberDataUrlBitmap(images[0]) ?: return
        val rawRatio = bitmap.width.toFloat() / bitmap.height.toFloat().coerceAtLeast(1f)
        val ratio = rawRatio.coerceIn(0.54f, 1.85f)
        val maxW = when {
            assistantOverlay -> 152.dp
            ratio > 1.15f -> 204.dp
            else -> 176.dp
        }
        val maxH = if (assistantOverlay) 176.dp else 216.dp
        val (cardW, cardH) = if (maxW / ratio <= maxH) {
            maxW to (maxW / ratio)
        } else {
            (maxH * ratio) to maxH
        }
        UserMessageImageCard(
            bitmap = bitmap,
            width = cardW,
            height = cardH,
            cornerRadius = cornerRadius,
            assistantOverlay = assistantOverlay,
            borderWidth = borderWidth,
            borderColor = borderColor,
            isHiddenInViewer = { previewer?.isPresenting(messageId, 0) == true },
            onBoundsChanged = { itemBounds[0] = it },
            onClick = previewer?.let { viewer ->
                {
                    viewer.open(
                        images = images,
                        initialIndex = 0,
                        groupKey = messageId,
                        sourceBoundsProvider = { itemBounds[it] },
                        sourceCornerRadius = cornerRadius,
                    )
                }
            },
        )
        return
    }

    val twoUp = images.size == 2
    val cardW = when {
        assistantOverlay && twoUp -> 94.dp
        assistantOverlay -> 80.dp
        twoUp -> 118.dp
        else -> 98.dp
    }
    val cardH = when {
        assistantOverlay && twoUp -> 118.dp
        assistantOverlay -> 100.dp
        twoUp -> 148.dp
        else -> 124.dp
    }
    val rowModifier = if (images.size > 2) {
        Modifier
            .widthIn(max = if (assistantOverlay) 248.dp else 316.dp)
            .horizontalScroll(rememberScrollState())
    } else {
        Modifier
    }
    Row(
        modifier = rowModifier,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        images.forEachIndexed { index, dataUrl ->
            val bitmap = rememberDataUrlBitmap(dataUrl) ?: return@forEachIndexed
            UserMessageImageCard(
                bitmap = bitmap,
                width = cardW,
                height = cardH,
                cornerRadius = cornerRadius,
                assistantOverlay = assistantOverlay,
                borderWidth = borderWidth,
                borderColor = borderColor,
                isHiddenInViewer = { previewer?.isPresenting(messageId, index) == true },
                onBoundsChanged = { itemBounds[index] = it },
                onClick = previewer?.let { viewer ->
                    {
                        viewer.open(
                            images = images,
                            initialIndex = index,
                            groupKey = messageId,
                            sourceBoundsProvider = { itemBounds[it] },
                            sourceCornerRadius = cornerRadius,
                        )
                    }
                },
            )
        }
    }
}

@Composable
private fun UserMessageImageCard(
    bitmap: ImageBitmap,
    width: Dp,
    height: Dp,
    cornerRadius: Dp,
    assistantOverlay: Boolean,
    borderWidth: Dp,
    borderColor: Color,
    isHiddenInViewer: () -> Boolean,
    onBoundsChanged: (Rect) -> Unit,
    onClick: (() -> Unit)?,
) {
    val clickModifier = if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier
    Box(
        modifier = Modifier
            .size(width = width, height = height)
            .onGloballyPositioned { coords ->
                if (coords.isAttached) onBoundsChanged(coords.boundsInWindow())
            }
            .graphicsLayer {
                alpha = if (isHiddenInViewer()) 0f else 1f
            }
            .then(
                if (assistantOverlay) {
                    val shape = RoundedCornerShape(cornerRadius)
                    Modifier
                        .clip(shape)
                        .background(MiuixTheme.colorScheme.surfaceContainer, shape)
                        .border(borderWidth, borderColor, shape)
                } else {
                    Modifier.squircleSurface(
                        color = MiuixTheme.colorScheme.surfaceContainer,
                        cornerRadius = cornerRadius,
                    )
                },
            )
            .then(clickModifier),
    ) {
        Image(
            bitmap = bitmap,
            contentDescription = stringResource(
                if (onClick != null) R.string.chat_view_image else R.string.chat_image_attachment,
            ),
            contentScale = ContentScale.Crop,
            modifier = Modifier.matchParentSize(),
        )
        if (!assistantOverlay) {
            // squircleBorder 在 onDrawBehind 中绘制，置于前景层才能叠在位图之上收边。
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .squircleBorder(width = borderWidth, color = borderColor, cornerRadius = cornerRadius),
            )
        }
    }
}

// ── 上下文压缩：时间线中的轻量胶囊标记 ─────────────────────────────────

/**
 * 压缩不是一轮对话结果，而是上下文维护事件；用居中胶囊标记与助手正文区分，
 * 进行中通过图标脉冲反馈，结束后保留压缩前后的 token 信息。
 */
@Composable
private fun ContextCompactionMarker(
    message: SystemNoticeMessageUi,
    modifier: Modifier = Modifier,
) {
    val pulseAlpha = rememberActivePulse(active = message.running, label = "compaction_pulse")
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(percent = 50))
                .background(MiuixTheme.colorScheme.surface)
                .border(
                    0.5.dp,
                    MiuixTheme.colorScheme.outline.copy(alpha = 0.5f),
                    RoundedCornerShape(percent = 50),
                )
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Rounded.Compress,
                contentDescription = null,
                modifier = Modifier
                    .size(12.dp)
                    .graphicsLayer(alpha = if (message.running) pulseAlpha else 1f),
                tint = if (message.running) {
                    MiuixTheme.colorScheme.primary
                } else {
                    MiuixTheme.colorScheme.onSurfaceVariantSummary
                },
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = message.detail?.takeIf(String::isNotBlank)
                    ?: stringResource(R.string.context_compaction),
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

// ── Agent 结果 ───────────────────────────────────────────────────────

@Composable
private fun AgentMessageBlock(
    message: AgentMessageUi,
    allowSpeech: Boolean = false,
    assistantOverlay: Boolean = false,
    mergeTopWithWorkProcess: Boolean = false,
    retainedStreamingState: StreamingMarkdownState?,
    showCopyAction: Boolean,
    showMessageActions: Boolean,
    showBranchAction: Boolean = false,
    onBranch: () -> Unit = {},
    messageActionsEnabled: Boolean,
    onDelete: () -> Unit,
    onRegenerate: () -> Unit,
    onEdit: () -> Unit = {},
    onSelectCandidate: (Int) -> Unit = {},
    onOpenMenu: (() -> Unit)? = null,
    onQuoteText: ((String) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    @Suppress("DEPRECATION")
    val clipboardManager = LocalClipboardManager.current
    val haptic = LocalHapticFeedback.current
    var copied by remember(message.id) { mutableStateOf(false) }
    val keepStreamingMarkdown = remember(message.id) { message.isStreaming }
    DisposableEffect(retainedStreamingState) {
        retainedStreamingState?.attachContent()
        onDispose { retainedStreamingState?.detachContent() }
    }
    var streamingRevealComplete by remember(message.id) {
        mutableStateOf(!keepStreamingMarkdown)
    }
    // 渲染会话由列表层按 message.id 持有，item 滚出视口被销毁后滑回时复用同一
    // 会话；没有外部持有者时（如嵌套条目）退回组合内 remember，行为与之前一致。
    val streamingState = if (keepStreamingMarkdown) {
        retainedStreamingState ?: remember(message.id) { StreamingMarkdownState() }
    } else {
        null
    }
    val completedDocument = (streamingState ?: retainedStreamingState)
        ?.snapshot?.completedDocumentFor(message.content)
    val revealComplete = streamingRevealComplete && !message.isStreaming &&
        (streamingState == null || completedDocument != null)
    LaunchedEffect(retainedStreamingState, revealComplete, message.content) {
        retainedStreamingState?.revealedContent = message.content.takeIf { revealComplete }
    }
    LaunchedEffect(copied) {
        if (copied) {
            kotlinx.coroutines.delay(1_400)
            copied = false
        }
    }

    val appearance = LocalAppearanceSettings.current
    val showTimestamp = !assistantOverlay && appearance.showMessageTimestamp
    val timestampText = remember(message.createdAt, showTimestamp, message.isStreaming) {
        if (showTimestamp && !message.isStreaming && message.createdAt > 0L) {
            formatMessageTimestamp(message.createdAt)
        } else {
            ""
        }
    }
    val chatBg = appearance.chatBackground
    val isDark = MiuixTheme.colorScheme.surface.luminance() < 0.5f
    val cardSurface = if (assistantOverlay) null else resolveChatMessageCardSurface(chatBg, isDark)
    val cardBorder = if (assistantOverlay) Color.Transparent else resolveChatMessageCardBorder(chatBg, isDark)
    val borderPath = remember { androidx.compose.ui.graphics.Path() }
    val blockModifier = when {
        cardSurface != null && mergeTopWithWorkProcess -> {
            val bottomJoinedShape = RoundedCornerShape(
                topStart = 0.dp,
                topEnd = 0.dp,
                bottomStart = 18.dp,
                bottomEnd = 18.dp,
            )
            modifier
                .fillMaxWidth()
                .padding(start = 14.dp, end = 14.dp, top = 0.dp, bottom = 4.dp)
                .clip(bottomJoinedShape)
                .background(cardSurface, bottomJoinedShape)
                .drawBehind {
                    val r = 18.dp.toPx()
                    val stroke = 0.5.dp.toPx()
                    if (cardBorder.alpha > 0f) {
                        borderPath.rewind()
                        borderPath.apply {
                            moveTo(0f, 0f)
                            lineTo(0f, size.height - r)
                            quadraticTo(0f, size.height, r, size.height)
                            lineTo(size.width - r, size.height)
                            quadraticTo(size.width, size.height, size.width, size.height - r)
                            lineTo(size.width, 0f)
                        }
                        drawPath(
                            borderPath,
                            color = cardBorder,
                            style = androidx.compose.ui.graphics.drawscope.Stroke(width = stroke),
                        )
                    }
                }
                .padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 14.dp)
        }
        cardSurface != null -> {
            val cardShape = RoundedCornerShape(18.dp)
            modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 4.dp)
                .clip(cardShape)
                .background(cardSurface, cardShape)
                .border(0.5.dp, cardBorder, cardShape)
                .padding(horizontal = 16.dp, vertical = 14.dp)
        }
        else -> {
            modifier
                .fillMaxWidth()
                .padding(
                    start = if (assistantOverlay) 16.dp else 20.dp,
                    end = if (assistantOverlay) 16.dp else 20.dp,
                    top = 4.dp,
                    bottom = 6.dp,
                )
        }
    }

    Column(
        modifier = blockModifier,
    ) {
        when {
            message.content.isBlank() && message.isStreaming -> {
                AITypingIndicator(
                    modifier = Modifier.padding(top = 4.dp)
                )
            }
            streamingState != null && !revealComplete -> {
                CompositionLocalProvider(LocalMarkdownMessageId provides message.id) {
                    StreamingMarkdown(
                        state = streamingState,
                        content = message.content,
                        isStreaming = message.isStreaming,
                        tone = MarkdownTone.Answer,
                        onRevealCompleteChange = { streamingRevealComplete = it },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            message.renderMarkdown -> {
                CompositionLocalProvider(LocalMarkdownMessageId provides message.id) {
                    MessageSelectableText(
                        fallbackContent = message.content,
                        onQuoteText = if (assistantOverlay || message.isStreaming) null else onQuoteText,
                        onOpenMenu = if (assistantOverlay || message.isStreaming) null else onOpenMenu,
                    ) {
                        StaticMarkdown(
                            content = message.content,
                            tone = MarkdownTone.Answer,
                            parsed = completedDocument,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
            message.content.isNotBlank() -> {
                MessageSelectableText(
                    fallbackContent = message.content,
                    onQuoteText = if (assistantOverlay || message.isStreaming) null else onQuoteText,
                    onOpenMenu = if (assistantOverlay || message.isStreaming) null else onOpenMenu,
                ) {
                    Text(
                        text = message.content,
                        style = MiuixTheme.textStyles.body1.copy(
                            lineHeight = 25.sp,
                            lineHeightStyle = EditorialLineHeightStyle,
                        ),
                        color = MiuixTheme.colorScheme.onSurface,
                    )
                }
            }
        }

        AnimatedVisibility(
            visible = !message.isStreaming &&
                message.sources.isNotEmpty() &&
                revealComplete,
            enter = fadeIn(tween(160)) + expandVertically(tween(160), expandFrom = Alignment.Top),
            exit = fadeOut(tween(120)) + shrinkVertically(tween(120), shrinkTowards = Alignment.Top),
        ) {
            MessageSourcesPill(
                messageId = message.id,
                sources = message.sources,
                modifier = Modifier.padding(top = 12.dp, bottom = 2.dp),
            )
        }

        // 回答显现完成后才出现操作行；淡入展开避免贴底滚动时整页突然跳动一行高度。
        AnimatedVisibility(
            visible = showCopyAction &&
                !message.isStreaming &&
                message.content.isNotBlank() &&
                revealComplete,
            enter = fadeIn(tween(160)) + expandVertically(tween(160), expandFrom = Alignment.Top),
            exit = fadeOut(tween(120)) + shrinkVertically(tween(120), shrinkTowards = Alignment.Top),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    // 抵消首个按钮的内部水平留白，使图标与上方正文及工作过程图标共用左侧中心线。
                    .offset(x = -AnswerActionCenterOffset)
                    .padding(top = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                AnswerActionButton(
                    icon = if (copied) ChatActionIcons.Check else ChatActionIcons.Copy,
                    contentDescription = stringResource(
                        if (copied) R.string.copy_copied else R.string.copy_answer,
                    ),
                    onClick = {
                        @Suppress("DEPRECATION")
                        clipboardManager.setText(AnnotatedString(message.content))
                        haptic.performHapticFeedback(HapticFeedbackType.Confirm)
                        copied = true
                    },
                    tint = if (copied) MiuixTheme.colorScheme.primary else null,
                )
                if (allowSpeech) SpeechReadAloudButton(message.id, message.content)
                if (showMessageActions) {
                    if (message.characterEditable) {
                        TooltipBox(
                            text = stringResource(R.string.chat_edit_character_reply),
                            enabled = messageActionsEnabled,
                        ) {
                            AnswerActionButton(
                                icon = ChatActionIcons.Edit,
                                contentDescription = stringResource(R.string.chat_edit_character_reply),
                                onClick = onEdit,
                                enabled = messageActionsEnabled,
                            )
                        }
                    }
                    TooltipBox(text = stringResource(R.string.ui_regenerate_2e1905), enabled = messageActionsEnabled) {
                        AnswerActionButton(
                            icon = ChatActionIcons.Refresh,
                            contentDescription = stringResource(R.string.ui_regenerate_reply_84a7d9),
                            onClick = onRegenerate,
                            enabled = messageActionsEnabled,
                        )
                    }
                    TooltipBox(text = stringResource(R.string.ui_delete_3755f5), enabled = messageActionsEnabled) {
                        AnswerActionButton(
                            icon = ChatActionIcons.Trash,
                            contentDescription = stringResource(R.string.ui_delete_this_conversation_3f351b),
                            onClick = onDelete,
                            enabled = messageActionsEnabled,
                        )
                    }
                    if (showBranchAction) {
                        TooltipBox(text = stringResource(R.string.conversation_branch)) {
                            AnswerActionButton(
                                icon = ChatActionIcons.Branch,
                                contentDescription = stringResource(R.string.conversation_branch),
                                onClick = onBranch,
                                enabled = messageActionsEnabled,
                            )
                        }
                    }
                    if (!assistantOverlay && message.usage != null && message.usage.hasPerformanceStats) {
                        TurnStatsPill(
                            usage = message.usage,
                            modifier = Modifier.padding(start = 4.dp),
                        )
                    }
                }
                if (!assistantOverlay && onOpenMenu != null) {
                    AnswerActionButton(
                        icon = Icons.Rounded.MoreHoriz,
                        contentDescription = stringResource(R.string.chat_action_more),
                        onClick = onOpenMenu,
                    )
                }
                if (timestampText.isNotEmpty()) {
                    Text(
                        text = timestampText,
                        style = MiuixTheme.textStyles.footnote2.copy(fontSize = 11.sp),
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.65f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(start = 4.dp),
                    )
                }
                if (showMessageActions && message.characterEditable && message.candidateCount > 1) {
                    Spacer(Modifier.weight(1f))
                    CandidateSwitcher(
                        selected = message.selectedCandidate,
                        count = message.candidateCount,
                        enabled = messageActionsEnabled,
                        onSelect = onSelectCandidate,
                    )
                }
            }
        }
        if (timestampText.isNotEmpty() && !(showCopyAction && !message.isStreaming && message.content.isNotBlank() && revealComplete)) {
            Text(
                text = timestampText,
                style = MiuixTheme.textStyles.footnote2.copy(fontSize = 11.sp),
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.65f),
                modifier = Modifier.padding(top = 4.dp),
            )
        }
    }
}

/** 思考卡片与运行记录等全宽描边卡片共用的圆角与描边强度，相邻时轮廓一致。 */
private val ChatCardCorner = 12.dp
private const val ChatCardOutlineAlpha = 0.5f

/** 回答操作按钮的紧凑触控尺寸（28.dp 盒 + 16.dp 图标）；行整体左移 6.dp 对齐正文左边缘。 */
internal val AnswerActionSize = 28.dp
private val AnswerActionCenterOffset = 6.dp

/** 回答下方的轻量操作：图标显式着色，因此禁用态需要自己换成禁用色，否则看起来仍可点。 */
@Composable
internal fun AnswerActionButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    tint: Color? = null,
) {
    val interactionSource = remember { MutableInteractionSource() }
    Box(
        modifier = Modifier
            .size(AnswerActionSize)
            .clip(RoundedCornerShape(8.dp))
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            modifier = Modifier.size(16.dp),
            tint = when {
                !enabled -> MiuixTheme.colorScheme.disabledOnSurface
                tint != null -> tint
                else -> MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.72f)
            },
        )
    }
}

@Composable
private fun CandidateSwitcher(
    selected: Int,
    count: Int,
    enabled: Boolean,
    onSelect: (Int) -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .clip(RoundedCornerShape(percent = 50))
            .background(MiuixTheme.colorScheme.surfaceContainerHigh)
            .padding(horizontal = 2.dp),
    ) {
        AnswerActionButton(
            icon = Icons.Rounded.ChevronLeft,
            contentDescription = stringResource(R.string.chat_previous_candidate),
            onClick = { onSelect(selected - 1) },
            enabled = enabled && selected > 0,
            tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
        Text(
            text = "${selected + 1}/$count",
            style = MiuixTheme.textStyles.footnote1,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(min = 28.dp),
        )
        AnswerActionButton(
            icon = Icons.Rounded.ChevronRight,
            contentDescription = stringResource(R.string.chat_next_candidate),
            onClick = { onSelect(selected + 1) },
            enabled = enabled && selected < count - 1,
            tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
    }
}

// ── 思考过程 ─────────────────────────────────────────────────────────

@Composable
internal fun ThinkingRow(
    message: ThinkingMessageUi,
    retainedStreamingState: StreamingMarkdownState?,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    DisposableEffect(retainedStreamingState) {
        retainedStreamingState?.attachContent()
        onDispose { retainedStreamingState?.detachContent() }
    }
    // null 表示跟随思考生命周期；用户点过之后只认手动选择。
    var manualExpanded by rememberSaveable(message.id) { mutableStateOf<Boolean?>(null) }
    val onExpandItem = LocalOnChatItemExpand.current
    val streamingState = retainedStreamingState ?: if (message.isStreaming) {
        remember(message.id) { StreamingMarkdownState() }
    } else {
        null
    }
    val completedDocument = streamingState?.snapshot?.completedDocumentFor(message.content)
    // 展开态必须在组合期同步推导：若经 LaunchedEffect 晚一帧收起，思考结束的那一帧尾部窗口
    // 已解除而正文仍展开，会以全文高度闪现一帧，再从该高度执行收起动画。
    val expanded = manualExpanded ?: message.isStreaming
    // 自动模式下高度上限覆盖到收起动画结束，退出过程不会先撑开再收拢。
    val tailWindow = manualExpanded == null

    val pulseAlpha = rememberActivePulse(
        active = message.isStreaming,
        label = "thinking_pulse",
    )

    // compact 模式渲染在工作过程时间线内，节点徽章已承担图标，这里只保留文字与展开控制。
    val containerModifier = if (compact) {
        modifier.fillMaxWidth()
    } else {
        modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 4.dp)
            .squircleSurface(
                color = MiuixTheme.colorScheme.surface,
                cornerRadius = ChatCardCorner,
            )
            .squircleBorder(
                width = 0.5.dp,
                color = MiuixTheme.colorScheme.outline.copy(alpha = ChatCardOutlineAlpha),
                cornerRadius = ChatCardCorner,
            )
    }

    Column(modifier = containerModifier) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .clickable {
                    // 尾部窗口下点击视为要看全文，保持展开并放开高度限制。
                    val expanding = (tailWindow && expanded) || !expanded
                    if (expanding) onExpandItem()
                    manualExpanded = expanding
                }
                .then(
                    if (compact) {
                        Modifier.heightIn(min = WorkRowHeight)
                    } else {
                        Modifier.padding(horizontal = 12.dp, vertical = 12.dp)
                    },
                ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (!compact) {
                Icon(
                    imageVector = Icons.Rounded.Lightbulb,
                    contentDescription = null,
                    modifier = Modifier
                        .size(15.dp)
                        .graphicsLayer(alpha = if (message.isStreaming) pulseAlpha else 1f),
                    tint = if (message.isStreaming) {
                        MiuixTheme.colorScheme.primary
                    } else {
                        MiuixTheme.colorScheme.onSurfaceVariantSummary
                    },
                )
                Spacer(modifier = Modifier.width(8.dp))
            }
            ShimmerText(
                active = message.isStreaming,
                text = if (message.isStreaming) {
                    stringResource(R.string.reasoning_in_progress)
                } else {
                    message.elapsedSeconds?.takeIf { it > 0 }?.let { seconds ->
                        pluralStringResource(
                            R.plurals.reasoning_completed_seconds,
                            seconds,
                            seconds,
                        )
                    } ?: stringResource(R.string.reasoning_completed)
                },
                style = MiuixTheme.textStyles.body2.copy(fontSize = 13.5.sp),
                color = if (message.isStreaming) {
                    MiuixTheme.colorScheme.onSurface
                } else {
                    val dark = MiuixTheme.colorScheme.surface.luminance() < 0.5f
                    MiuixTheme.colorScheme.onSurface.copy(alpha = if (dark) 0.56f else 0.52f)
                },
                modifier = Modifier.weight(1f, fill = !compact),
            )
            ExpandChevron(
                expanded = expanded,
                contentDescription = stringResource(
                    if (expanded) R.string.reasoning_collapse else R.string.reasoning_expand,
                ),
                modifier = Modifier.padding(start = 4.dp, end = if (compact) 4.dp else 0.dp),
            )
        }

        AnimatedVisibility(
            visible = expanded && message.content.isNotBlank(),
            enter = ExpandDownEnter,
            exit = CollapseUpExit,
        ) {
            Column {
                if (!compact) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp)
                            .height(0.5.dp)
                            .background(MiuixTheme.colorScheme.outline.copy(alpha = 0.45f)),
                    )
                }
                val contentModifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        start = if (compact) 0.dp else 12.dp,
                        end = if (compact) 4.dp else 12.dp,
                        top = if (compact) 3.dp else 8.dp,
                        bottom = if (compact) 10.dp else 12.dp,
                    )
                if (streamingState != null && (message.isStreaming || completedDocument == null)) {
                    ThinkingTailWindow(
                        enabled = tailWindow,
                        modifier = contentModifier,
                    ) {
                        StreamingMarkdown(
                            state = streamingState,
                            content = message.content,
                            isStreaming = message.isStreaming,
                            tone = MarkdownTone.Thinking,
                        )
                    }
                } else {
                    StaticMarkdown(
                        content = message.content,
                        tone = MarkdownTone.Thinking,
                        parsed = completedDocument,
                        modifier = contentModifier,
                    )
                }
            }
        }
    }
}

/**
 * 进行中的思考只露出最近几行：内容按底部对齐超出部分向上裁掉，顶部渐隐提示还有更早内容。
 * 高度封顶后增量不再推高工作过程卡片，列表也不必随每次思考快照重新跟底。
 */
@Composable
private fun ThinkingTailWindow(
    enabled: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    if (!enabled) {
        Box(modifier) { content() }
        return
    }
    val maxHeight = with(LocalDensity.current) {
        (THINKING_TAIL_WINDOW_LINES * THINKING_LINE_HEIGHT_SP).sp.toDp()
    }
    Box(
        modifier = modifier
            .heightIn(max = maxHeight)
            .clipToBounds()
            // 离屏合成只覆盖这块有界区域，用于让渐隐遮罩作用在文字 alpha 上。
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .drawWithContent {
                drawContent()
                if (size.height >= maxHeight.toPx() - 1f) {
                    drawRect(
                        brush = Brush.verticalGradient(
                            0f to Color.Transparent,
                            0.35f to Color.Black,
                        ),
                        blendMode = BlendMode.DstIn,
                    )
                }
            },
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .wrapContentHeight(align = Alignment.Bottom, unbounded = true),
        ) {
            content()
        }
    }
}

private const val THINKING_TAIL_WINDOW_LINES = 4

// ── Run trace：轻量入口行 ─────────────────────────────────────────────

@Composable
private fun RunTraceRow(
    message: RunTraceMessageUi,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 4.dp)
            .squircleSurface(color = MiuixTheme.colorScheme.surface, cornerRadius = ChatCardCorner)
            .squircleBorder(
                width = 0.5.dp,
                color = MiuixTheme.colorScheme.outline.copy(alpha = ChatCardOutlineAlpha),
                cornerRadius = ChatCardCorner,
            )
            .clickable(onClick = onClick)
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = Icons.Rounded.Check,
            contentDescription = null,
            modifier = Modifier.size(15.dp),
            tint = MiuixTheme.colorScheme.primary,
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = stringResource(R.string.ui_available_capacity_743337),
            style = MiuixTheme.textStyles.body2,
            color = MiuixTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
        Icon(
            imageVector = Icons.Rounded.ChevronRight,
            contentDescription = null,
            modifier = Modifier.size(14.dp),
            tint = MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.7f),
        )
    }
}

// ── 工具摘要 ──────────────────────────────────────────────────────────

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ToolSummaryInline(
    message: ToolSummaryMessageUi,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    FlowRow(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = if (compact) 10.dp else 20.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        message.tools.forEach { tool ->
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(MiuixTheme.colorScheme.surface)
                    .border(
                        0.5.dp,
                        MiuixTheme.colorScheme.outline.copy(alpha = 0.5f),
                        RoundedCornerShape(10.dp),
                    )
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = iconForTool(tool),
                    contentDescription = null,
                    modifier = Modifier.size(12.dp),
                    tint = MiuixTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = toolDisplayName(tool),
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                )
            }
        }
    }
}

// ── 建议语 ────────────────────────────────────────────────────────────

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SuggestionChipsRow(
    message: SuggestionChipsMessageUi,
    onSuggestionClick: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    FlowRow(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        message.prompts.forEach { prompt ->
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(MiuixTheme.colorScheme.surface)
                    .border(
                        0.5.dp,
                        MiuixTheme.colorScheme.outline.copy(alpha = 0.55f),
                        RoundedCornerShape(10.dp),
                    )
                    .clickable { onSuggestionClick(prompt) }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Rounded.AutoAwesome,
                    contentDescription = null,
                    modifier = Modifier.size(12.dp),
                    tint = MiuixTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = prompt,
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurface,
                )
            }
        }
    }
}
