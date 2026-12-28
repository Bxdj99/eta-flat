package io.github.mangi.eta.ui.screens.plugins

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.ui.components.StatusError
import io.github.mangi.eta.ui.components.chat.shell.FlatCircleIconButton
import io.github.mangi.eta.ui.components.chat.shell.rememberFlatChatPalette
import io.github.mangi.eta.ui.components.plugin.PluginViewRenderer
import io.github.mangi.eta.ui.screens.settings.FlatSettingsGroupCard
import io.github.mangi.eta.ui.screens.settings.FlatSettingsTopBar
import io.github.mangi.eta.ui.state.PluginPanelUiState
import java.io.File
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.InfiniteProgressIndicator
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun PluginPanelScreen(
    state: PluginPanelUiState,
    pluginDir: File?,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onAction: (actionId: String, value: Any?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = rememberFlatChatPalette()
    val navInsets = WindowInsets.navigationBars.only(WindowInsetsSides.Bottom)

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(palette.pageBackground),
    ) {
        FlatSettingsTopBar(
            title = state.title.ifBlank { "插件面板" },
            onBack = onBack,
            trailingButton = {
                FlatCircleIconButton(
                    onClick = onRefresh,
                    enabled = !state.loading,
                    size = 38.dp,
                    contentDescription = "刷新",
                    palette = palette,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = "刷新",
                        modifier = Modifier.size(18.dp),
                        tint = palette.textPrimary,
                    )
                }
            },
        )

        if (state.loading && state.document == null) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                InfiniteProgressIndicator()
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(navInsets),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (!state.error.isNullOrBlank()) {
                    item(key = "panel-error") {
                        FlatSettingsGroupCard(modifier = Modifier.padding(0.dp)) {
                            Text(
                                text = state.error,
                                style = MiuixTheme.textStyles.body2,
                                color = StatusError,
                                modifier = Modifier.padding(14.dp),
                            )
                        }
                    }
                }
                state.document?.let { doc ->
                    item(key = "panel-doc") {
                        PluginViewRenderer(
                            document = doc,
                            pluginDir = pluginDir,
                            onAction = onAction,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
    }
}
