package io.github.mangi.eta.ui.screens.plugins

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.HelpOutline
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AddLink
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.FolderZip
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.PlayCircleOutline
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.Search
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.plugin.connector.BuiltinConnectorTemplate
import io.github.mangi.eta.agent.plugin.model.InstalledPluginRecord
import io.github.mangi.eta.agent.plugin.model.PluginAuthType
import io.github.mangi.eta.ui.components.DialogActions
import io.github.mangi.eta.ui.components.StatusError
import io.github.mangi.eta.ui.components.StatusSuccess
import io.github.mangi.eta.ui.components.StatusWarning
import io.github.mangi.eta.ui.components.chat.shell.FlatCircleIconButton
import io.github.mangi.eta.ui.components.chat.shell.rememberFlatChatPalette
import io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop
import io.github.mangi.eta.ui.components.plugin.PluginInstallConfirmCard
import io.github.mangi.eta.ui.screens.settings.FlatSettingsGroupCard
import io.github.mangi.eta.ui.screens.settings.FlatSettingsSectionHeader
import io.github.mangi.eta.ui.screens.settings.FlatSettingsTopBar
import io.github.mangi.eta.ui.state.AgentPluginsUiState
import kotlinx.coroutines.flow.distinctUntilChanged
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.glass.GlassDialogButton
import top.yukonga.miuix.kmp.glass.GlassDialogButtonRole
import top.yukonga.miuix.kmp.theme.MiuixTheme

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AgentPluginsScreen(
    state: AgentPluginsUiState,
    onBack: () -> Unit,
    onSearchQueryChange: (String) -> Unit,
    onInstallBuiltinConnector: (String) -> Unit,
    onCreateCustomConnector: (name: String, loginUrl: String, description: String, desktopMode: Boolean, onCreated: (String) -> Unit) -> Unit,
    onImportArchive: (String) -> Unit,
    onConfirmPending: (String) -> Unit,
    onDismissPending: (String) -> Unit,
    onTogglePlugin: (String, Boolean) -> Unit,
    onOpenDetail: (String) -> Unit,
    onAskAiBuildPlugin: () -> Unit,
    onDismissNotice: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = rememberFlatChatPalette()
    var showGuideDialog by remember { mutableStateOf(false) }
    var showCustomSiteDialog by remember { mutableStateOf(false) }
    var retainedNotice by remember { mutableStateOf(state.notice) }
    if (state.notice != null) retainedNotice = state.notice

    val searchState = rememberTextFieldState(state.searchQuery)
    LaunchedEffect(searchState) {
        snapshotFlow { searchState.text.toString() }
            .distinctUntilChanged()
            .collect { onSearchQueryChange(it) }
    }

    val zipPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) onImportArchive(uri.toString())
    }
    val launchPicker = {
        zipPicker.launch(
            arrayOf(
                "application/zip",
                "application/x-zip-compressed",
                "application/octet-stream",
                "*/*",
            ),
        )
    }

    val activeNotice = state.notice ?: retainedNotice
    GlassDialog(
        show = state.notice != null,
        backdrop = currentGlassOverlayBackdrop(),
        title = activeNotice?.title,
        summary = activeNotice?.message,
        onDismissRequest = onDismissNotice,
        onDismissFinished = { if (state.notice == null) retainedNotice = null },
    ) {
        GlassDialogButton(
            onClick = onDismissNotice,
            role = if (activeNotice?.isError == true) GlassDialogButtonRole.Normal else GlassDialogButtonRole.Primary,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(text = "知道了", style = MiuixTheme.textStyles.button)
        }
    }

    GlassDialog(
        show = showGuideDialog,
        backdrop = currentGlassOverlayBackdrop(),
        title = "连接器与插件说明",
        summary = "1. 什么是连接器：你可以一键启用 Pixiv、GitHub、小红书、B 站或自定义任何需要登录的网站，并在内置浏览器完成登录，让 Eta 安全代为检索与下载。\n\n" +
            "2. 隐私隔离：网页 Cookie 仅由系统宿主向声明的白名单域名注入，脚本无法读取 Cookie 原文；Token 使用 Android Keystore 加密存储。\n\n" +
            "3. 本地插件：也支持导入 .etaplugin / .zip 包或让 Eta 现场写脚本扩展原生面板、工具与局域网小服务。\n\n" +
            "4. 零后台耗电：所有插件与连接器仅在触发工具或面板时按需运行，平时不常驻后台。",
        onDismissRequest = { showGuideDialog = false },
    ) {
        GlassDialogButton(
            onClick = { showGuideDialog = false },
            role = GlassDialogButtonRole.Primary,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(text = "知道了", style = MiuixTheme.textStyles.button)
        }
    }

    if (showCustomSiteDialog) {
        val nameField = rememberTextFieldState("")
        val urlField = rememberTextFieldState("https://")
        val descField = rememberTextFieldState("")
        var desktopMode by remember { mutableStateOf(false) }
        GlassDialog(
            show = true,
            backdrop = currentGlassOverlayBackdrop(),
            title = stringResource(R.string.connector_add_custom_title),
            summary = stringResource(R.string.connector_add_custom_summary),
            onDismissRequest = { showCustomSiteDialog = false },
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                TextField(
                    state = nameField,
                    lineLimits = TextFieldLineLimits.SingleLine,
                    label = stringResource(R.string.connector_custom_name_label),
                    modifier = Modifier.fillMaxWidth(),
                )
                TextField(
                    state = urlField,
                    lineLimits = TextFieldLineLimits.SingleLine,
                    label = stringResource(R.string.connector_custom_url_label),
                    modifier = Modifier.fillMaxWidth(),
                )
                TextField(
                    state = descField,
                    lineLimits = TextFieldLineLimits.MultiLine(minHeightInLines = 2, maxHeightInLines = 3),
                    label = stringResource(R.string.connector_custom_desc_label),
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { desktopMode = !desktopMode }
                        .padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.connector_custom_desktop_mode),
                            style = MiuixTheme.textStyles.body2.copy(fontSize = 14.sp, fontWeight = FontWeight.Medium),
                            color = palette.textPrimary,
                        )
                        Text(
                            text = stringResource(R.string.connector_custom_desktop_mode_summary),
                            style = MiuixTheme.textStyles.footnote1.copy(fontSize = 11.5.sp),
                            color = palette.textSecondary,
                        )
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Switch(
                        checked = desktopMode,
                        onCheckedChange = { desktopMode = it },
                    )
                }
                DialogActions(
                    confirmText = stringResource(R.string.connector_custom_create_btn),
                    confirmEnabled = !state.isImporting &&
                        nameField.text.toString().trim().isNotEmpty() &&
                        urlField.text.toString().trim().length > 8,
                    onCancel = { showCustomSiteDialog = false },
                    onConfirm = {
                        val siteName = nameField.text.toString().trim()
                        val siteUrl = urlField.text.toString().trim()
                        val siteDesc = descField.text.toString().trim()
                        val useDesktop = desktopMode
                        showCustomSiteDialog = false
                        onCreateCustomConnector(siteName, siteUrl, siteDesc, useDesktop) { createdId ->
                            onOpenDetail(createdId)
                        }
                    },
                )
            }
        }
    }

    val navInsets = WindowInsets.navigationBars.only(WindowInsetsSides.Bottom)
    val query = state.searchQuery.trim().lowercase()
    val installedIds = remember(state.plugins) { state.plugins.mapTo(HashSet()) { it.manifest.id } }
    val filteredInstalled = remember(state.plugins, query) {
        val sorted = state.plugins.sortedByDescending { it.manifest.category == "connector" }
        if (query.isEmpty()) sorted
        else sorted.filter {
            it.manifest.name.lowercase().contains(query) ||
                it.manifest.description.lowercase().contains(query) ||
                it.manifest.id.lowercase().contains(query)
        }
    }
    val availableBuiltins = remember(state.builtinConnectors, installedIds, query) {
        state.builtinConnectors
            .filter { it.id !in installedIds }
            .filter {
                query.isEmpty() ||
                    it.name.lowercase().contains(query) ||
                    it.description.lowercase().contains(query) ||
                    it.id.lowercase().contains(query)
            }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(palette.pageBackground),
    ) {
        FlatSettingsTopBar(
            title = stringResource(R.string.route_plugins),
            onBack = onBack,
            trailingButton = {
                FlatCircleIconButton(
                    onClick = { showGuideDialog = true },
                    enabled = true,
                    size = 38.dp,
                    contentDescription = "说明",
                    palette = palette,
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.HelpOutline,
                        contentDescription = "说明",
                        modifier = Modifier.size(20.dp),
                        tint = palette.textPrimary,
                    )
                }
            },
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 6.dp)
                .clip(RoundedCornerShape(22.dp))
                .background(palette.surfaceMuted, RoundedCornerShape(22.dp))
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.Search,
                contentDescription = null,
                tint = palette.textSecondary,
                modifier = Modifier.size(18.dp),
            )
            Box(modifier = Modifier.weight(1f)) {
                if (searchState.text.isEmpty()) {
                    Text(
                        text = stringResource(R.string.connector_search_hint),
                        style = MiuixTheme.textStyles.body2.copy(fontSize = 14.sp),
                        color = palette.textSecondary,
                    )
                }
                BasicTextField(
                    state = searchState,
                    lineLimits = TextFieldLineLimits.SingleLine,
                    textStyle = MiuixTheme.textStyles.body2.copy(
                        fontSize = 14.sp,
                        color = palette.textPrimary,
                    ),
                    cursorBrush = SolidColor(palette.textPrimary),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (searchState.text.isNotEmpty()) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = null,
                    tint = palette.textSecondary,
                    modifier = Modifier
                        .size(18.dp)
                        .clip(CircleShape)
                        .clickable { searchState.clearText() },
                )
            }
        }

        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(navInsets),
            contentPadding = PaddingValues(top = 4.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (state.pendingInstalls.isNotEmpty()) {
                item(key = "pending-header") {
                    FlatSettingsSectionHeader("待确认安装")
                }
                itemsIndexed(
                    items = state.pendingInstalls,
                    key = { _, item -> "pending-${item.stagingId}" },
                ) { _, item ->
                    PluginInstallConfirmCard(
                        pending = item,
                        busy = state.isImporting,
                        onConfirm = { onConfirmPending(item.stagingId) },
                        onDismiss = { onDismissPending(item.stagingId) },
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                }
            }

            item(key = "installed-header") {
                val baseTitle = stringResource(R.string.connector_section_enabled)
                FlatSettingsSectionHeader(
                    if (filteredInstalled.isEmpty()) baseTitle else "$baseTitle (${filteredInstalled.size})",
                )
            }

            if (filteredInstalled.isEmpty()) {
                item(key = "empty-plugins") {
                    FlatSettingsGroupCard {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 18.dp, vertical = 18.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = if (query.isNotEmpty()) "未找到匹配的连接器或插件" else "尚未启用连接器或插件",
                                style = MiuixTheme.textStyles.body1.copy(fontSize = 15.sp, fontWeight = FontWeight.Medium),
                                color = palette.textPrimary,
                            )
                            Text(
                                text = if (query.isNotEmpty()) {
                                    "试试换个关键词，或在下方添加自定义网站。"
                                } else {
                                    "点击下方「推荐连接器」右侧 + 即可一键启用，也支持添加任意需登录的网站或导入 .etaplugin。"
                                },
                                style = MiuixTheme.textStyles.footnote1.copy(fontSize = 12.5.sp),
                                color = palette.textSecondary,
                            )
                        }
                    }
                }
            } else {
                item(key = "installed-card") {
                    FlatSettingsGroupCard {
                        filteredInstalled.forEachIndexed { idx, record ->
                            key(record.manifest.id) {
                                InstalledPluginRow(
                                    record = record,
                                    authConnected = state.authConnectedMap[record.manifest.id] == true,
                                    busy = state.busyPluginId == record.manifest.id,
                                    onClick = { onOpenDetail(record.manifest.id) },
                                    onToggle = { enabled -> onTogglePlugin(record.manifest.id, enabled) },
                                )
                                if (idx < filteredInstalled.lastIndex) {
                                    HorizontalDivider(
                                        thickness = 0.5.dp,
                                        color = palette.borderSubtle,
                                        modifier = Modifier.padding(horizontal = 16.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (availableBuiltins.isNotEmpty()) {
                item(key = "builtin-header") {
                    FlatSettingsSectionHeader(stringResource(R.string.connector_section_builtin))
                }
                item(key = "builtin-card") {
                    FlatSettingsGroupCard {
                        availableBuiltins.forEachIndexed { idx, template ->
                            key(template.id) {
                                BuiltinConnectorRow(
                                    template = template,
                                    busy = state.busyPluginId == template.id,
                                    onEnable = { onInstallBuiltinConnector(template.id) },
                                )
                                if (idx < availableBuiltins.lastIndex) {
                                    HorizontalDivider(
                                        thickness = 0.5.dp,
                                        color = palette.borderSubtle,
                                        modifier = Modifier.padding(horizontal = 16.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            item(key = "actions-card") {
                FlatSettingsSectionHeader(stringResource(R.string.connector_section_more))
                FlatSettingsGroupCard {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = !state.isImporting) { showCustomSiteDialog = true }
                            .padding(horizontal = 16.dp, vertical = 14.dp),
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
                                imageVector = Icons.Rounded.AddLink,
                                contentDescription = null,
                                tint = palette.textPrimary,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.connector_add_custom_title),
                                style = MiuixTheme.textStyles.body1.copy(fontSize = 15.sp, fontWeight = FontWeight.Medium),
                                color = palette.textPrimary,
                            )
                            Text(
                                text = stringResource(R.string.connector_add_custom_summary),
                                style = MiuixTheme.textStyles.footnote1.copy(fontSize = 12.sp),
                                color = palette.textSecondary,
                            )
                        }
                        Icon(
                            imageVector = Icons.Rounded.Add,
                            contentDescription = null,
                            tint = palette.textSecondary,
                            modifier = Modifier.size(20.dp),
                        )
                    }

                    HorizontalDivider(
                        thickness = 0.5.dp,
                        color = palette.borderSubtle,
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = !state.isImporting, onClick = launchPicker)
                            .padding(horizontal = 16.dp, vertical = 14.dp),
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
                                imageVector = Icons.Rounded.FolderZip,
                                contentDescription = null,
                                tint = palette.textPrimary,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (state.isImporting) "正在校验并导入…" else "导入本地插件包",
                                style = MiuixTheme.textStyles.body1.copy(fontSize = 15.sp, fontWeight = FontWeight.Medium),
                                color = palette.textPrimary,
                            )
                            Text(
                                text = "支持 .etaplugin 或标准 .zip 压缩包",
                                style = MiuixTheme.textStyles.footnote1.copy(fontSize = 12.sp),
                                color = palette.textSecondary,
                            )
                        }
                    }

                    HorizontalDivider(
                        thickness = 0.5.dp,
                        color = palette.borderSubtle,
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(onClick = onAskAiBuildPlugin)
                            .padding(horizontal = 16.dp, vertical = 14.dp),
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
                                imageVector = Icons.Rounded.AutoAwesome,
                                contentDescription = null,
                                tint = palette.textPrimary,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "让 Eta 帮我新建 / 移植插件",
                                style = MiuixTheme.textStyles.body1.copy(fontSize = 15.sp, fontWeight = FontWeight.Medium),
                                color = palette.textPrimary,
                            )
                            Text(
                                text = "直接描述想法，或发送 dsh-Go / Operit 插件包让 AI 自动适配",
                                style = MiuixTheme.textStyles.footnote1.copy(fontSize = 12.sp),
                                color = palette.textSecondary,
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun connectorIconForId(pluginId: String, category: String): ImageVector = when {
    pluginId.contains("pixiv") -> Icons.Rounded.Image
    pluginId.contains("github") -> Icons.Rounded.Code
    pluginId.contains("bilibili") -> Icons.Rounded.PlayCircleOutline
    pluginId.startsWith("com.eta.connector.site.") -> Icons.Rounded.Public
    category == "connector" -> Icons.Rounded.Link
    else -> Icons.Rounded.Extension
}

@Composable
private fun BuiltinConnectorRow(
    template: BuiltinConnectorTemplate,
    busy: Boolean,
    onEnable: () -> Unit,
) {
    val palette = rememberFlatChatPalette()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = !busy, onClick = onEnable)
            .padding(horizontal = 16.dp, vertical = 13.dp),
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
                imageVector = connectorIconForId(template.id, "connector"),
                contentDescription = null,
                tint = palette.textPrimary,
                modifier = Modifier.size(18.dp),
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = template.name,
                    style = MiuixTheme.textStyles.body1.copy(fontSize = 15.sp, fontWeight = FontWeight.Medium),
                    color = palette.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                MiniTag(template.badgeText)
            }
            Text(
                text = template.description,
                style = MiuixTheme.textStyles.footnote1.copy(fontSize = 12.5.sp),
                color = palette.textSecondary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(modifier = Modifier.width(10.dp))
        FlatCircleIconButton(
            onClick = onEnable,
            enabled = !busy,
            size = 34.dp,
            contentDescription = "启用",
            palette = palette,
        ) {
            Icon(
                imageVector = Icons.Rounded.Add,
                contentDescription = "启用",
                modifier = Modifier.size(18.dp),
                tint = palette.textPrimary,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun InstalledPluginRow(
    record: InstalledPluginRecord,
    authConnected: Boolean,
    busy: Boolean,
    onClick: () -> Unit,
    onToggle: (Boolean) -> Unit,
) {
    val palette = rememberFlatChatPalette()
    val hasError = record.circuitBroken
    val authType = record.manifest.auth?.type
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(38.dp)
                .clip(CircleShape)
                .background(
                    if (hasError) StatusError.copy(alpha = 0.14f) else palette.surfaceMuted,
                    CircleShape,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = if (hasError) {
                    Icons.Rounded.ErrorOutline
                } else {
                    connectorIconForId(record.manifest.id, record.manifest.category)
                },
                contentDescription = null,
                tint = if (hasError) StatusError else palette.textPrimary,
                modifier = Modifier.size(18.dp),
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = record.manifest.name,
                    style = MiuixTheme.textStyles.body1.copy(fontSize = 15.sp, fontWeight = FontWeight.Medium),
                    color = palette.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "v${record.manifest.version}",
                    style = MiuixTheme.textStyles.footnote1.copy(fontSize = 11.5.sp),
                    color = palette.textSecondary,
                )
            }
            if (record.manifest.description.isNotBlank()) {
                Text(
                    text = record.manifest.description,
                    style = MiuixTheme.textStyles.footnote1.copy(fontSize = 12.5.sp),
                    color = palette.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (authType != null && authType != PluginAuthType.NONE) {
                    if (authConnected) {
                        StatusTag(stringResource(R.string.connector_status_connected), isPositive = true)
                    } else {
                        val needText = if (authType == PluginAuthType.WEB_LOGIN) {
                            stringResource(R.string.connector_status_need_login)
                        } else {
                            stringResource(R.string.connector_status_need_config)
                        }
                        StatusTag(needText, isPositive = false)
                    }
                }
                if (record.manifest.category == "connector") {
                    MiniTag(stringResource(R.string.connector_tag_connector))
                }
                if (record.registeredTools.isNotEmpty()) {
                    MiniTag("工具·${record.registeredTools.size}")
                }
                if (record.manifest.contributes.panels.isNotEmpty()) {
                    MiniTag("面板·${record.manifest.contributes.panels.size}")
                }
                if (hasError) {
                    MiniTag("已熔断", isError = true)
                }
            }
        }
        Spacer(modifier = Modifier.width(10.dp))
        Switch(
            checked = record.enabled && !record.circuitBroken,
            enabled = !busy,
            onCheckedChange = onToggle,
        )
    }
}

@Composable
private fun StatusTag(
    text: String,
    isPositive: Boolean,
) {
    val fg = if (isPositive) StatusSuccess else StatusWarning
    val bg = fg.copy(alpha = 0.14f)
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(bg, RoundedCornerShape(8.dp))
            .padding(horizontal = 6.dp, vertical = 2.dp),
    ) {
        Text(
            text = text,
            style = MiuixTheme.textStyles.footnote1.copy(fontSize = 10.5.sp, fontWeight = FontWeight.Medium),
            color = fg,
        )
    }
}

@Composable
private fun MiniTag(
    text: String,
    isError: Boolean = false,
) {
    val palette = rememberFlatChatPalette()
    val bg = if (isError) StatusError.copy(alpha = 0.14f) else palette.surfaceMuted
    val fg = if (isError) StatusError else palette.textSecondary
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(bg, RoundedCornerShape(8.dp))
            .padding(horizontal = 6.dp, vertical = 2.dp),
    ) {
        Text(
            text = text,
            style = MiuixTheme.textStyles.footnote1.copy(fontSize = 10.5.sp),
            color = fg,
        )
    }
}
