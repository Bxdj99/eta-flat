package io.github.mangi.eta.ui.markdown.rich

import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.graphics.SurfaceTexture
import android.media.AudioAttributes
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.net.Uri
import android.provider.MediaStore
import android.view.Surface
import android.view.TextureView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.FullscreenExit
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.device.BoundedRootCommandExecutor
import io.github.mangi.eta.agent.device.RootAccess
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.ui.components.chat.ChatImageLoadState
import io.github.mangi.eta.ui.components.chat.ChatNetworkImageLoader
import io.github.mangi.eta.ui.components.chat.rememberChatImageState
import io.github.mangi.eta.ui.markdown.MarkdownStyle
import java.io.File
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** 全局内嵌视频播放互斥协调器：保证同一时刻只有一个视频卡片占用解码器播放。 */
private object ActiveVideoPlaybackCoordinator {
    private val _activeToken = MutableStateFlow<String?>(null)
    val activeToken = _activeToken.asStateFlow()

    fun activate(token: String) {
        _activeToken.value = token
    }

    fun release(token: String) {
        if (_activeToken.value == token) {
            _activeToken.value = null
        }
    }
}

private data class LocalVideoResolution(
    val playableSource: String?,
    val poster: ImageBitmap? = null,
    val durationMs: Int? = null,
    val aspectRatio: Float? = null,
)

/**
 * 聊天内原生视频卡片：
 * - 待机态零播放器开销，仅按需加载封面；本地视频自动三级解析（直读 → MediaStore → Root 安全缓存拷贝）并抽首帧与时长；
 * - 点击播放在卡片内懒创建 `TextureView` + `MediaPlayer`，支持滑出自动暂停保存进度、互斥单播与静音；
 * - 支持一键弹出独立全屏播放窗口（脱离主窗口 `layerBackdrop` 避免模糊采样冲突），关闭时无缝回传最新进度与播放状态；
 * - 本地视频外部打开使用 `FileProvider` + `ACTION_VIEW`（不再触发网址协议拦截器）。
 */
@Composable
internal fun EtaVideoCard(
    spec: VideoCardSpec,
    style: MarkdownStyle,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val loadFailedText = stringResource(R.string.rich_video_load_failed)
    val cardToken = remember(spec) { UUID.randomUUID().toString() }
    val directPlayable = remember(spec.url) { RichBlockParser.isDirectPlayableVideoSource(spec.url) }
    val isLocalSource = remember(spec.url) { isLocalVideoSource(spec.url) }
    val activeToken by ActiveVideoPlaybackCoordinator.activeToken.collectAsStateWithLifecycle()

    var playerActive by remember(spec) { mutableStateOf(false) }
    var isPlaying by remember(spec) { mutableStateOf(false) }
    var isMuted by remember(spec) { mutableStateOf(false) }
    var showFullscreen by remember(spec) { mutableStateOf(false) }
    var savedPositionMs by remember(spec) { mutableIntStateOf(0) }
    var inlineStartPosMs by remember(spec) { mutableIntStateOf(0) }
    var inlineSeekRequest by remember(spec) { mutableStateOf<Pair<Int, Int>?>(null) }
    var inlineSeekNonce by remember(spec) { mutableIntStateOf(0) }
    var inlinePosProvider by remember(spec) { mutableStateOf<(() -> Int)?>(null) }
    var durationMs by remember(spec) { mutableIntStateOf((spec.durationSeconds ?: 0) * 1000) }
    var errorMessage by remember(spec) { mutableStateOf<String?>(null) }
    var retryNonce by remember(spec) { mutableIntStateOf(0) }
    var controlsVisible by remember(spec) { mutableStateOf(true) }
    var interactionNonce by remember(spec) { mutableIntStateOf(0) }

    val localResolution by produceState<LocalVideoResolution?>(
        initialValue = null,
        spec.url,
        directPlayable,
        isLocalSource,
        retryNonce,
    ) {
        if (!directPlayable || !isLocalSource) {
            value = null
            return@produceState
        }
        value = withContext(Dispatchers.IO) {
            val resolved = resolveReadableLocalVideo(context, spec.url)
            if (resolved == null) {
                LocalVideoResolution(playableSource = null)
            } else {
                val meta = probeLocalVideoMetadata(context, resolved)
                LocalVideoResolution(
                    playableSource = resolved,
                    poster = meta?.poster,
                    durationMs = meta?.durationMs,
                    aspectRatio = meta?.aspectRatio,
                )
            }
        }
    }

    val effectiveSource: String? = when {
        !directPlayable -> null
        !isLocalSource -> spec.url
        else -> localResolution?.playableSource
    }

    val aspectRatio = remember(spec.aspectRatio, localResolution) {
        (spec.aspectRatio ?: localResolution?.aspectRatio ?: (16f / 9f)).coerceIn(0.65f, 2.35f)
    }

    val displayDurationMs = durationMs.takeIf { it > 0 } ?: localResolution?.durationMs ?: 0
    val posterState = if (!spec.posterUrl.isNullOrBlank()) {
        rememberChatImageState(
            source = spec.posterUrl,
            maxDimensionPx = 1280,
            referer = spec.referer,
        )
    } else {
        null
    }

    LaunchedEffect(activeToken) {
        if (playerActive && !showFullscreen && activeToken != cardToken) {
            inlinePosProvider?.invoke()?.let { pos ->
                if (pos > 0) savedPositionMs = pos
            }
            isPlaying = false
            playerActive = false
        }
    }

    LaunchedEffect(playerActive, isPlaying, controlsVisible, interactionNonce) {
        if (playerActive && isPlaying && controlsVisible) {
            delay(3_000L)
            controlsVisible = false
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, playerActive) {
        if (!playerActive) return@DisposableEffect onDispose {}
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                inlinePosProvider?.invoke()?.let { pos ->
                    if (pos > 0) savedPositionMs = pos
                }
                isPlaying = false
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    DisposableEffect(cardToken) {
        onDispose {
            ActiveVideoPlaybackCoordinator.release(cardToken)
        }
    }

    val openExternalUrl: () -> Unit = {
        openVideoExternally(
            context = context,
            uriHandler = uriHandler,
            rawUrl = spec.url,
            sourceUrl = spec.sourceUrl,
            resolvedLocalSource = effectiveSource,
        )
    }

    val launchFullscreen: () -> Unit = {
        val livePos = inlinePosProvider?.invoke()?.takeIf { it >= 0 } ?: savedPositionMs
        savedPositionMs = livePos
        isPlaying = false
        ActiveVideoPlaybackCoordinator.release(cardToken)
        showFullscreen = true
    }

    val startInlinePlayback: () -> Unit = {
        if (!directPlayable) {
            openExternalUrl()
        } else if (isLocalSource && localResolution != null && effectiveSource == null) {
            errorMessage = loadFailedText
        } else {
            errorMessage = null
            inlineStartPosMs = savedPositionMs
            ActiveVideoPlaybackCoordinator.activate(cardToken)
            playerActive = true
            isPlaying = true
            controlsVisible = true
            interactionNonce += 1
        }
    }

    val cardShape = RoundedCornerShape(16.dp)
    val cardBg = if (style.isDark) Color(0xFF141519) else Color(0xFF1A1B20)
    val borderColor = if (style.isDark) Color.White.copy(alpha = 0.12f) else Color.Black.copy(alpha = 0.10f)
    val hasFooter = !spec.title.isNullOrBlank() || !spec.subtitle.isNullOrBlank() || !directPlayable

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(cardShape)
            .background(style.codeBackground)
            .border(0.75.dp, borderColor, cardShape),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(aspectRatio)
                .background(cardBg),
        ) {
            if (playerActive && !showFullscreen && directPlayable && errorMessage == null && effectiveSource != null) {
                VideoTextureSurface(
                    source = effectiveSource,
                    referer = spec.referer,
                    isPlaying = isPlaying,
                    isMuted = isMuted,
                    playbackSpeed = 1f,
                    startPositionMs = inlineStartPosMs,
                    seekRequest = inlineSeekRequest,
                    retryNonce = retryNonce,
                    onBindCurrentPositionProvider = { provider -> inlinePosProvider = provider },
                    onPrepared = { durMs, _ ->
                        if (durMs > 0) durationMs = durMs
                    },
                    onPositionUpdate = { posMs -> savedPositionMs = posMs },
                    onCompletion = {
                        isPlaying = false
                        savedPositionMs = 0
                        inlineStartPosMs = 0
                        controlsVisible = true
                    },
                    onError = { msg ->
                        isPlaying = false
                        errorMessage = msg
                        controlsVisible = true
                    },
                    modifier = Modifier.fillMaxSize(),
                )

                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(Unit) {
                            detectTapGestures {
                                controlsVisible = !controlsVisible
                                interactionNonce += 1
                            }
                        },
                )

                androidx.compose.animation.AnimatedVisibility(
                    visible = controlsVisible || !isPlaying,
                    enter = fadeIn(),
                    exit = fadeOut(),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    InlineVideoControlsOverlay(
                        isPlaying = isPlaying,
                        isMuted = isMuted,
                        positionMs = savedPositionMs,
                        durationMs = displayDurationMs,
                        onTogglePlay = {
                            if (!isPlaying) ActiveVideoPlaybackCoordinator.activate(cardToken)
                            isPlaying = !isPlaying
                            interactionNonce += 1
                        },
                        onToggleMute = {
                            isMuted = !isMuted
                            interactionNonce += 1
                        },
                        onSeek = { targetMs ->
                            savedPositionMs = targetMs
                            inlineSeekNonce += 1
                            inlineSeekRequest = inlineSeekNonce to targetMs
                            interactionNonce += 1
                        },
                        onFullscreen = launchFullscreen,
                    )
                }
            } else {
                when {
                    posterState is ChatImageLoadState.Loaded -> {
                        Image(
                            bitmap = posterState.bitmap,
                            contentDescription = spec.title,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                    localResolution?.poster != null -> {
                        Image(
                            bitmap = localResolution!!.poster!!,
                            contentDescription = spec.title,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                    else -> {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(
                                    Brush.linearGradient(
                                        listOf(Color(0xFF1F2330), Color(0xFF12141B)),
                                    ),
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Videocam,
                                contentDescription = null,
                                modifier = Modifier.size(36.dp),
                                tint = Color.White.copy(alpha = 0.22f),
                            )
                        }
                    }
                }

                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                0f to Color.Black.copy(alpha = 0.08f),
                                0.6f to Color.Black.copy(alpha = 0.14f),
                                1f to Color.Black.copy(alpha = 0.42f),
                            ),
                        )
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = startInlinePlayback,
                        ),
                )

                val showError = errorMessage != null || (isLocalSource && localResolution != null && effectiveSource == null)
                if (showError) {
                    Column(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(horizontal = 20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = errorMessage ?: loadFailedText,
                            style = MiuixTheme.textStyles.footnote1,
                            color = Color.White,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            VideoPillAction(
                                icon = Icons.Rounded.Refresh,
                                label = stringResource(R.string.rich_video_retry),
                                onClick = {
                                    errorMessage = null
                                    retryNonce += 1
                                    playerActive = true
                                    isPlaying = true
                                    ActiveVideoPlaybackCoordinator.activate(cardToken)
                                },
                            )
                            VideoPillAction(
                                icon = Icons.AutoMirrored.Rounded.OpenInNew,
                                label = stringResource(R.string.rich_video_open_external),
                                onClick = openExternalUrl,
                            )
                        }
                    }
                } else {
                    Box(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .size(54.dp)
                            .clip(CircleShape)
                            .background(Color.Black.copy(alpha = 0.54f), CircleShape)
                            .border(1.dp, Color.White.copy(alpha = 0.35f), CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = if (directPlayable) {
                                Icons.Rounded.PlayArrow
                            } else {
                                Icons.AutoMirrored.Rounded.OpenInNew
                            },
                            contentDescription = stringResource(
                                if (directPlayable) R.string.rich_video_play else R.string.rich_video_open_external,
                            ),
                            modifier = Modifier.size(if (directPlayable) 30.dp else 22.dp),
                            tint = Color.White,
                        )
                    }

                    Row(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(10.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (displayDurationMs > 0) {
                            Text(
                                text = formatVideoDuration(displayDurationMs),
                                style = MiuixTheme.textStyles.footnote2.copy(
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Medium,
                                ),
                                color = Color.White,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(Color.Black.copy(alpha = 0.56f))
                                    .padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                        if (directPlayable && (!isLocalSource || effectiveSource != null)) {
                            Box(
                                modifier = Modifier
                                    .size(28.dp)
                                    .clip(CircleShape)
                                    .background(Color.Black.copy(alpha = 0.56f))
                                    .clickable(onClick = launchFullscreen),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Fullscreen,
                                    contentDescription = stringResource(R.string.rich_video_fullscreen),
                                    modifier = Modifier.size(18.dp),
                                    tint = Color.White,
                                )
                            }
                        }
                    }
                }
            }
        }

        if (hasFooter) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    if (!spec.title.isNullOrBlank()) {
                        Text(
                            text = spec.title,
                            style = MiuixTheme.textStyles.body2.copy(
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                            ),
                            color = style.strongColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    val secondaryText = spec.subtitle
                        ?: if (!directPlayable) stringResource(R.string.rich_video_web_only_hint) else null
                    if (!secondaryText.isNullOrBlank()) {
                        Text(
                            text = secondaryText,
                            style = MiuixTheme.textStyles.footnote2.copy(fontSize = 11.5.sp),
                            color = style.secondaryColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                Box(
                    modifier = Modifier
                        .size(30.dp)
                        .clip(CircleShape)
                        .clickable(onClick = openExternalUrl),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                        contentDescription = stringResource(R.string.rich_video_open_external),
                        modifier = Modifier.size(17.dp),
                        tint = style.secondaryColor,
                    )
                }
            }
        }
    }

    if (showFullscreen && directPlayable && effectiveSource != null) {
        EtaVideoFullscreenDialog(
            source = effectiveSource,
            spec = spec,
            initialPositionMs = savedPositionMs,
            initialMuted = isMuted,
            initialDurationMs = displayDurationMs,
            onOpenExternal = openExternalUrl,
            onDismiss = { finalPositionMs, finalMuted, finalWasPlaying ->
                savedPositionMs = finalPositionMs
                inlineStartPosMs = finalPositionMs
                isMuted = finalMuted
                playerActive = true
                isPlaying = finalWasPlaying
                controlsVisible = true
                interactionNonce += 1
                if (finalWasPlaying) {
                    ActiveVideoPlaybackCoordinator.activate(cardToken)
                }
                showFullscreen = false
            },
        )
    }
}

@Composable
private fun InlineVideoControlsOverlay(
    isPlaying: Boolean,
    isMuted: Boolean,
    positionMs: Int,
    durationMs: Int,
    onTogglePlay: () -> Unit,
    onToggleMute: () -> Unit,
    onSeek: (Int) -> Unit,
    onFullscreen: () -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    0f to Color.Black.copy(alpha = 0.20f),
                    0.5f to Color.Transparent,
                    1f to Color.Black.copy(alpha = 0.70f),
                ),
            ),
    ) {
        Box(
            modifier = Modifier
                .align(Alignment.Center)
                .size(48.dp)
                .clip(CircleShape)
                .background(Color.Black.copy(alpha = 0.56f), CircleShape)
                .clickable(onClick = onTogglePlay),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                contentDescription = stringResource(
                    if (isPlaying) R.string.rich_video_pause else R.string.rich_video_play,
                ),
                modifier = Modifier.size(28.dp),
                tint = Color.White,
            )
        }

        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            VideoSeekTrack(
                positionMs = positionMs,
                durationMs = durationMs,
                onSeek = onSeek,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "${formatVideoDuration(positionMs)} / ${formatVideoDuration(durationMs)}",
                    style = MiuixTheme.textStyles.footnote2.copy(fontSize = 11.sp),
                    color = Color.White.copy(alpha = 0.90f),
                    modifier = Modifier.weight(1f),
                )
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .clickable(onClick = onToggleMute),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = if (isMuted) {
                            Icons.AutoMirrored.Rounded.VolumeOff
                        } else {
                            Icons.AutoMirrored.Rounded.VolumeUp
                        },
                        contentDescription = stringResource(
                            if (isMuted) R.string.rich_video_unmute else R.string.rich_video_mute,
                        ),
                        modifier = Modifier.size(17.dp),
                        tint = Color.White,
                    )
                }
                Spacer(modifier = Modifier.width(4.dp))
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .clickable(onClick = onFullscreen),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Fullscreen,
                        contentDescription = stringResource(R.string.rich_video_fullscreen),
                        modifier = Modifier.size(18.dp),
                        tint = Color.White,
                    )
                }
            }
        }
    }
}

/**
 * 独立 Window 的全屏沉浸视频播放器：
 * 完全脱离主窗口与 `layerBackdrop` 模糊采样树，关闭瞬间抓取精确毫秒位置回传卡片。
 */
@Composable
private fun EtaVideoFullscreenDialog(
    source: String,
    spec: VideoCardSpec,
    initialPositionMs: Int,
    initialMuted: Boolean,
    initialDurationMs: Int,
    onOpenExternal: () -> Unit,
    onDismiss: (finalPositionMs: Int, finalMuted: Boolean, finalWasPlaying: Boolean) -> Unit,
) {
    var isPlaying by remember { mutableStateOf(true) }
    var isMuted by remember { mutableStateOf(initialMuted) }
    var positionMs by remember { mutableIntStateOf(initialPositionMs) }
    var seekRequest by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    var seekNonce by remember { mutableIntStateOf(0) }
    var livePosProvider by remember { mutableStateOf<(() -> Int)?>(null) }
    var durationMs by remember { mutableIntStateOf(initialDurationMs) }
    var videoAspect by remember { mutableFloatStateOf(spec.aspectRatio ?: (16f / 9f)) }
    var speedIndex by remember { mutableIntStateOf(0) }
    var controlsVisible by remember { mutableStateOf(true) }
    var interactionNonce by remember { mutableIntStateOf(0) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var retryNonce by remember { mutableIntStateOf(0) }
    val speeds = remember { listOf(1.0f, 1.25f, 1.5f, 2.0f) }
    val speed = speeds[speedIndex]

    val dismissWithSync: () -> Unit = {
        val exactPos = livePosProvider?.invoke()?.takeIf { it >= 0 } ?: positionMs
        onDismiss(exactPos, isMuted, isPlaying)
    }

    LaunchedEffect(isPlaying, controlsVisible, interactionNonce) {
        if (isPlaying && controlsVisible) {
            delay(3_500L)
            controlsVisible = false
        }
    }

    Dialog(
        onDismissRequest = dismissWithSync,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
                .pointerInput(Unit) {
                    detectTapGestures {
                        controlsVisible = !controlsVisible
                        interactionNonce += 1
                    }
                },
        ) {
            if (errorMessage == null) {
                VideoTextureSurface(
                    source = source,
                    referer = spec.referer,
                    isPlaying = isPlaying,
                    isMuted = isMuted,
                    playbackSpeed = speed,
                    startPositionMs = initialPositionMs,
                    seekRequest = seekRequest,
                    retryNonce = retryNonce,
                    onBindCurrentPositionProvider = { provider -> livePosProvider = provider },
                    onPrepared = { durMs, ratio ->
                        if (durMs > 0) durationMs = durMs
                        if (ratio != null) videoAspect = ratio
                    },
                    onPositionUpdate = { pos -> positionMs = pos },
                    onCompletion = {
                        isPlaying = false
                        positionMs = 0
                        controlsVisible = true
                    },
                    onError = { msg ->
                        isPlaying = false
                        errorMessage = msg
                        controlsVisible = true
                    },
                    modifier = Modifier
                        .align(Alignment.Center)
                        .fillMaxWidth()
                        .aspectRatio(videoAspect.coerceIn(0.45f, 2.5f)),
                )
            } else {
                Column(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(horizontal = 24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = errorMessage ?: stringResource(R.string.rich_video_load_failed),
                        style = MiuixTheme.textStyles.body2,
                        color = Color.White,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        VideoPillAction(
                            icon = Icons.Rounded.Refresh,
                            label = stringResource(R.string.rich_video_retry),
                            onClick = {
                                errorMessage = null
                                retryNonce += 1
                                isPlaying = true
                            },
                        )
                        VideoPillAction(
                            icon = Icons.AutoMirrored.Rounded.OpenInNew,
                            label = stringResource(R.string.rich_video_open_external),
                            onClick = onOpenExternal,
                        )
                    }
                }
            }

            androidx.compose.animation.AnimatedVisibility(
                visible = controlsVisible || !isPlaying,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier.fillMaxSize(),
            ) {
                Box(modifier = Modifier.fillMaxSize()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .align(Alignment.TopCenter)
                            .background(
                                Brush.verticalGradient(
                                    0f to Color.Black.copy(alpha = 0.72f),
                                    1f to Color.Transparent,
                                ),
                            )
                            .windowInsetsPadding(WindowInsets.statusBars)
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(38.dp)
                                .clip(CircleShape)
                                .background(Color.White.copy(alpha = 0.14f))
                                .clickable(onClick = dismissWithSync),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = stringResource(R.string.action_close),
                                modifier = Modifier.size(20.dp),
                                tint = Color.White,
                            )
                        }
                        Text(
                            text = spec.title?.takeIf { it.isNotBlank() } ?: stringResource(R.string.rich_video_play),
                            style = MiuixTheme.textStyles.body1.copy(fontWeight = FontWeight.SemiBold),
                            color = Color.White,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Box(
                            modifier = Modifier
                                .size(38.dp)
                                .clip(CircleShape)
                                .background(Color.White.copy(alpha = 0.14f))
                                .clickable(onClick = onOpenExternal),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                                contentDescription = stringResource(R.string.rich_video_open_external),
                                modifier = Modifier.size(18.dp),
                                tint = Color.White,
                            )
                        }
                    }

                    if (errorMessage == null) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.Center)
                                .size(64.dp)
                                .clip(CircleShape)
                                .background(Color.Black.copy(alpha = 0.56f), CircleShape)
                                .border(1.dp, Color.White.copy(alpha = 0.3f), CircleShape)
                                .clickable {
                                    isPlaying = !isPlaying
                                    interactionNonce += 1
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                contentDescription = stringResource(
                                    if (isPlaying) R.string.rich_video_pause else R.string.rich_video_play,
                                ),
                                modifier = Modifier.size(34.dp),
                                tint = Color.White,
                            )
                        }
                    }

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .align(Alignment.BottomCenter)
                            .background(
                                Brush.verticalGradient(
                                    0f to Color.Transparent,
                                    1f to Color.Black.copy(alpha = 0.78f),
                                ),
                            )
                            .windowInsetsPadding(WindowInsets.navigationBars)
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        VideoSeekTrack(
                            positionMs = positionMs,
                            durationMs = durationMs,
                            onSeek = { targetMs ->
                                positionMs = targetMs
                                seekNonce += 1
                                seekRequest = seekNonce to targetMs
                                interactionNonce += 1
                            },
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "${formatVideoDuration(positionMs)} / ${formatVideoDuration(durationMs)}",
                                style = MiuixTheme.textStyles.footnote1,
                                color = Color.White.copy(alpha = 0.92f),
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = "${speed}x",
                                style = MiuixTheme.textStyles.footnote1.copy(fontWeight = FontWeight.SemiBold),
                                color = Color.White,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(Color.White.copy(alpha = 0.16f))
                                    .clickable {
                                        speedIndex = (speedIndex + 1) % speeds.size
                                        interactionNonce += 1
                                    }
                                    .padding(horizontal = 10.dp, vertical = 5.dp),
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Box(
                                modifier = Modifier
                                    .size(34.dp)
                                    .clip(CircleShape)
                                    .background(Color.White.copy(alpha = 0.14f))
                                    .clickable {
                                        isMuted = !isMuted
                                        interactionNonce += 1
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = if (isMuted) {
                                        Icons.AutoMirrored.Rounded.VolumeOff
                                    } else {
                                        Icons.AutoMirrored.Rounded.VolumeUp
                                    },
                                    contentDescription = stringResource(
                                        if (isMuted) R.string.rich_video_unmute else R.string.rich_video_mute,
                                    ),
                                    modifier = Modifier.size(18.dp),
                                    tint = Color.White,
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            Box(
                                modifier = Modifier
                                    .size(34.dp)
                                    .clip(CircleShape)
                                    .background(Color.White.copy(alpha = 0.14f))
                                    .clickable(onClick = dismissWithSync),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.FullscreenExit,
                                    contentDescription = stringResource(R.string.action_close),
                                    modifier = Modifier.size(18.dp),
                                    tint = Color.White,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun VideoPillAction(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(Color.White.copy(alpha = 0.18f))
            .border(0.75.dp, Color.White.copy(alpha = 0.30f), RoundedCornerShape(999.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(15.dp),
            tint = Color.White,
        )
        Text(
            text = label,
            style = MiuixTheme.textStyles.footnote1.copy(fontWeight = FontWeight.Medium),
            color = Color.White,
        )
    }
}

@Composable
private fun VideoSeekTrack(
    positionMs: Int,
    durationMs: Int,
    onSeek: (Int) -> Unit,
) {
    var widthPx by remember { mutableIntStateOf(1) }
    val safeDuration = durationMs.coerceAtLeast(1)
    val fraction = (positionMs.toFloat() / safeDuration.toFloat()).coerceIn(0f, 1f)
    val currentDuration by rememberUpdatedState(durationMs)
    val currentOnSeek by rememberUpdatedState(onSeek)

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(22.dp)
            .onSizeChanged { widthPx = it.width.coerceAtLeast(1) }
            .pointerInput(Unit) {
                detectTapGestures { offset ->
                    if (currentDuration > 0) {
                        val ratio = (offset.x / widthPx.toFloat()).coerceIn(0f, 1f)
                        currentOnSeek((ratio * currentDuration).toInt())
                    }
                }
            }
            .pointerInput(Unit) {
                detectHorizontalDragGestures { change, _ ->
                    if (currentDuration > 0) {
                        change.consume()
                        val ratio = (change.position.x / widthPx.toFloat()).coerceIn(0f, 1f)
                        currentOnSeek((ratio * currentDuration).toInt())
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(14.dp),
        ) {
            val trackHeight = 3.dp.toPx()
            val centerY = size.height / 2f
            val topY = centerY - trackHeight / 2f
            drawRoundRect(
                color = Color.White.copy(alpha = 0.28f),
                topLeft = Offset(0f, topY),
                size = Size(size.width, trackHeight),
                cornerRadius = CornerRadius(trackHeight / 2f),
            )
            val fillWidth = size.width * fraction
            if (fillWidth > 0f) {
                drawRoundRect(
                    color = Color.White,
                    topLeft = Offset(0f, topY),
                    size = Size(fillWidth, trackHeight),
                    cornerRadius = CornerRadius(trackHeight / 2f),
                )
            }
            drawCircle(
                color = Color.White,
                radius = 5.dp.toPx(),
                center = Offset(
                    fillWidth.coerceIn(5.dp.toPx(), (size.width - 5.dp.toPx()).coerceAtLeast(5.dp.toPx())),
                    centerY,
                ),
            )
        }
    }
}

/**
 * 原生 [TextureView] + [MediaPlayer] 懒封装：
 * 仅在播放器处于激活态时挂载；分离初始续播位置 [startPositionMs] 与拖动请求 [seekRequest]，
 * 并提供精确进度拉取器，确保全屏与卡片间毫秒级接续零漂移。
 */
@Composable
private fun VideoTextureSurface(
    source: String,
    referer: String?,
    isPlaying: Boolean,
    isMuted: Boolean,
    playbackSpeed: Float,
    startPositionMs: Int,
    seekRequest: Pair<Int, Int>?,
    retryNonce: Int,
    onBindCurrentPositionProvider: ((() -> Int)?) -> Unit,
    onPrepared: (durationMs: Int, videoAspectRatio: Float?) -> Unit,
    onPositionUpdate: (Int) -> Unit,
    onCompletion: () -> Unit,
    onError: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val loadFailedText = stringResource(R.string.rich_video_load_failed)
    var playerRef by remember { mutableStateOf<MediaPlayer?>(null) }
    var surfaceRef by remember { mutableStateOf<Surface?>(null) }
    var isPrepared by remember(source, retryNonce) { mutableStateOf(false) }

    val latestPlaying by rememberUpdatedState(isPlaying)
    val latestMuted by rememberUpdatedState(isMuted)
    val latestSpeed by rememberUpdatedState(playbackSpeed)
    val latestStartPos by rememberUpdatedState(startPositionMs)
    val latestOnBindProvider by rememberUpdatedState(onBindCurrentPositionProvider)
    val latestOnPrepared by rememberUpdatedState(onPrepared)
    val latestOnPosition by rememberUpdatedState(onPositionUpdate)
    val latestOnCompletion by rememberUpdatedState(onCompletion)
    val latestOnError by rememberUpdatedState(onError)

    DisposableEffect(source, retryNonce) {
        val player = MediaPlayer()
        playerRef = player
        isPrepared = false
        latestOnBindProvider {
            runCatching {
                if (isPrepared) player.currentPosition else latestStartPos
            }.getOrDefault(latestStartPos)
        }

        player.setAudioAttributes(
            AudioAttributes.Builder()
                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .build(),
        )
        player.setOnPreparedListener { mp ->
            isPrepared = true
            val volume = if (latestMuted) 0f else 1f
            mp.setVolume(volume, volume)
            val dur = mp.duration.takeIf { it > 0 } ?: 0
            val w = mp.videoWidth
            val h = mp.videoHeight
            val ratio = if (w > 0 && h > 0) w.toFloat() / h.toFloat() else null
            latestOnPrepared(dur, ratio)
            if (latestStartPos > 0) {
                val clamped = if (dur > 100) latestStartPos.coerceIn(0, dur - 100) else latestStartPos
                runCatching {
                    mp.seekTo(clamped.toLong(), MediaPlayer.SEEK_CLOSEST)
                }
            }
            if (latestSpeed != 1f) {
                runCatching {
                    mp.playbackParams = PlaybackParams().setSpeed(latestSpeed)
                }
            }
            if (latestPlaying) {
                runCatching { mp.start() }
            }
        }
        player.setOnCompletionListener {
            latestOnCompletion()
        }
        player.setOnErrorListener { _, _, _ ->
            isPrepared = false
            latestOnError(loadFailedText)
            true
        }

        val sourceSet = runCatching {
            configureMediaPlayerSource(context, player, source, referer)
            true
        }.getOrElse { false }

        if (!sourceSet) {
            latestOnError(loadFailedText)
        } else {
            surfaceRef?.let { s -> runCatching { player.setSurface(s) } }
            runCatching { player.prepareAsync() }.onFailure { latestOnError(loadFailedText) }
        }

        onDispose {
            latestOnBindProvider(null)
            runCatching {
                if (isPrepared) {
                    latestOnPosition(player.currentPosition)
                    if (player.isPlaying) player.pause()
                }
            }
            isPrepared = false
            playerRef = null
            runCatching { player.setSurface(null) }
            runCatching { player.reset() }
            runCatching { player.release() }
        }
    }

    LaunchedEffect(isPlaying, isPrepared) {
        val mp = playerRef ?: return@LaunchedEffect
        if (!isPrepared) return@LaunchedEffect
        runCatching {
            if (isPlaying && !mp.isPlaying) {
                mp.start()
            } else if (!isPlaying && mp.isPlaying) {
                mp.pause()
            }
        }
    }

    LaunchedEffect(isMuted, isPrepared) {
        val mp = playerRef ?: return@LaunchedEffect
        if (!isPrepared) return@LaunchedEffect
        val v = if (isMuted) 0f else 1f
        runCatching { mp.setVolume(v, v) }
    }

    LaunchedEffect(playbackSpeed, isPrepared) {
        val mp = playerRef ?: return@LaunchedEffect
        if (!isPrepared) return@LaunchedEffect
        runCatching {
            val wasPlaying = mp.isPlaying
            mp.playbackParams = PlaybackParams().setSpeed(playbackSpeed)
            if (!wasPlaying && mp.isPlaying) {
                mp.pause()
            }
        }
    }

    LaunchedEffect(seekRequest, isPrepared) {
        val req = seekRequest ?: return@LaunchedEffect
        val mp = playerRef ?: return@LaunchedEffect
        if (!isPrepared) return@LaunchedEffect
        runCatching {
            mp.seekTo(req.second.toLong(), MediaPlayer.SEEK_CLOSEST)
        }
    }

    LaunchedEffect(isPlaying, isPrepared) {
        while (isPlaying && isPrepared) {
            val mp = playerRef ?: break
            runCatching {
                if (mp.isPlaying) {
                    latestOnPosition(mp.currentPosition)
                }
            }
            delay(250L)
        }
    }

    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            TextureView(ctx).apply {
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                        val s = Surface(st)
                        surfaceRef?.release()
                        surfaceRef = s
                        runCatching { playerRef?.setSurface(s) }
                    }

                    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) = Unit

                    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                        runCatching { playerRef?.setSurface(null) }
                        surfaceRef?.release()
                        surfaceRef = null
                        return true
                    }

                    override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
                }
            }
        },
        update = { view ->
            val st = view.surfaceTexture
            if (st != null && surfaceRef == null) {
                val s = Surface(st)
                surfaceRef = s
                runCatching { playerRef?.setSurface(s) }
            }
        },
    )
}

private fun configureMediaPlayerSource(
    context: Context,
    player: MediaPlayer,
    source: String,
    referer: String?,
) {
    val trimmed = source.trim()
    val lower = trimmed.lowercase(Locale.ROOT)
    when {
        trimmed.startsWith("/") -> player.setDataSource(trimmed)
        lower.startsWith("file://") || lower.startsWith("content://") -> {
            player.setDataSource(context, Uri.parse(trimmed))
        }
        else -> {
            val headers = buildMap {
                put("User-Agent", VIDEO_USER_AGENT)
                if (!referer.isNullOrBlank()) put("Referer", referer)
            }
            player.setDataSource(context, Uri.parse(trimmed), headers)
        }
    }
}

private fun isLocalVideoSource(source: String): Boolean {
    val trimmed = source.trim()
    val lower = trimmed.lowercase(Locale.ROOT)
    return trimmed.startsWith("/") || lower.startsWith("file://") || lower.startsWith("content://")
}

private fun cleanLocalPath(raw: String): String {
    val trimmed = raw.trim()
    return if (trimmed.lowercase(Locale.ROOT).startsWith("file://")) {
        Uri.parse(trimmed).path ?: trimmed.removePrefix("file://")
    } else {
        trimmed
    }
}

private fun localPathCandidates(cleanPath: String): List<String> = buildList {
    add(cleanPath)
    if (cleanPath.startsWith("/sdcard/")) {
        add("/storage/emulated/0/" + cleanPath.removePrefix("/sdcard/"))
    } else if (cleanPath.startsWith("/storage/emulated/0/")) {
        add("/sdcard/" + cleanPath.removePrefix("/storage/emulated/0/"))
    }
}

/**
 * 本地视频三级可读解析：
 * 1) `content://` 或可直接读取的文件路径直接放行；
 * 2) 若无直接文件系统读权，从 `MediaStore.Video.Media` 按 `_data` 换取可控 `content://` URI；
 * 3) 若已授权 Root，校验文件大小（<= 128 MB）并安全复制到私有缓存供 `MediaPlayer` / `FileProvider` 读取。
 */
private fun resolveReadableLocalVideo(context: Context, rawSource: String): String? {
    val trimmed = rawSource.trim()
    if (trimmed.isEmpty()) return null
    val lower = trimmed.lowercase(Locale.ROOT)
    if (lower.startsWith("content://")) return trimmed

    val cleanPath = cleanLocalPath(trimmed)
    val candidates = localPathCandidates(cleanPath)

    for (candidate in candidates) {
        val file = File(candidate)
        if (file.isFile && file.canRead() && file.length() > 0L) {
            return file.absolutePath
        }
    }

    findMediaStoreVideoUri(context, candidates)?.let { return it }

    if (RootAccess.isGranted && cleanPath.startsWith("/")) {
        copyViaRootVideoCache(context, cleanPath)?.let { return it }
    }
    return null
}

private fun findMediaStoreVideoUri(context: Context, paths: List<String>): String? = runCatching {
    val projection = arrayOf(MediaStore.Video.Media._ID)
    val selection = "${MediaStore.Video.Media.DATA} = ?"
    for (candidate in paths) {
        context.contentResolver.query(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            projection,
            selection,
            arrayOf(candidate),
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val id = cursor.getLong(0)
                return@runCatching ContentUris.withAppendedId(
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    id,
                ).toString()
            }
        }
    }
    null
}.getOrNull()

private fun copyViaRootVideoCache(context: Context, path: String): String? = runCatching {
    val cacheDir = File(context.cacheDir, "shared_videos").apply { mkdirs() }
    val ext = File(path).extension.takeIf { it.length in 1..6 && it.all(Char::isLetterOrDigit) } ?: "mp4"
    val cachedFile = File(cacheDir, "${ChatNetworkImageLoader.sha256Hex(path)}.$ext")
    if (cachedFile.isFile && cachedFile.length() > 0L) {
        return@runCatching cachedFile.absolutePath
    }
    val quotedPath = "'" + path.replace("'", "'\"'\"'") + "'"
    val quotedOut = "'" + cachedFile.absolutePath.replace("'", "'\"'\"'") + "'"
    val result = BoundedRootCommandExecutor(AndroidAgentLogger).use { exec ->
        exec.execute(
            "test -f $quotedPath && size=$(stat -c %s $quotedPath 2>/dev/null || wc -c < $quotedPath) && " +
                "[ \"\${size:-0}\" -gt 0 ] && [ \"\${size:-0}\" -le $MAX_ROOT_VIDEO_CACHE_BYTES ] && cp $quotedPath $quotedOut && chmod 644 $quotedOut",
            timeoutMillis = 8_000L,
        )
    }
    if (!result.ok || !cachedFile.isFile || cachedFile.length() <= 0L) {
        cachedFile.delete()
        return@runCatching null
    }
    cachedFile.absolutePath
}.getOrNull()

private fun openVideoExternally(
    context: Context,
    uriHandler: UriHandler,
    rawUrl: String,
    sourceUrl: String?,
    resolvedLocalSource: String?,
) {
    val target = sourceUrl?.takeIf { it.isNotBlank() } ?: rawUrl
    if (!isLocalVideoSource(target)) {
        runCatching { uriHandler.openUri(target) }
        return
    }
    val appContext = context.applicationContext
    val resolved = resolvedLocalSource ?: cleanLocalPath(target)
    val contentUri = if (resolved.lowercase(Locale.ROOT).startsWith("content://")) {
        Uri.parse(resolved)
    } else {
        val file = File(resolved)
        if (!file.isFile) return
        runCatching {
            FileProvider.getUriForFile(appContext, "${appContext.packageName}.fileprovider", file)
        }.getOrNull() ?: return
    }
    val intent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(contentUri, "video/*")
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    runCatching {
        appContext.startActivity(intent)
    }.onFailure {
        runCatching {
            context.startActivity(Intent.createChooser(intent, null).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            })
        }
    }
}

private fun probeLocalVideoMetadata(context: Context, source: String): LocalVideoResolution? {
    val retriever = MediaMetadataRetriever()
    return try {
        val trimmed = source.trim()
        when {
            trimmed.startsWith("/") -> {
                val file = File(trimmed)
                if (!file.isFile || !file.canRead()) return null
                retriever.setDataSource(trimmed)
            }
            trimmed.lowercase(Locale.ROOT).startsWith("file://") -> {
                val path = cleanLocalPath(trimmed)
                val file = File(path)
                if (!file.isFile || !file.canRead()) return null
                retriever.setDataSource(path)
            }
            trimmed.lowercase(Locale.ROOT).startsWith("content://") -> {
                retriever.setDataSource(context, Uri.parse(trimmed))
            }
            else -> return null
        }
        val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
            ?.toIntOrNull()?.takeIf { it > 0 }
        val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
            ?.toFloatOrNull()?.takeIf { it > 0f }
        val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
            ?.toFloatOrNull()?.takeIf { it > 0f }
        val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
            ?.toIntOrNull() ?: 0
        val ratio = if (width != null && height != null) {
            if (rotation == 90 || rotation == 270) height / width else width / height
        } else {
            null
        }
        val frame = retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            ?.asImageBitmap()
        LocalVideoResolution(
            playableSource = source,
            poster = frame,
            durationMs = durationMs,
            aspectRatio = ratio,
        )
    } catch (_: Throwable) {
        null
    } finally {
        runCatching { retriever.release() }
    }
}

private fun formatVideoDuration(durationMs: Int): String {
    val totalSeconds = (durationMs / 1000).coerceAtLeast(0)
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    return if (hours > 0) {
        String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.US, "%02d:%02d", minutes, seconds)
    }
}

private const val MAX_ROOT_VIDEO_CACHE_BYTES = 128L * 1024L * 1024L
private const val VIDEO_USER_AGENT = "EtaAndroid/1.0 (Linux; Android)"
