package io.github.mangi.eta.ui.components.plugin

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.eta.agent.plugin.model.PendingPluginInstall
import io.github.mangi.eta.ui.components.StatusWarning
import io.github.mangi.eta.ui.components.chat.shell.rememberFlatChatPalette
import io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.glass.GlassDialogButton
import top.yukonga.miuix.kmp.glass.GlassDialogButtonRole
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 扁平大圆角插件安装确认卡：同时用于对话输入栏上方与插件管理页顶部。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PluginInstallConfirmCard(
    pending: PendingPluginInstall,
    busy: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = rememberFlatChatPalette()
    var showCodeDialog by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(20.dp)

    GlassDialog(
        show = showCodeDialog,
        backdrop = currentGlassOverlayBackdrop(),
        title = "${pending.manifest.name} · 源码预览",
        onDismissRequest = { showCodeDialog = false },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 360.dp)
                .verticalScroll(rememberScrollState())
                .horizontalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "manifest.json",
                style = MiuixTheme.textStyles.footnote1.copy(fontWeight = FontWeight.SemiBold),
                color = palette.textSecondary,
            )
            Text(
                text = pending.manifestPreview.ifBlank { "(空)" },
                style = MiuixTheme.textStyles.footnote1.copy(
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.5.sp,
                ),
                color = palette.textPrimary,
            )
            if (pending.entryPreview.isNotBlank()) {
                HorizontalDivider(thickness = 0.5.dp, color = palette.borderSubtle)
                Text(
                    text = pending.manifest.entry ?: "main.js",
                    style = MiuixTheme.textStyles.footnote1.copy(fontWeight = FontWeight.SemiBold),
                    color = palette.textSecondary,
                )
                Text(
                    text = pending.entryPreview,
                    style = MiuixTheme.textStyles.footnote1.copy(
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.5.sp,
                    ),
                    color = palette.textPrimary,
                )
            }
        }
        Spacer(modifier = Modifier.size(10.dp))
        GlassDialogButton(
            onClick = { showCodeDialog = false },
            role = GlassDialogButtonRole.Primary,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(text = "关闭", style = MiuixTheme.textStyles.button)
        }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .shadow(
                elevation = if (palette.isDark) 2.dp else 4.dp,
                shape = shape,
                ambientColor = palette.shadowColor,
                spotColor = palette.shadowColor,
            )
            .clip(shape)
            .background(palette.surfaceElevated, shape)
            .border(0.5.dp, palette.borderSubtle, shape)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(palette.surfaceMuted, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Extension,
                    contentDescription = null,
                    tint = palette.textPrimary,
                    modifier = Modifier.size(18.dp),
                )
            }
            Spacer(modifier = Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = pending.manifest.name,
                        style = MiuixTheme.textStyles.body1.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold),
                        color = palette.textPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "v${pending.manifest.version}",
                        style = MiuixTheme.textStyles.footnote1.copy(fontSize = 11.5.sp),
                        color = palette.textSecondary,
                    )
                }
                Text(
                    text = "${pending.sourceLabel} · ${pending.manifest.id}",
                    style = MiuixTheme.textStyles.footnote1.copy(fontSize = 12.sp),
                    color = palette.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        if (pending.manifest.description.isNotBlank()) {
            Text(
                text = pending.manifest.description,
                style = MiuixTheme.textStyles.body2.copy(fontSize = 13.sp),
                color = palette.textPrimary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }

        // 能力与权限透明展示
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (pending.registeredTools.isNotEmpty()) {
                CapabilityChip(text = "新增工具 ${pending.registeredTools.size}", sensitive = false)
            }
            if (pending.manifest.contributes.panels.isNotEmpty()) {
                CapabilityChip(text = "面板 ${pending.manifest.contributes.panels.size}", sensitive = false)
            }
            pending.manifest.permissions.forEach { perm ->
                CapabilityChip(text = perm.label, sensitive = perm.isSensitive)
            }
            if (pending.manifest.permissions.isEmpty()) {
                CapabilityChip(text = "无敏感权限", sensitive = false)
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .background(palette.surfaceMuted, RoundedCornerShape(12.dp))
                    .border(0.5.dp, palette.borderSubtle, RoundedCornerShape(12.dp))
                    .clickable { showCodeDialog = true }
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Code,
                    contentDescription = null,
                    tint = palette.textPrimary,
                    modifier = Modifier.size(15.dp),
                )
                Text(
                    text = "查看代码",
                    style = MiuixTheme.textStyles.button.copy(fontSize = 12.5.sp),
                    color = palette.textPrimary,
                )
            }

            Spacer(modifier = Modifier.weight(1f))

            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .background(palette.surfaceMuted, RoundedCornerShape(12.dp))
                    .clickable(enabled = !busy, onClick = onDismiss)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                Text(
                    text = "忽略",
                    style = MiuixTheme.textStyles.button.copy(fontSize = 12.5.sp),
                    color = palette.textSecondary,
                )
            }

            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .background(palette.accentBackground, RoundedCornerShape(12.dp))
                    .clickable(enabled = !busy, onClick = onConfirm)
                    .padding(horizontal = 14.dp, vertical = 8.dp),
            ) {
                Text(
                    text = if (busy) "安装中…" else "确认安装",
                    style = MiuixTheme.textStyles.button.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold),
                    color = palette.accentForeground,
                )
            }
        }
    }
}

@Composable
private fun CapabilityChip(
    text: String,
    sensitive: Boolean,
) {
    val palette = rememberFlatChatPalette()
    val bg = if (sensitive) {
        StatusWarning.copy(alpha = if (palette.isDark) 0.16f else 0.12f)
    } else {
        palette.surfaceMuted
    }
    val fg = if (sensitive) StatusWarning else palette.textSecondary
    val border = if (sensitive) StatusWarning.copy(alpha = 0.35f) else palette.borderSubtle
    Row(
        modifier = Modifier
            .clip(CircleShape)
            .background(bg, CircleShape)
            .border(0.5.dp, border, CircleShape)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        if (sensitive) {
            Icon(
                imageVector = Icons.Rounded.Shield,
                contentDescription = null,
                tint = fg,
                modifier = Modifier.size(11.dp),
            )
        }
        Text(
            text = text,
            style = MiuixTheme.textStyles.footnote1.copy(fontSize = 11.sp),
            color = fg,
            maxLines = 1,
        )
    }
}
