package io.github.mangi.eta.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.eta.R
import io.github.mangi.eta.data.model.ExternalLinkConfirmMode
import io.github.mangi.eta.data.model.ExternalLinkPreferences
import io.github.mangi.eta.ui.markdown.isCustomAppSchemeUrl
import io.github.mangi.eta.ui.markdown.safeLinkUrl
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 全局安全链接跳转包装器：
 * - 常规 http(s)/mailto/tel/sms/geo 直接安全跳转（捕获未安装应用异常）；
 * - 自定义 App Scheme 按本地记忆策略弹出确认框，支持「每次询问 / 24 小时不提示 / 不再提示」。
 */
@Composable
internal fun SafeUriHandlerHost(content: @Composable () -> Unit) {
    val context = LocalContext.current
    var pendingUri by remember { mutableStateOf<String?>(null) }
    var retainedUri by remember { mutableStateOf<String?>(null) }
    if (pendingUri != null) retainedUri = pendingUri
    var selectedMode by remember(pendingUri) {
        mutableStateOf(ExternalLinkPreferences.getMode(context))
    }

    val safeHandler = remember(context) {
        object : UriHandler {
            override fun openUri(uri: String) {
                val safe = safeLinkUrl(uri) ?: run {
                    Toast.makeText(
                        context.applicationContext,
                        context.getString(R.string.link_open_blocked),
                        Toast.LENGTH_SHORT,
                    ).show()
                    return
                }
                if (isCustomAppSchemeUrl(safe) && ExternalLinkPreferences.shouldConfirm(context)) {
                    pendingUri = safe
                } else {
                    launchExternalUriSafely(context, safe)
                }
            }
        }
    }

    CompositionLocalProvider(LocalUriHandler provides safeHandler) {
        Box {
            content()
            val displayUri = pendingUri ?: retainedUri.orEmpty()
            val schemeLabel = displayUri.substringBefore("://", "").ifBlank { "app" }
            GlassDialog(
                show = pendingUri != null,
                backdrop = currentGlassOverlayBackdrop(),
                title = stringResource(R.string.link_confirm_title),
                summary = stringResource(R.string.link_confirm_summary, schemeLabel),
                onDismissRequest = { pendingUri = null },
                onDismissFinished = { if (pendingUri == null) retainedUri = null },
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(MiuixTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f))
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = displayUri,
                            style = MiuixTheme.textStyles.footnote2.copy(fontSize = 12.sp),
                            color = MiuixTheme.colorScheme.onSurface,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Icon(
                            imageVector = Icons.Rounded.ContentCopy,
                            contentDescription = stringResource(R.string.link_copied_toast),
                            tint = MiuixTheme.colorScheme.primary,
                            modifier = Modifier
                                .size(28.dp)
                                .clip(CircleShape)
                                .clickable {
                                    context.getSystemService(ClipboardManager::class.java)
                                        ?.setPrimaryClip(ClipData.newPlainText("Link", displayUri))
                                    Toast.makeText(
                                        context.applicationContext,
                                        context.getString(R.string.link_copied_toast),
                                        Toast.LENGTH_SHORT,
                                    ).show()
                                }
                                .padding(5.dp),
                        )
                    }

                    val options = listOf(
                        ExternalLinkConfirmMode.ALWAYS_ASK to stringResource(R.string.link_confirm_mode_always),
                        ExternalLinkConfirmMode.SNOOZE_24H to stringResource(R.string.link_confirm_mode_24h),
                        ExternalLinkConfirmMode.NEVER_ASK to stringResource(R.string.link_confirm_mode_never),
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        options.forEach { (mode, label) ->
                            val selected = selectedMode == mode
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(
                                        if (selected) {
                                            MiuixTheme.colorScheme.primary.copy(alpha = 0.12f)
                                        } else {
                                            MiuixTheme.colorScheme.surfaceVariant.copy(alpha = 0.25f)
                                        },
                                    )
                                    .border(
                                        width = if (selected) 1.dp else 0.5.dp,
                                        color = if (selected) {
                                            MiuixTheme.colorScheme.primary.copy(alpha = 0.5f)
                                        } else {
                                            MiuixTheme.colorScheme.outline.copy(alpha = 0.2f)
                                        },
                                        shape = RoundedCornerShape(10.dp),
                                    )
                                    .clickable { selectedMode = mode }
                                    .padding(horizontal = 12.dp, vertical = 9.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = label,
                                    style = MiuixTheme.textStyles.body2.copy(
                                        fontSize = 13.sp,
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                    ),
                                    color = if (selected) {
                                        MiuixTheme.colorScheme.primary
                                    } else {
                                        MiuixTheme.colorScheme.onSurface
                                    },
                                )
                                if (selected) {
                                    Icon(
                                        imageVector = Icons.Rounded.Check,
                                        contentDescription = null,
                                        tint = MiuixTheme.colorScheme.primary,
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                            }
                        }
                    }

                    DialogActions(
                        confirmText = stringResource(R.string.link_confirm_open_app),
                        onCancel = { pendingUri = null },
                        onConfirm = {
                            val target = pendingUri
                            pendingUri = null
                            if (target != null) {
                                ExternalLinkPreferences.applyMode(context, selectedMode)
                                launchExternalUriSafely(context, target)
                            }
                        },
                    )
                }
            }
        }
    }
}

internal fun launchExternalUriSafely(context: Context, uriString: String) {
    val launched = runCatching {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(uriString)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        true
    }.getOrDefault(false)
    if (!launched) {
        Toast.makeText(
            context.applicationContext,
            context.getString(R.string.link_open_app_not_found),
            Toast.LENGTH_SHORT,
        ).show()
    }
}
