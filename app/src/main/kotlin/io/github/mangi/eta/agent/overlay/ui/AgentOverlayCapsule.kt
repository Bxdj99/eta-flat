package io.github.mangi.eta.agent.overlay.ui

import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.ViewConfiguration
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.overlay.AgentOverlayPhase
import io.github.mangi.eta.agent.overlay.AgentOverlayState
import io.github.mangi.eta.agent.overlay.OverlayDockEdge
import io.github.mangi.eta.agent.overlay.localizedText
import io.github.mangi.eta.agent.virtualdisplay.VirtualDisplaySnapshot
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import kotlin.math.hypot

/**
 * 顶部状态胶囊：收起时只显示一句当前步骤（后台虚拟屏激活时右侧镶嵌 18×32.dp 实时微缩镜），
 * 点击展开补充、暂停、停止及画廊装裱式虚拟屏交互视窗。
 * 位置固定在状态栏下方居中，不随 Agent 的点击位置移动，避免和目标控件重叠。
 * 状态文字只在语义变化时以上滑淡入切换，流式正文不进入胶囊。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun AgentOverlayCapsule(
    state: AgentOverlayState,
    expanded: Boolean,
    yielded: Boolean,
    onToggleExpanded: () -> Unit,
    onCollapsedSettled: () -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onStop: () -> Unit,
    onSupplementModeChange: (Boolean) -> Unit,
    onSupplement: (String) -> Unit,
    virtualDisplay: VirtualDisplaySnapshot = VirtualDisplaySnapshot.Inactive,
    onTakeOverVirtualDisplay: () -> Unit = {},
    onResumeVirtualDisplay: () -> Unit = {},
    onFullscreenVirtualDisplay: () -> Unit = {},
    onTapVirtualCanvas: (Float, Float, Boolean) -> Unit = { _, _, _ -> },
    onSwipeVirtualCanvas: (Float, Float, Float, Float, Int) -> Unit = { _, _, _, _, _ -> },
    dockEdge: OverlayDockEdge = OverlayDockEdge.NONE,
    expandUpward: Boolean = false,
    onDragStart: () -> Unit = {},
    onDragTotal: (Float, Float) -> Unit = { _, _ -> },
    onDragEnd: () -> Unit = {},
    onUndock: () -> Unit = {},
    onResetPosition: () -> Unit = {},
) {
    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { visible = true }
    var supplementMode by remember { mutableStateOf(false) }
    val supplementText = remember { TextFieldState() }
    val scope = rememberCoroutineScope()
    val keyboard = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current

    fun setSupplementMode(enabled: Boolean) {
        onSupplementModeChange(enabled)
        supplementMode = enabled
        if (!enabled) supplementText.clearText()
    }

    // 收起键盘后再切换窗口焦点，避免输入法在窗口失焦瞬间闪退或残留。
    fun leaveSupplementMode(then: () -> Unit = {}) {
        focusManager.clearFocus(force = true)
        keyboard?.hide()
        scope.launch {
            delay(80)
            setSupplementMode(false)
            then()
        }
    }

    LaunchedEffect(expanded) {
        if (!expanded && supplementMode) leaveSupplementMode()
    }

    // 为 Agent 手势让路：使用平滑减速曲线，不用弹簧回弹。
    val clearance by animateFloatAsState(
        targetValue = if (yielded) 1f else 0f,
        animationSpec = if (yielded) {
            tween(durationMillis = 180, easing = FastOutLinearInEasing)
        } else {
            tween(durationMillis = 240, easing = SmoothOutEasing)
        },
        label = "capsule_clearance",
    )
    val accent by animateColorAsState(overlayPhaseAccent(state.phase), tween(240), label = "capsule_accent")
    val statusText = state.status.localizedText()
    val expandDescription = stringResource(R.string.overlay_capsule_toggle, statusText)
    // 展开进度只驱动绘制层的透明度与位移，不参与测量；控制区用 AnimatedVisibility 只在两端各测一次。
    val expansion by animateFloatAsState(
        targetValue = if (expanded) 1f else 0f,
        animationSpec = tween(durationMillis = 260, easing = SmoothOutEasing),
        label = "capsule_expansion",
        finishedListener = { value -> if (value == 0f) onCollapsedSettled() },
    )

    val targetCapsuleWidth by animateDpAsState(
        targetValue = when {
            virtualDisplay.active && expanded -> StageCapsuleWidth
            virtualDisplay.active -> MicroLensCapsuleWidth
            else -> DefaultCapsuleWidth
        },
        animationSpec = tween(durationMillis = 260, easing = SmoothOutEasing),
        label = "capsule_width",
    )
    val targetCapsuleCorner by animateDpAsState(
        targetValue = if (virtualDisplay.active && expanded) StageOuterCorner else CapsuleCorner,
        animationSpec = tween(durationMillis = 260, easing = SmoothOutEasing),
        label = "capsule_corner",
    )

    AnimatedVisibility(
        visible = visible && !virtualDisplay.materializingToMain,
        enter = slideInVertically(tween(durationMillis = 260, easing = SmoothOutEasing)) { -it } +
            fadeIn(tween(180)),
        exit = slideOutVertically(tween(durationMillis = 200, easing = FastOutSlowInEasing)) { -it } +
            fadeOut(tween(140)),
    ) {
        val surfaceStyle = rememberAgentOverlaySurfaceStyle()
        if (dockEdge != OverlayDockEdge.NONE && !expanded) {
            val dockShape = if (dockEdge == OverlayDockEdge.LEFT) {
                RoundedCornerShape(topEnd = 14.dp, bottomEnd = 14.dp)
            } else {
                RoundedCornerShape(topStart = 14.dp, bottomStart = 14.dp)
            }
            val align = if (dockEdge == OverlayDockEdge.LEFT) Alignment.CenterStart else Alignment.CenterEnd
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = align) {
                Column(
                    modifier = Modifier
                        .size(width = 28.dp, height = 66.dp)
                        .graphicsLayer {
                            val shrink = 1f - 0.08f * clearance
                            scaleX = shrink
                            scaleY = shrink
                            alpha = 1f - clearance
                        }
                        .shadow(
                            elevation = surfaceStyle.capsuleShadowElevation,
                            shape = dockShape,
                            ambientColor = surfaceStyle.capsuleShadowColor,
                            spotColor = surfaceStyle.capsuleShadowColor,
                        )
                        .clip(dockShape)
                        .background(surfaceStyle.capsuleFill, dockShape)
                        .border(surfaceStyle.capsuleBorderWidth, surfaceStyle.capsuleBorderBrush, dockShape)
                        .capsuleRawTouchHandler(
                            enabled = true,
                            onTap = onUndock,
                            onLongPress = onResetPosition,
                            onDragStart = onDragStart,
                            onDragTotal = onDragTotal,
                            onDragEnd = onDragEnd,
                        )
                        .semantics { contentDescription = expandDescription },
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    PhaseIndicator(phase = state.phase, accent = accent)
                    Spacer(Modifier.height(6.dp))
                    Icon(
                        imageVector = if (dockEdge == OverlayDockEdge.LEFT) {
                            Icons.AutoMirrored.Rounded.KeyboardArrowRight
                        } else {
                            Icons.AutoMirrored.Rounded.KeyboardArrowLeft
                        },
                        contentDescription = null,
                        modifier = Modifier.size(14.dp),
                        tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
            }
            return@AnimatedVisibility
        }

        val capsuleShape = RoundedCornerShape(targetCapsuleCorner)
        val anchorBottom = expandUpward && expanded
        Box(
            modifier = Modifier.fillMaxWidth(),
            contentAlignment = if (anchorBottom) Alignment.BottomCenter else Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier
                    .padding(horizontal = 12.dp, vertical = 6.dp)
                    .width(targetCapsuleWidth)
                    .graphicsLayer {
                        val shrink = 1f - 0.08f * clearance
                        scaleX = shrink
                        scaleY = shrink
                        translationY = (if (anchorBottom) 12.dp.toPx() else -12.dp.toPx()) * clearance
                        alpha = 1f - clearance
                        transformOrigin = TransformOrigin(0.5f, if (anchorBottom) 1f else 0f)
                    }
                    .shadow(
                        elevation = surfaceStyle.capsuleShadowElevation,
                        shape = capsuleShape,
                        ambientColor = surfaceStyle.capsuleShadowColor,
                        spotColor = surfaceStyle.capsuleShadowColor,
                    )
                    .clip(capsuleShape)
                    .background(surfaceStyle.capsuleFill, capsuleShape)
                    .then(
                        surfaceStyle.capsuleSheenBrush?.let {
                            Modifier.background(it, capsuleShape)
                        } ?: Modifier,
                    )
                    .border(surfaceStyle.capsuleBorderWidth, surfaceStyle.capsuleBorderBrush, capsuleShape),
            ) {
                val headerRow: @Composable () -> Unit = {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .capsuleRawTouchHandler(
                                enabled = !supplementMode,
                                onTap = onToggleExpanded,
                                onLongPress = onResetPosition,
                                onDragStart = onDragStart,
                                onDragTotal = onDragTotal,
                                onDragEnd = onDragEnd,
                            )
                            .semantics { contentDescription = expandDescription }
                            .padding(
                                start = 13.dp,
                                end = if (virtualDisplay.active && !expanded) 10.dp else 16.dp,
                                top = 9.5.dp,
                                bottom = 9.5.dp,
                            ),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        PhaseIndicator(phase = state.phase, accent = accent)
                        Spacer(Modifier.width(9.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            AnimatedContent(
                                targetState = statusText,
                                transitionSpec = {
                                    (slideInVertically(tween(220)) { it / 2 } + fadeIn(tween(220))) togetherWith
                                        (slideOutVertically(tween(180)) { -it / 2 } + fadeOut(tween(160))) using
                                        SizeTransform(clip = true) { _, _ -> snap() }
                                },
                                label = "capsule_status",
                            ) { text ->
                                Text(
                                    text = text,
                                    color = MiuixTheme.colorScheme.onSurface,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            ThoughtLine(thought = state.thought.takeIf { state.phase == AgentOverlayPhase.RUNNING }.orEmpty())
                        }
                        AnimatedVisibility(
                            visible = virtualDisplay.active && !expanded,
                            enter = fadeIn(tween(180)),
                            exit = fadeOut(tween(120)),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Spacer(Modifier.width(8.dp))
                                VirtualDisplayMicroLens(
                                    snapshot = virtualDisplay,
                                    accent = accent,
                                )
                            }
                        }
                    }
                }

                val expandedSection: @Composable () -> Unit = {
                    AnimatedVisibility(
                        visible = expanded,
                        enter = expandVertically(
                            tween(durationMillis = 260, easing = SmoothOutEasing),
                            expandFrom = if (anchorBottom) Alignment.Bottom else Alignment.Top,
                            clip = true,
                        ) + fadeIn(tween(180, delayMillis = 40)),
                        exit = shrinkVertically(
                            tween(durationMillis = 220, easing = SmoothOutEasing),
                            shrinkTowards = if (anchorBottom) Alignment.Bottom else Alignment.Top,
                            clip = true,
                        ) + fadeOut(tween(110)),
                    ) {
                        Column(
                            modifier = Modifier
                                .padding(
                                    start = 12.dp,
                                    end = 12.dp,
                                    top = if (anchorBottom) 12.dp else 0.dp,
                                    bottom = if (anchorBottom) 4.dp else 12.dp,
                                )
                                .graphicsLayer {
                                    translationY = (1f - expansion) * (if (anchorBottom) 6.dp.toPx() else -6.dp.toPx())
                                },
                        ) {
                            if (virtualDisplay.active && !supplementMode) {
                                VirtualDisplayStageSection(
                                    snapshot = virtualDisplay,
                                    accent = accent,
                                    isPaused = state.phase == AgentOverlayPhase.PAUSED,
                                    onTakeOver = onTakeOverVirtualDisplay,
                                    onResumeAuto = onResumeVirtualDisplay,
                                    onFullscreen = onFullscreenVirtualDisplay,
                                    onTapCanvas = onTapVirtualCanvas,
                                    onSwipeCanvas = onSwipeVirtualCanvas,
                                )
                                Spacer(Modifier.height(10.dp))
                            }
                            if (supplementMode) {
                                OverlaySupplementInput(
                                    state = supplementText,
                                    onCancel = { leaveSupplementMode() },
                                    onSend = {
                                        val text = supplementText.text.toString().trim()
                                        if (text.isNotBlank()) leaveSupplementMode { onSupplement(text) }
                                    },
                                )
                            } else {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
                                ) {
                                    CapsuleAction(
                                        icon = Icons.Rounded.Edit,
                                        label = stringResource(R.string.overlay_supplement),
                                        tint = MiuixTheme.colorScheme.onSurface,
                                        surfaceStyle = surfaceStyle,
                                        onClick = { setSupplementMode(true) },
                                    )
                                    if (state.phase == AgentOverlayPhase.RUNNING) {
                                        CapsuleAction(
                                            icon = Icons.Rounded.Pause,
                                            label = stringResource(R.string.overlay_pause),
                                            tint = MiuixTheme.colorScheme.onSurface,
                                            surfaceStyle = surfaceStyle,
                                            onClick = onPause,
                                        )
                                    } else if (state.phase == AgentOverlayPhase.PAUSED) {
                                        CapsuleAction(
                                            icon = Icons.Rounded.PlayArrow,
                                            label = stringResource(R.string.overlay_resume),
                                            tint = MiuixTheme.colorScheme.primary,
                                            surfaceStyle = surfaceStyle,
                                            onClick = onResume,
                                        )
                                    }
                                    CapsuleAction(
                                        icon = Icons.Rounded.Stop,
                                        label = stringResource(R.string.action_stop),
                                        tint = MiuixTheme.colorScheme.error,
                                        surfaceStyle = surfaceStyle,
                                        onClick = onStop,
                                    )
                                }
                            }
                        }
                    }
                }

                if (anchorBottom) {
                    expandedSection()
                    headerRow()
                } else {
                    headerRow()
                    expandedSection()
                }
            }
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
private fun Modifier.capsuleRawTouchHandler(
    enabled: Boolean,
    onTap: () -> Unit,
    onLongPress: () -> Unit,
    onDragStart: () -> Unit,
    onDragTotal: (Float, Float) -> Unit,
    onDragEnd: () -> Unit,
): Modifier = composed {
    if (!enabled) return@composed this
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val touchSlop = remember(context) { ViewConfiguration.get(context).scaledTouchSlop.toFloat() }
    val longPressTimeoutMs = remember { ViewConfiguration.getLongPressTimeout().toLong() }
    val handler = remember { Handler(Looper.getMainLooper()) }

    val latestTap by rememberUpdatedState(onTap)
    val latestLongPress by rememberUpdatedState(onLongPress)
    val latestDragStart by rememberUpdatedState(onDragStart)
    val latestDragTotal by rememberUpdatedState(onDragTotal)
    val latestDragEnd by rememberUpdatedState(onDragEnd)

    val touchState = remember { CapsuleRawTouchState() }
    val longPressRunnable = remember {
        Runnable {
            if (touchState.active && !touchState.dragging && !touchState.longPressTriggered) {
                touchState.longPressTriggered = true
                touchState.active = false
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                latestLongPress()
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose { handler.removeCallbacks(longPressRunnable) }
    }

    this.pointerInteropFilter { event ->
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                handler.removeCallbacks(longPressRunnable)
                touchState.active = true
                touchState.dragging = false
                touchState.longPressTriggered = false
                touchState.downRawX = event.rawX
                touchState.downRawY = event.rawY
                handler.postDelayed(longPressRunnable, longPressTimeoutMs)
                true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!touchState.active || touchState.longPressTriggered) return@pointerInteropFilter true
                val totalDx = event.rawX - touchState.downRawX
                val totalDy = event.rawY - touchState.downRawY
                if (!touchState.dragging && hypot(totalDx.toDouble(), totalDy.toDouble()) > touchSlop) {
                    handler.removeCallbacks(longPressRunnable)
                    touchState.dragging = true
                    latestDragStart()
                }
                if (touchState.dragging) {
                    latestDragTotal(totalDx, totalDy)
                }
                true
            }
            MotionEvent.ACTION_UP -> {
                handler.removeCallbacks(longPressRunnable)
                val wasDragging = touchState.dragging
                val wasActive = touchState.active
                val didLongPress = touchState.longPressTriggered
                touchState.reset()
                if (!didLongPress && wasActive) {
                    if (wasDragging) {
                        latestDragEnd()
                    } else {
                        latestTap()
                    }
                }
                true
            }
            MotionEvent.ACTION_CANCEL -> {
                handler.removeCallbacks(longPressRunnable)
                val wasDragging = touchState.dragging
                touchState.reset()
                if (wasDragging) {
                    latestDragEnd()
                }
                true
            }
            else -> false
        }
    }
}

private class CapsuleRawTouchState {
    var active = false
    var dragging = false
    var longPressTriggered = false
    var downRawX = 0f
    var downRawY = 0f

    fun reset() {
        active = false
        dragging = false
        longPressTriggered = false
        downRawX = 0f
        downRawY = 0f
    }
}

/** 运行中是旋转的弧形光点，暂停为静止空心环，结束为实心点；只在运行时持有帧动画。 */
@Composable
private fun PhaseIndicator(phase: AgentOverlayPhase, accent: Color) {
    val size = 14.dp
    if (phase != AgentOverlayPhase.RUNNING) {
        Box(
            modifier = Modifier
                .size(size)
                .drawBehind {
                    val radius = this.size.minDimension / 2f
                    if (phase == AgentOverlayPhase.PAUSED) {
                        drawCircle(accent, radius * 0.78f, style = androidx.compose.ui.graphics.drawscope.Stroke(radius * 0.32f))
                    } else {
                        drawCircle(accent, radius * 0.6f)
                    }
                },
        )
        return
    }
    val transition = rememberInfiniteTransition(label = "capsule_indicator")
    val rotation by transition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(1100, easing = androidx.compose.animation.core.LinearEasing)),
        label = "capsule_indicator_rotation",
    )
    val breathe by transition.animateFloat(
        initialValue = 0.55f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(900), RepeatMode.Reverse),
        label = "capsule_indicator_breathe",
    )
    Box(
        modifier = Modifier
            .size(size)
            .graphicsLayer { rotationZ = rotation }
            .drawBehind {
                val radius = this.size.minDimension / 2f
                val center = Offset(radius, radius)
                drawCircle(accent.copy(alpha = 0.18f), radius)
                drawArc(
                    brush = Brush.sweepGradient(listOf(Color.Transparent, accent), center),
                    startAngle = 0f,
                    sweepAngle = 300f,
                    useCenter = false,
                    style = androidx.compose.ui.graphics.drawscope.Stroke(radius * 0.34f, cap = androidx.compose.ui.graphics.StrokeCap.Round),
                )
                drawCircle(accent.copy(alpha = breathe), radius * 0.26f, center)
            },
    )
}

/**
 * 思考尾句：单行、从左侧裁掉旧内容，让最新的字始终可见。
 * 流式增量只改文字，不做逐字动画；行的出现与消失用高度不变的淡入淡出，避免胶囊上下跳动。
 */
@Composable
private fun ThoughtLine(thought: String) {
    val shown = thought.isNotBlank()
    val alpha by animateFloatAsState(if (shown) 1f else 0f, tween(220), label = "thought_alpha")
    var lastThought by remember { mutableStateOf("") }
    if (shown) lastThought = thought
    Text(
        text = lastThought,
        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        fontSize = 11.sp,
        lineHeight = 14.sp,
        maxLines = 1,
        // 起始端省略：保留尾部最新的推理，像滚动字幕一样向前推进。
        overflow = TextOverflow.StartEllipsis,
        modifier = Modifier
            .padding(top = 1.dp)
            .graphicsLayer { this.alpha = alpha },
    )
}

@Composable
private fun CapsuleAction(
    icon: ImageVector,
    label: String,
    tint: Color,
    surfaceStyle: AgentOverlaySurfaceStyle,
    onClick: () -> Unit,
) {
    val actionShape = RoundedCornerShape(17.dp)
    Box(
        modifier = Modifier
            .size(width = 40.dp, height = 34.dp)
            .clip(actionShape)
            .background(surfaceStyle.controlFill, actionShape)
            .border(0.6.dp, surfaceStyle.controlBorderColor, actionShape)
            .clickable(
                role = Role.Button,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(imageVector = icon, contentDescription = label, modifier = Modifier.size(17.dp), tint = tint)
    }
}

private val CapsuleCorner = 22.dp
private val StageOuterCorner = 28.dp
private val SmoothOutEasing = CubicBezierEasing(0.2f, 0f, 0f, 1f)
