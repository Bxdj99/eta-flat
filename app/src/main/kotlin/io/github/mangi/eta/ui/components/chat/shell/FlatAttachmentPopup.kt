package io.github.mangi.eta.ui.components.chat.shell

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import io.github.mangi.eta.ui.components.TopLayer
import kotlin.math.roundToInt
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * `+` 附件菜单的一项。
 *
 * [icon] 与 [label] 都由调用方给出，菜单本身不认识任何具体动作 ——
 * 这样附件来源（相册、拍照、文件、剪贴板…）增删都不需要改这个文件。
 */
internal data class FlatAttachmentMenuItem(
    val icon: ImageVector,
    val label: String,
    val onClick: () -> Unit,
)

/**
 * ChatGPT 手机端的 `+` 号弹出菜单。
 *
 * 定位策略：用 `Popup(alignment = BottomStart)` 锚定在触发按钮的布局位置上，
 * 再朝上抬高约一个按钮高度（44dp），让菜单**底边**落在 `+` 上方而不是盖住它。
 * 菜单本身不持有显隐状态，[visible] 完全由调用方控制，便于和输入栏焦点联动。
 */
@Composable
internal fun FlatAttachmentPopup(
    visible: Boolean,
    items: List<FlatAttachmentMenuItem>,
    onDismiss: () -> Unit,
    headerContent: (@Composable (FlatChatPalette) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    if (!visible || (items.isEmpty() && headerContent == null)) return

    val palette = rememberFlatChatPalette()
    val density = LocalDensity.current
    val liftUp = with(density) { (-44).dp.roundToPx() }
    val shape = RoundedCornerShape(24.dp)

    Popup(
        alignment = Alignment.BottomStart,
        offset = IntOffset(0, liftUp),
        onDismissRequest = onDismiss,
        properties = PopupProperties(focusable = true),
    ) {
        Column(
            modifier = modifier
                .padding(horizontal = 4.dp)
                .widthIn(min = 240.dp, max = 284.dp)
                .shadow(
                    elevation = 10.dp,
                    shape = shape,
                    ambientColor = palette.shadowColor,
                    spotColor = palette.shadowColor,
                )
                .clip(shape)
                .background(palette.surfaceElevated, shape)
                .border(0.5.dp, palette.borderSubtle, shape)
                .padding(vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(1.dp),
        ) {
            if (headerContent != null) {
                headerContent(palette)
                if (items.isNotEmpty()) {
                    FlatAttachmentPopupDivider(palette = palette)
                }
            }
            items.forEach { item ->
                AttachmentRow(
                    item = item,
                    palette = palette,
                    onDismiss = onDismiss,
                )
            }
        }
    }
}

@Composable
private fun AttachmentRow(
    item: FlatAttachmentMenuItem,
    palette: FlatChatPalette,
    onDismiss: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 50.dp)
            .clip(RoundedCornerShape(14.dp))
            .clickable {
                // 先收起再执行，避免动作触发导航后菜单还挂在旧锚点上。
                onDismiss()
                item.onClick()
            }
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(38.dp)
                .clip(CircleShape)
                .background(palette.surfaceMuted, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = item.icon,
                contentDescription = null,
                modifier = Modifier.size(19.dp),
                tint = palette.textPrimary,
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        Text(
            text = item.label,
            style = MiuixTheme.textStyles.body1.copy(fontSize = 15.sp),
            color = palette.textPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** 供调用方构造统一风格的菜单项，避免各处重复写 icon/label/onClick 三件套。 */
internal fun flatAttachmentMenuItem(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
): FlatAttachmentMenuItem = FlatAttachmentMenuItem(icon = icon, label = label, onClick = onClick)

/** 菜单分隔线：条目分组时插一条，极浅。 */
@Composable
internal fun FlatAttachmentPopupDivider(palette: FlatChatPalette = rememberFlatChatPalette()) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .heightIn(min = 0.5.dp)
            .background(palette.borderSubtle),
    )
}

/**
 * 轻量向上弹出的单选菜单（用于思考深度胶囊等输入栏控件）：
 * 在同窗口 [TopLayer] 内直接渲染（不新建 `PopupWindow`、不抢输入焦点），确保软键盘弹出时
 * 键盘不收起、菜单稳停在输入栏上方，同时复用 [rememberFlatChatPalette] 兼容壁纸与透明度。
 */
@Composable
internal fun <T> FlatSelectionPopup(
    visible: Boolean,
    anchorLeftPx: Float,
    inputContainerTopPx: Float,
    options: List<T>,
    selected: T,
    labelOf: (T) -> String,
    onSelect: (T) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (!visible || options.isEmpty()) return

    val palette = rememberFlatChatPalette()
    val density = LocalDensity.current
    val windowWidthPx = LocalWindowInfo.current.containerSize.width
    val statusBarTopPx = WindowInsets.statusBars.union(WindowInsets.displayCutout).getTop(density)
    val safeMarginPx = with(density) { 12.dp.roundToPx() }
    val gapPx = with(density) { 8.dp.roundToPx() }
    var popupSize by remember { mutableStateOf(IntSize.Zero) }
    val shape = RoundedCornerShape(20.dp)
    val primary = MiuixTheme.colorScheme.primary

    BackHandler(enabled = true, onBack = onDismiss)

    TopLayer {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss,
                ),
        ) {
            val measuredW = popupSize.width
            val measuredH = popupSize.height
            val maxX = (windowWidthPx - measuredW - safeMarginPx).coerceAtLeast(safeMarginPx)
            val x = if (anchorLeftPx > 0f) {
                anchorLeftPx.roundToInt().coerceIn(safeMarginPx, maxX)
            } else {
                safeMarginPx
            }
            val targetBottomPx = (inputContainerTopPx - gapPx).roundToInt()
            val y = (targetBottomPx - measuredH).coerceAtLeast(statusBarTopPx + safeMarginPx)

            Column(
                modifier = modifier
                    .offset { IntOffset(x, y) }
                    .onSizeChanged { popupSize = it }
                    .graphicsLayer { alpha = if (popupSize.height > 0) 1f else 0f }
                    .widthIn(min = 168.dp, max = 232.dp)
                    .heightIn(max = 320.dp)
                    .shadow(
                        elevation = 10.dp,
                        shape = shape,
                        ambientColor = palette.shadowColor,
                        spotColor = palette.shadowColor,
                    )
                    .clip(shape)
                    .background(palette.surfaceElevated, shape)
                    .border(0.5.dp, palette.borderSubtle, shape)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {},
                    )
                    .verticalScroll(rememberScrollState())
                    .padding(vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                options.forEach { option ->
                    val isSelected = option == selected
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 44.dp)
                            .padding(horizontal = 6.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(
                                color = if (isSelected) primary.copy(alpha = 0.08f) else palette.surfaceElevated.copy(alpha = 0f),
                                shape = RoundedCornerShape(12.dp),
                            )
                            .clickable {
                                onDismiss()
                                onSelect(option)
                            }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = labelOf(option),
                            style = MiuixTheme.textStyles.body2.copy(
                                fontSize = 14.sp,
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                            ),
                            color = if (isSelected) primary else palette.textPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (isSelected) {
                            Spacer(modifier = Modifier.width(12.dp))
                            Icon(
                                imageVector = Icons.Rounded.Check,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                                tint = primary,
                            )
                        }
                    }
                }
            }
        }
    }
}
