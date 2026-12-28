package io.github.mangi.eta.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.data.update.AppLatestRelease
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.blur.Backdrop
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 统一的新版本更新弹窗：供启动自动检测（每版仅弹一次）与设置页手动检查共用。
 */
@Composable
internal fun AppUpdateDialog(
    show: Boolean,
    release: AppLatestRelease?,
    currentVersionName: String,
    isStartupPrompt: Boolean,
    backdrop: Backdrop?,
    onDismiss: () -> Unit,
    onDismissFinished: () -> Unit = {},
    onIgnoreVersion: (AppLatestRelease) -> Unit,
    onOpenUrl: (String) -> Unit,
    onCopyPasscode: (label: String, code: String, toastMessage: String) -> Unit,
) {
    val passcodeCopiedTemplate = stringResource(R.string.about_update_passcode_copied)
    GlassDialog(
        show = show,
        backdrop = backdrop,
        title = stringResource(R.string.ui_update_available_title),
        summary = release?.let {
            stringResource(R.string.ui_update_available_message, it.version, currentVersionName)
        },
        onDismissRequest = onDismiss,
        onDismissFinished = onDismissFinished,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val changelog = release?.changelog?.trim().orEmpty()
            if (changelog.isNotEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 240.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(MiuixTheme.colorScheme.surfaceContainer.copy(alpha = 0.72f))
                        .verticalScroll(rememberScrollState())
                        .padding(12.dp),
                ) {
                    Text(
                        text = changelog,
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.onSurface,
                    )
                }
            }
            TextButton(
                text = stringResource(R.string.about_update_quark),
                onClick = {
                    val target = release ?: return@TextButton
                    onDismiss()
                    if (target.quarkPasscode.isNotBlank()) {
                        onCopyPasscode(
                            "Quark Passcode",
                            target.quarkPasscode,
                            String.format(passcodeCopiedTemplate, target.quarkPasscode),
                        )
                    }
                    onOpenUrl(target.quarkUrl)
                },
                colors = ButtonDefaults.textButtonColorsPrimary(),
                modifier = Modifier.fillMaxWidth(),
            )
            val baiduCode = release?.baiduPasscode?.takeIf { it.isNotBlank() }
            TextButton(
                text = if (baiduCode != null) {
                    stringResource(R.string.about_update_baidu_passcode, baiduCode)
                } else {
                    stringResource(R.string.about_update_baidu)
                },
                onClick = {
                    val target = release ?: return@TextButton
                    onDismiss()
                    if (target.baiduPasscode.isNotBlank()) {
                        onCopyPasscode(
                            "Baidu Passcode",
                            target.baiduPasscode,
                            String.format(passcodeCopiedTemplate, target.baiduPasscode),
                        )
                    }
                    onOpenUrl(target.baiduUrl)
                },
                modifier = Modifier.fillMaxWidth(),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (isStartupPrompt) {
                    TextButton(
                        text = stringResource(R.string.about_update_later),
                        onClick = onDismiss,
                        modifier = Modifier.weight(1f),
                    )
                } else {
                    TextButton(
                        text = stringResource(R.string.about_update_github_fallback),
                        onClick = {
                            val target = release ?: return@TextButton
                            onDismiss()
                            onOpenUrl(target.url)
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
                TextButton(
                    text = stringResource(R.string.about_update_ignore_version),
                    onClick = {
                        release?.let(onIgnoreVersion)
                        onDismiss()
                    },
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}
