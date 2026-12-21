package io.github.mangi.eta.ui.components.plugin

import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.widget.ImageView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import io.github.mangi.eta.agent.plugin.model.PluginManifestParser
import io.github.mangi.eta.agent.plugin.model.PluginTone
import io.github.mangi.eta.agent.plugin.model.PluginViewDocument
import io.github.mangi.eta.agent.plugin.model.PluginViewNode
import io.github.mangi.eta.ui.components.StatusError
import io.github.mangi.eta.ui.components.StatusSuccess
import io.github.mangi.eta.ui.components.StatusWarning
import io.github.mangi.eta.ui.components.chat.shell.FlatChatPalette
import io.github.mangi.eta.ui.components.chat.shell.rememberFlatChatPalette
import io.github.mangi.eta.ui.markdown.MarkdownTone
import io.github.mangi.eta.ui.markdown.rememberMarkdownStyle
import io.github.mangi.eta.ui.markdown.rich.ChartKind
import io.github.mangi.eta.ui.markdown.rich.EtaBarChart
import io.github.mangi.eta.ui.markdown.rich.EtaDonutChart
import io.github.mangi.eta.ui.markdown.rich.EtaLineChart
import io.github.mangi.eta.ui.markdown.rich.EtaTaskStatusCard
import java.io.File
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Slider
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 通用 Eta Flat 原生插件视图渲染器：
 * - P1 用于插件独立面板，P2 直接复用到工具卡片；
 * - 统一使用 [FlatChatPalette] 语义色彩与轻描边，不依赖毛玻璃采样，兼容壁纸与纯黑模式；
 * - 直接复用 [EtaLineChart]、[EtaBarChart]、[EtaDonutChart] 与 [EtaTaskStatusCard]。
 */
@Composable
internal fun PluginViewRenderer(
    document: PluginViewDocument,
    pluginDir: File?,
    onAction: (actionId: String, value: Any?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = rememberFlatChatPalette()
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        RenderPluginNode(
            node = document.root,
            pluginDir = pluginDir,
            palette = palette,
            onAction = onAction,
        )
        if (document.truncated) {
            Text(
                text = "部分内容超出视图预算，已自动裁剪显示",
                style = MiuixTheme.textStyles.footnote1.copy(fontSize = 11.5.sp),
                color = palette.textSecondary,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        }
    }
}

@Composable
private fun RenderPluginNode(
    node: PluginViewNode,
    pluginDir: File?,
    palette: FlatChatPalette,
    onAction: (actionId: String, value: Any?) -> Unit,
    modifier: Modifier = Modifier,
) {
    when (node) {
        is PluginViewNode.Column -> {
            Column(
                modifier = modifier
                    .fillMaxWidth()
                    .padding(node.paddingDp.dp),
                verticalArrangement = Arrangement.spacedBy(node.gapDp.dp),
            ) {
                node.children.forEachIndexed { idx, child ->
                    key(idx, child::class) {
                        RenderPluginNode(
                            node = child,
                            pluginDir = pluginDir,
                            palette = palette,
                            onAction = onAction,
                        )
                    }
                }
            }
        }

        is PluginViewNode.Row -> {
            Row(
                modifier = modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(node.gapDp.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                node.children.forEachIndexed { idx, child ->
                    key(idx, child::class) {
                        Box(modifier = Modifier.weight(1f)) {
                            RenderPluginNode(
                                node = child,
                                pluginDir = pluginDir,
                                palette = palette,
                                onAction = onAction,
                            )
                        }
                    }
                }
            }
        }

        is PluginViewNode.Text -> {
            val color = resolveToneColor(node.tone, palette)
            Text(
                text = node.text,
                style = MiuixTheme.textStyles.body2.copy(
                    fontSize = node.sizeSp.sp,
                    fontWeight = if (node.bold) FontWeight.SemiBold else FontWeight.Normal,
                ),
                color = color,
                modifier = modifier,
            )
        }

        is PluginViewNode.Metric -> {
            val shape = RoundedCornerShape(16.dp)
            val toneColor = resolveToneColor(node.tone, palette)
            Column(
                modifier = modifier
                    .fillMaxWidth()
                    .clip(shape)
                    .background(palette.surfaceElevated, shape)
                    .border(0.5.dp, palette.borderSubtle, shape)
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = node.label,
                    style = MiuixTheme.textStyles.footnote1.copy(fontSize = 12.sp),
                    color = palette.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = node.value,
                    style = MiuixTheme.textStyles.title3.copy(
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold,
                    ),
                    color = toneColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!node.caption.isNullOrEmpty()) {
                    Text(
                        text = node.caption,
                        style = MiuixTheme.textStyles.footnote1.copy(fontSize = 11.5.sp),
                        color = palette.textSecondary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        is PluginViewNode.KeyValue -> {
            val shape = RoundedCornerShape(16.dp)
            Column(
                modifier = modifier
                    .fillMaxWidth()
                    .clip(shape)
                    .background(palette.surfaceElevated, shape)
                    .border(0.5.dp, palette.borderSubtle, shape)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                node.items.forEachIndexed { idx, item ->
                    key(idx, item.label) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = item.label,
                                style = MiuixTheme.textStyles.body2.copy(fontSize = 13.5.sp),
                                color = palette.textSecondary,
                                modifier = Modifier.weight(1f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Spacer(modifier = Modifier.width(12.dp))
                            Text(
                                text = item.value,
                                style = MiuixTheme.textStyles.body2.copy(
                                    fontSize = 13.5.sp,
                                    fontWeight = FontWeight.Medium,
                                ),
                                color = resolveToneColor(item.tone, palette),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }

        is PluginViewNode.Progress -> {
            val shape = RoundedCornerShape(16.dp)
            val fraction = (node.value / node.max).coerceIn(0f, 1f)
            val barColor = resolveToneColor(node.tone, palette, fallback = MiuixTheme.colorScheme.primary)
            val captionText = node.caption ?: "${(fraction * 100).roundToInt()}%"
            Column(
                modifier = modifier
                    .fillMaxWidth()
                    .clip(shape)
                    .background(palette.surfaceElevated, shape)
                    .border(0.5.dp, palette.borderSubtle, shape)
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = node.label ?: "进度",
                        style = MiuixTheme.textStyles.body2.copy(fontSize = 13.5.sp, fontWeight = FontWeight.Medium),
                        color = palette.textPrimary,
                    )
                    Text(
                        text = captionText,
                        style = MiuixTheme.textStyles.footnote1.copy(fontSize = 12.sp),
                        color = palette.textSecondary,
                    )
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(7.dp)
                        .clip(CircleShape)
                        .background(palette.surfaceMuted, CircleShape),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(fraction)
                            .height(7.dp)
                            .clip(CircleShape)
                            .background(barColor, CircleShape),
                    )
                }
            }
        }

        is PluginViewNode.Callout -> {
            val shape = RoundedCornerShape(16.dp)
            val accent = resolveToneColor(node.tone, palette, fallback = MiuixTheme.colorScheme.primary)
            Row(
                modifier = modifier
                    .fillMaxWidth()
                    .clip(shape)
                    .background(accent.copy(alpha = if (palette.isDark) 0.14f else 0.09f), shape)
                    .border(0.5.dp, accent.copy(alpha = 0.28f), shape)
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = if (node.tone == PluginTone.WARN || node.tone == PluginTone.BAD) {
                        Icons.Rounded.WarningAmber
                    } else {
                        Icons.Rounded.Info
                    },
                    contentDescription = null,
                    tint = accent,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = node.text,
                    style = MiuixTheme.textStyles.body2.copy(fontSize = 13.5.sp),
                    color = palette.textPrimary,
                    modifier = Modifier.weight(1f),
                )
            }
        }

        is PluginViewNode.ListBlock -> {
            val shape = RoundedCornerShape(16.dp)
            Column(
                modifier = modifier
                    .fillMaxWidth()
                    .clip(shape)
                    .background(palette.surfaceElevated, shape)
                    .border(0.5.dp, palette.borderSubtle, shape),
            ) {
                if (node.items.isEmpty()) {
                    Text(
                        text = "暂无数据",
                        style = MiuixTheme.textStyles.body2,
                        color = palette.textSecondary,
                        modifier = Modifier.padding(14.dp),
                    )
                } else {
                    node.items.forEachIndexed { idx, row ->
                        key(idx, row.title) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .then(
                                        if (row.action != null) {
                                            Modifier.clickable { onAction(row.action, null) }
                                        } else {
                                            Modifier
                                        },
                                    )
                                    .padding(horizontal = 14.dp, vertical = 11.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = row.title,
                                        style = MiuixTheme.textStyles.body2.copy(
                                            fontSize = 14.sp,
                                            fontWeight = FontWeight.Medium,
                                        ),
                                        color = palette.textPrimary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (!row.subtitle.isNullOrEmpty()) {
                                        Text(
                                            text = row.subtitle,
                                            style = MiuixTheme.textStyles.footnote1.copy(fontSize = 12.sp),
                                            color = palette.textSecondary,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                                if (!row.trailing.isNullOrEmpty()) {
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = row.trailing,
                                        style = MiuixTheme.textStyles.body2.copy(fontSize = 13.sp),
                                        color = resolveToneColor(row.tone, palette, palette.textSecondary),
                                    )
                                }
                                if (row.action != null) {
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                                        contentDescription = null,
                                        tint = palette.textSecondary,
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                            }
                            if (idx < node.items.lastIndex) {
                                HorizontalDivider(
                                    thickness = 0.5.dp,
                                    color = palette.borderSubtle,
                                    modifier = Modifier.padding(horizontal = 14.dp),
                                )
                            }
                        }
                    }
                }
            }
        }

        is PluginViewNode.Table -> {
            val shape = RoundedCornerShape(16.dp)
            Column(
                modifier = modifier
                    .fillMaxWidth()
                    .clip(shape)
                    .background(palette.surfaceElevated, shape)
                    .border(0.5.dp, palette.borderSubtle, shape)
                    .horizontalScroll(rememberScrollState())
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (node.columns.isNotEmpty()) {
                    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        node.columns.forEach { col ->
                            Text(
                                text = col,
                                style = MiuixTheme.textStyles.footnote1.copy(
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                ),
                                color = palette.textSecondary,
                                modifier = Modifier.width(88.dp),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    HorizontalDivider(thickness = 0.5.dp, color = palette.borderSubtle)
                }
                if (node.rows.isEmpty()) {
                    Text(text = "暂无数据", style = MiuixTheme.textStyles.body2, color = palette.textSecondary)
                } else {
                    node.rows.forEach { row ->
                        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                            row.forEach { cell ->
                                Text(
                                    text = cell,
                                    style = MiuixTheme.textStyles.body2.copy(fontSize = 13.sp),
                                    color = palette.textPrimary,
                                    modifier = Modifier.width(88.dp),
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }

        is PluginViewNode.Chart -> {
            val mdStyle = rememberMarkdownStyle(MarkdownTone.Answer)
            when (node.spec.kind) {
                ChartKind.Line -> EtaLineChart(spec = node.spec, style = mdStyle, modifier = modifier)
                ChartKind.Bar -> EtaBarChart(spec = node.spec, style = mdStyle, modifier = modifier)
                ChartKind.Donut -> EtaDonutChart(spec = node.spec, style = mdStyle, modifier = modifier)
            }
        }

        is PluginViewNode.Steps -> {
            val mdStyle = rememberMarkdownStyle(MarkdownTone.Answer)
            EtaTaskStatusCard(spec = node.spec, style = mdStyle, modifier = modifier)
        }

        is PluginViewNode.Button -> {
            FlatActionButton(
                text = node.text,
                primary = node.primary,
                palette = palette,
                onClick = { if (node.action.isNotEmpty()) onAction(node.action, null) },
                modifier = modifier.fillMaxWidth(),
            )
        }

        is PluginViewNode.Actions -> {
            if (node.items.isNotEmpty()) {
                if (node.items.size <= 2) {
                    Row(
                        modifier = modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        node.items.forEachIndexed { idx, btn ->
                            key(idx, btn.action) {
                                FlatActionButton(
                                    text = btn.text,
                                    primary = btn.primary,
                                    palette = palette,
                                    onClick = { onAction(btn.action, null) },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                } else {
                    Column(
                        modifier = modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        node.items.forEachIndexed { idx, btn ->
                            key(idx, btn.action) {
                                FlatActionButton(
                                    text = btn.text,
                                    primary = btn.primary,
                                    palette = palette,
                                    onClick = { onAction(btn.action, null) },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                    }
                }
            }
        }

        is PluginViewNode.Slider -> {
            val shape = RoundedCornerShape(16.dp)
            var current by remember(node.value, node.min, node.max) { mutableFloatStateOf(node.value) }
            Column(
                modifier = modifier
                    .fillMaxWidth()
                    .clip(shape)
                    .background(palette.surfaceElevated, shape)
                    .border(0.5.dp, palette.borderSubtle, shape)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = node.label ?: "数值",
                        style = MiuixTheme.textStyles.body2.copy(fontSize = 13.5.sp, fontWeight = FontWeight.Medium),
                        color = palette.textPrimary,
                    )
                    val display = if (node.step >= 1f) current.roundToInt().toString() else String.format("%.1f", current)
                    Text(
                        text = "$display${node.suffix}",
                        style = MiuixTheme.textStyles.footnote1.copy(fontSize = 12.5.sp),
                        color = palette.textSecondary,
                    )
                }
                Slider(
                    value = current,
                    onValueChange = { current = it },
                    valueRange = node.min..node.max,
                    onValueChangeFinished = {
                        if (node.action.isNotEmpty()) {
                            onAction(node.action, current.toDouble())
                        }
                    },
                )
            }
        }

        is PluginViewNode.Switch -> {
            val shape = RoundedCornerShape(16.dp)
            Row(
                modifier = modifier
                    .fillMaxWidth()
                    .clip(shape)
                    .background(palette.surfaceElevated, shape)
                    .border(0.5.dp, palette.borderSubtle, shape)
                    .clickable(enabled = node.action.isNotEmpty()) {
                        onAction(node.action, !node.checked)
                    }
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = node.label,
                        style = MiuixTheme.textStyles.body2.copy(fontSize = 14.sp, fontWeight = FontWeight.Medium),
                        color = palette.textPrimary,
                    )
                    if (!node.detail.isNullOrEmpty()) {
                        Text(
                            text = node.detail,
                            style = MiuixTheme.textStyles.footnote1.copy(fontSize = 12.sp),
                            color = palette.textSecondary,
                        )
                    }
                }
                Spacer(modifier = Modifier.width(12.dp))
                Switch(
                    checked = node.checked,
                    onCheckedChange = { checked ->
                        if (node.action.isNotEmpty()) onAction(node.action, checked)
                    },
                )
            }
        }

        is PluginViewNode.Options -> {
            val shape = RoundedCornerShape(16.dp)
            Column(
                modifier = modifier
                    .fillMaxWidth()
                    .clip(shape)
                    .background(palette.surfaceElevated, shape)
                    .border(0.5.dp, palette.borderSubtle, shape),
            ) {
                node.options.forEachIndexed { idx, opt ->
                    key(idx, opt.value) {
                        val isSelected = opt.value in node.selected
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    if (node.multi) {
                                        val next = if (isSelected) node.selected - opt.value else node.selected + opt.value
                                        onAction(node.action, JSONArray(next))
                                    } else {
                                        onAction(node.action, opt.value)
                                    }
                                }
                                .padding(horizontal = 14.dp, vertical = 11.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                imageVector = if (isSelected) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked,
                                contentDescription = null,
                                tint = if (isSelected) MiuixTheme.colorScheme.primary else palette.textSecondary,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = opt.label,
                                    style = MiuixTheme.textStyles.body2.copy(fontSize = 14.sp),
                                    color = palette.textPrimary,
                                )
                                if (!opt.description.isNullOrEmpty()) {
                                    Text(
                                        text = opt.description,
                                        style = MiuixTheme.textStyles.footnote1.copy(fontSize = 12.sp),
                                        color = palette.textSecondary,
                                    )
                                }
                            }
                        }
                        if (idx < node.options.lastIndex) {
                            HorizontalDivider(
                                thickness = 0.5.dp,
                                color = palette.borderSubtle,
                                modifier = Modifier.padding(horizontal = 14.dp),
                            )
                        }
                    }
                }
            }
        }

        is PluginViewNode.TextInput -> {
            val shape = RoundedCornerShape(16.dp)
            var draft by remember(node.value) { mutableStateOf(node.value) }
            Column(
                modifier = modifier
                    .fillMaxWidth()
                    .clip(shape)
                    .background(palette.surfaceElevated, shape)
                    .border(0.5.dp, palette.borderSubtle, shape)
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = node.label,
                    style = MiuixTheme.textStyles.body2.copy(fontSize = 13.5.sp, fontWeight = FontWeight.Medium),
                    color = palette.textPrimary,
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(palette.surfaceMuted, RoundedCornerShape(12.dp))
                        .border(0.5.dp, palette.borderSubtle, RoundedCornerShape(12.dp))
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                ) {
                    if (draft.isEmpty() && node.placeholder.isNotEmpty()) {
                        Text(
                            text = node.placeholder,
                            style = MiuixTheme.textStyles.body2.copy(fontSize = 13.5.sp),
                            color = palette.textSecondary,
                        )
                    }
                    BasicTextField(
                        value = draft,
                        onValueChange = { draft = it },
                        textStyle = MiuixTheme.textStyles.body2.copy(fontSize = 13.5.sp, color = palette.textPrimary),
                        cursorBrush = SolidColor(MiuixTheme.colorScheme.primary),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                FlatActionButton(
                    text = node.submitLabel,
                    primary = true,
                    palette = palette,
                    onClick = { if (node.action.isNotEmpty()) onAction(node.action, draft) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        is PluginViewNode.Image -> {
            PluginLocalImage(
                pluginDir = pluginDir,
                src = node.src,
                heightDp = node.heightDp,
                generation = node.generation,
                caption = node.caption,
                palette = palette,
                modifier = modifier,
            )
        }

        PluginViewNode.Divider -> {
            HorizontalDivider(
                thickness = 0.5.dp,
                color = palette.borderSubtle,
                modifier = modifier.padding(vertical = 2.dp),
            )
        }

        is PluginViewNode.Spacer -> {
            Spacer(modifier = modifier.height(node.sizeDp.dp))
        }

        is PluginViewNode.Fallback -> {
            Text(
                text = node.message,
                style = MiuixTheme.textStyles.footnote1.copy(fontSize = 12.5.sp),
                color = palette.textSecondary,
                modifier = modifier.padding(vertical = 4.dp),
            )
        }
    }
}

@Composable
private fun FlatActionButton(
    text: String,
    primary: Boolean,
    palette: FlatChatPalette,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(14.dp)
    val bg = if (primary) palette.accentBackground else palette.surfaceMuted
    val fg = if (primary) palette.accentForeground else palette.textPrimary
    Box(
        modifier = modifier
            .clip(shape)
            .background(bg, shape)
            .then(
                if (!primary) Modifier.border(0.5.dp, palette.borderSubtle, shape) else Modifier,
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = MiuixTheme.textStyles.button.copy(fontSize = 13.5.sp, fontWeight = FontWeight.Medium),
            color = fg,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun PluginLocalImage(
    pluginDir: File?,
    src: String,
    heightDp: Int,
    generation: Int,
    caption: String?,
    palette: FlatChatPalette,
    modifier: Modifier = Modifier,
) {
    val file = remember(pluginDir, src) {
        if (pluginDir == null || !PluginManifestParser.isSafeRelativePath(src)) null
        else File(pluginDir, src).takeIf { it.isFile }
    }
    val drawable by produceState<Drawable?>(initialValue = null, key1 = file, key2 = generation) {
        value = if (file == null) null else withContext(Dispatchers.IO) {
            runCatching {
                val source = ImageDecoder.createSource(file)
                ImageDecoder.decodeDrawable(source) { decoder, info, _ ->
                    val maxEdge = 1024
                    val w = info.size.width
                    val h = info.size.height
                    if (w > maxEdge || h > maxEdge) {
                        val scale = minOf(maxEdge.toFloat() / w, maxEdge.toFloat() / h)
                        decoder.setTargetSize((w * scale).toInt().coerceAtLeast(1), (h * scale).toInt().coerceAtLeast(1))
                    }
                }
            }.getOrNull()
        }
    }

    DisposableEffect(drawable) {
        val anim = drawable as? AnimatedImageDrawable
        anim?.start()
        onDispose { anim?.stop() }
    }

    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        val shape = RoundedCornerShape(16.dp)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(heightDp.dp)
                .clip(shape)
                .background(palette.surfaceMuted, shape)
                .border(0.5.dp, palette.borderSubtle, shape),
            contentAlignment = Alignment.Center,
        ) {
            val loaded = drawable
            if (loaded != null) {
                AndroidView(
                    factory = { ctx ->
                        ImageView(ctx).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
                    },
                    update = { view -> view.setImageDrawable(loaded) },
                    modifier = Modifier.fillMaxWidth().height(heightDp.dp),
                )
            } else {
                Text(
                    text = if (file == null) "图片不存在：$src" else "加载中…",
                    style = MiuixTheme.textStyles.footnote1,
                    color = palette.textSecondary,
                )
            }
        }
        if (!caption.isNullOrEmpty()) {
            Text(
                text = caption,
                style = MiuixTheme.textStyles.footnote1.copy(fontSize = 11.5.sp),
                color = palette.textSecondary,
            )
        }
    }
}

@Composable
private fun resolveToneColor(
    tone: PluginTone,
    palette: FlatChatPalette,
    fallback: Color = palette.textPrimary,
): Color = when (tone) {
    PluginTone.NORMAL -> fallback
    PluginTone.MUTED -> palette.textSecondary
    PluginTone.GOOD -> StatusSuccess
    PluginTone.WARN -> StatusWarning
    PluginTone.BAD -> StatusError
    PluginTone.INFO -> MiuixTheme.colorScheme.primary
}
