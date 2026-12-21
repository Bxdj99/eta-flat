package io.github.mangi.eta.ui.screens.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.rounded.AccessibilityNew
import androidx.compose.material.icons.rounded.AccountTree
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Autorenew
import androidx.compose.material.icons.rounded.BarChart
import androidx.compose.material.icons.rounded.BrightnessHigh
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.ChatBubble
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.Compress
import androidx.compose.material.icons.rounded.Dashboard
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.Group
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.ImportContacts
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Inventory2
import androidx.compose.material.icons.rounded.JoinLeft
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.PictureInPictureAlt
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Psychology
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.SportsBar
import androidx.compose.material.icons.rounded.SupportAgent
import androidx.compose.material.icons.rounded.SwipeUp
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material.icons.rounded.TravelExplore
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mangi.eta.BuildConfig
import io.github.mangi.eta.EtaApp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.accessibility.AccessibilityProtectionClient
import io.github.mangi.eta.agent.accessibility.AgentAccessibilityService
import io.github.mangi.eta.agent.device.RootAccess
import io.github.mangi.eta.agent.inspect.AppInspectConfig
import io.github.mangi.eta.agent.inspect.AppInspectTier
import io.github.mangi.eta.agent.voice.AssistantRoleHelper
import io.github.mangi.eta.config.PowerAssistantTarget
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.core.CrashReportStore
import io.github.mangi.eta.data.model.ExternalLinkConfirmMode
import io.github.mangi.eta.data.model.ExternalLinkPreferences
import io.github.mangi.eta.data.model.ReasoningEffort
import io.github.mangi.eta.data.model.enabledModel
import io.github.mangi.eta.data.provider.BuiltinProviders
import io.github.mangi.eta.data.repository.ProviderRepository
import io.github.mangi.eta.data.repository.RuntimeConfigRepository
import io.github.mangi.eta.data.update.AppLatestRelease
import io.github.mangi.eta.data.update.AppUpdateChecker
import io.github.mangi.eta.data.update.AppUpdateManager
import io.github.mangi.eta.ui.components.AgentRoundBudgetDialog
import io.github.mangi.eta.ui.components.AppUpdateDialog
import io.github.mangi.eta.ui.components.formatRoundBudgetSummary
import io.github.mangi.eta.data.update.EtaFlatLinks
import io.github.mangi.eta.data.update.ManualUpdateCheckResult
import io.github.mangi.eta.ui.state.EnhancementSettingsHistory
import io.github.mangi.eta.ui.components.DialogActions
import io.github.mangi.eta.ui.components.LanguagePreference
import io.github.mangi.eta.ui.components.ScaffoldPage
import io.github.mangi.eta.ui.components.chat.shell.ChatShellMode
import io.github.mangi.eta.ui.components.chat.shell.FlatCircleIconButton
import io.github.mangi.eta.ui.components.chat.shell.LocalChatShellMode
import io.github.mangi.eta.ui.components.chat.shell.rememberFlatChatPalette
import io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop
import io.github.mangi.eta.ui.model.AgentModelPickerProjector
import io.github.mangi.eta.ui.navigation.AppRoute
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.glass.GlassDropdownPreference
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.glass.SecurityStatus
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic
import androidx.compose.runtime.setValue

@Composable
private fun SettingsGroupCard(content: @Composable () -> Unit) {
    if (LocalChatShellMode.current == ChatShellMode.FlatMinimal) {
        FlatSettingsGroupCard(
            modifier = Modifier.padding(bottom = 6.dp),
        ) {
            content()
        }
    } else {
        Card(
            modifier = Modifier
                .padding(horizontal = 12.dp)
                .padding(bottom = 12.dp),
        ) {
            content()
        }
    }
}

@Composable
private fun SettingsSectionHeading(title: String) {
    if (LocalChatShellMode.current == ChatShellMode.FlatMinimal) {
        FlatSettingsSectionHeader(title = title)
    } else {
        SmallTitle(title)
    }
}

private data class SettingsRowSpec(
    val searchTexts: List<String?>,
    val content: @Composable () -> Unit,
)

private data class SettingsSectionSpec(
    val key: String,
    val title: String,
    val rows: List<SettingsRowSpec>,
)

private fun matchesSettingsQuery(query: String, texts: List<String?>): Boolean {
    val trimmed = query.trim()
    if (trimmed.isEmpty()) return true
    return texts.any { !it.isNullOrBlank() && it.contains(trimmed, ignoreCase = true) }
}

@Composable
private fun SettingsIcon(
    icon: ImageVector,
    enabled: Boolean = true,
    showBadge: Boolean = false,
) {
    Box(
        modifier = Modifier.padding(end = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(24.dp),
            tint = if (enabled) {
                MiuixTheme.colorScheme.onBackground
            } else {
                MiuixTheme.colorScheme.disabledOnSecondaryVariant
            },
        )
        if (showBadge) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(MiuixTheme.colorScheme.error, CircleShape),
            )
        }
    }
}

private data class SettingsSystemStatus(
    val accessibilityGranted: Boolean = false,
    val accessibilityProtectionEnabled: Boolean = false,
)

@Volatile
private var cachedSettingsSystemStatus: SettingsSystemStatus? = null

/**
 * 模块配置界面。
 *
 * 开关默认值由 [Prefs.Keys.BOOLEAN_DEFAULTS] 统一定义。Eta Runtime 自己消费的开关写入
 * App 本地配置；仅 Hook 消费的开关通过 RemotePreferences 提交到 LSPosed。
 */
@Composable
internal fun SettingsScreen(
    context: Context,
    onNavigate: (AppRoute) -> Unit,
    onBack: () -> Unit,
) {
    SettingsPageContent(context = context, onNavigate = onNavigate, onBack = onBack)
}

@Composable
private fun SettingsPageContent(
    context: Context,
    onNavigate: (AppRoute) -> Unit,
    onBack: () -> Unit,
) {
    val coroutineScope = rememberCoroutineScope()
    val enhancementHistory = remember(context.applicationContext) { EnhancementSettingsHistory(context) }
    var hasConnectedFramework by remember { mutableStateOf(enhancementHistory.hasConnected) }

    // 无障碍状态走异步查询，避免首帧进入设置页时在主线程触发同步 Binder IPC。
    var systemStatus by remember {
        mutableStateOf(cachedSettingsSystemStatus ?: SettingsSystemStatus())
    }
    val accessibilityGranted = systemStatus.accessibilityGranted
    val accessibilityProtectionEnabled = systemStatus.accessibilityProtectionEnabled
    var accessibilityProtectionPending by remember { mutableStateOf(false) }

    // 关于组：版本信息、双网盘更新检查、反馈通道、交流群与赞赏支持。
    val appVersionName = BuildConfig.VERSION_NAME
    val appVersionSummary = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"
    val openUrl: (String) -> Unit = { url ->
        runCatching {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }.onFailure {
            Toast.makeText(
                context.applicationContext,
                context.getString(R.string.about_open_url_failed),
                Toast.LENGTH_SHORT,
            ).show()
        }
    }
    val copyToClipboard: (String, String, String) -> Unit = { label, text, toastMsg ->
        context.getSystemService(ClipboardManager::class.java)
            ?.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(context.applicationContext, toastMsg, Toast.LENGTH_SHORT).show()
    }
    AppUpdateManager.init(context)
    val updateBadgeState by AppUpdateManager.stateFlow.collectAsStateWithLifecycle()
    val checkingUpdate = updateBadgeState.isChecking
    var availableUpdate by remember { mutableStateOf<AppLatestRelease?>(null) }
    var retainedUpdate by remember { mutableStateOf<AppLatestRelease?>(null) }
    if (availableUpdate != null) retainedUpdate = availableUpdate
    var showFeedbackDialog by remember { mutableStateOf(false) }
    var showCommunityDialog by remember { mutableStateOf(false) }
    var showDonateDialog by remember { mutableStateOf(false) }
    val checkForUpdate: () -> Unit = {
        val cachedRelease = updateBadgeState.availableRelease
        if (cachedRelease != null && AppUpdateChecker.isNewer(
                release = cachedRelease,
                currentVersionName = appVersionName,
                currentVersionCode = BuildConfig.VERSION_CODE.toLong(),
            )
        ) {
            availableUpdate = cachedRelease
        } else if (!checkingUpdate) {
            coroutineScope.launch {
                when (
                    val result = AppUpdateManager.checkManually(
                        currentVersionName = appVersionName,
                        currentVersionCode = BuildConfig.VERSION_CODE.toLong(),
                    )
                ) {
                    is ManualUpdateCheckResult.Available -> availableUpdate = result.release
                    ManualUpdateCheckResult.UpToDate -> Toast.makeText(
                        context.applicationContext,
                        context.getString(R.string.ui_update_already_latest),
                        Toast.LENGTH_SHORT,
                    ).show()
                    ManualUpdateCheckResult.Failed -> Toast.makeText(
                        context.applicationContext,
                        context.getString(R.string.ui_update_check_failed),
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        }
    }

    // Provider / Model 选中状态展示
    val initialProviders = remember { ProviderRepository.cachedProviders() }
    val initialProviderId = remember { RuntimeConfigRepository.cachedSelectedProviderId() }
    val initialModelId = remember { RuntimeConfigRepository.cachedSelectedModelId() }
    val providers by ProviderRepository.providersFlow().collectAsStateWithLifecycle(initialValue = initialProviders)
    val selectedProviderId by RuntimeConfigRepository.selectedProviderIdFlow()
        .collectAsStateWithLifecycle(initialValue = initialProviderId)
    val selectedModelId by RuntimeConfigRepository.selectedModelIdFlow()
        .collectAsStateWithLifecycle(initialValue = initialModelId)
    val selectedProvider = remember(providers, selectedProviderId) {
        providers.find { it.id == selectedProviderId }
    }
    val selectedModel = remember(selectedProvider, selectedModelId) {
        selectedProvider?.models?.find { it.id == selectedModelId }
    }
    val providerSummary = selectedProvider?.let { provider ->
        val providerDisplayName = BuiltinProviders.defaultNameRes(provider.id, provider.name)?.let { stringResource(it) } ?: provider.name
        "$providerDisplayName / ${selectedModel?.displayName ?: stringResource(R.string.settings_model_not_selected)}"
    } ?: stringResource(R.string.settings_not_configured)

    // prefs 绑定到 XposedService：service 到达时切换到 RemotePreferences（跨进程提交到
    // LSPosed 数据库）；未就绪时保持 null，UI 禁止修改。
    var prefs by remember {
        mutableStateOf(Prefs.cachedRemotePreferencesForUi(EtaApp.serviceInstance))
    }
    val agentPrefs = remember { Prefs.localAgentPreferences() }
    val pickerState = remember(providers, selectedProviderId, selectedModelId) {
        AgentModelPickerProjector.project(providers, selectedProviderId, selectedModelId)
    }
    val effectivePrimary = remember(providers, pickerState.selectedModel?.id) {
        providers.enabledModel(pickerState.selectedModel?.id)
    }
    val effectiveCapabilities = remember(effectivePrimary) {
        effectivePrimary?.let { (provider, model) ->
            RuntimeConfigRepository.reasoningCapabilities(provider, model)
        }
    }
    val effortOptions = remember(effectiveCapabilities) {
        effectiveCapabilities?.selectableEfforts
            ?.filter { it != ReasoningEffort.OFF }
            .orEmpty()
    }
    val providerDefaultLabel = stringResource(R.string.conversation_title_settings_reasoning_provider_default)
    val effortLabels = remember(effortOptions, providerDefaultLabel) {
        effortOptions.map { effort ->
            when (effort) {
                ReasoningEffort.DEFAULT -> providerDefaultLabel
                else -> effort.displayName
            }
        }
    }
    val defaultThinkingKey = Prefs.Keys.AGENT_THINKING_ENABLED
    val defaultThinkingFallback = Prefs.Keys.BOOLEAN_DEFAULTS.getValue(defaultThinkingKey)
    var defaultThinkingEnabled by remember(agentPrefs) {
        mutableStateOf(
            agentPrefs?.getBoolean(defaultThinkingKey, defaultThinkingFallback)
                ?: enhancementHistory.checked(defaultThinkingKey, defaultThinkingFallback),
        )
    }
    var savedDefaultEffort by remember(agentPrefs) {
        mutableStateOf(Prefs.defaultReasoningEffort(agentPrefs))
    }
    var roundBudget by remember(agentPrefs) {
        mutableStateOf(Prefs.roundBudget(agentPrefs))
    }
    var showRoundBudgetDialog by remember { mutableStateOf(false) }
    DisposableEffect(agentPrefs) {
        val targetPrefs = agentPrefs ?: return@DisposableEffect onDispose {}
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { changedPrefs, key ->
            when (key) {
                defaultThinkingKey -> {
                    defaultThinkingEnabled = changedPrefs.getBoolean(defaultThinkingKey, defaultThinkingFallback)
                }
                Prefs.Keys.AGENT_DEFAULT_REASONING_EFFORT -> {
                    savedDefaultEffort = Prefs.defaultReasoningEffort(changedPrefs)
                }
                Prefs.Keys.AGENT_ROUND_BUDGET_JSON -> {
                    roundBudget = Prefs.roundBudget(changedPrefs)
                }
            }
        }
        targetPrefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { targetPrefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val effectiveSelectedEffort = remember(effectiveCapabilities, savedDefaultEffort) {
        effectiveCapabilities?.normalize(savedDefaultEffort) ?: ReasoningEffort.DEFAULT
    }
    val selectedEffortIndex = remember(effortOptions, effectiveSelectedEffort) {
        effortOptions.indexOf(effectiveSelectedEffort).takeIf { it >= 0 } ?: 0
    }
    val onDefaultEffortSelect: (Int) -> Unit = { index ->
        val chosen = effortOptions.getOrNull(index)
        val targetPrefs = agentPrefs
        if (chosen != null && targetPrefs != null) {
            if (putStringSync(targetPrefs, Prefs.Keys.AGENT_DEFAULT_REASONING_EFFORT, chosen.wireValue)) {
                savedDefaultEffort = chosen
            } else {
                Toast.makeText(
                    context.applicationContext,
                    context.getString(R.string.settings_write_failed),
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }
    val defaultEffortTitle = stringResource(R.string.settings_default_reasoning_effort)
    val defaultEffortUnsupported = stringResource(R.string.conversation_title_settings_reasoning_unsupported)
    val defaultEffortEnabled = agentPrefs != null && defaultThinkingEnabled && effortOptions.size > 1
    val roundBudgetTitle = stringResource(R.string.round_budget_title)
    val roundBudgetSummary = formatRoundBudgetSummary(roundBudget)
    var powerAssistantTarget by remember(prefs) {
        mutableStateOf(prefs?.let(Prefs::powerAssistantTarget) ?: enhancementHistory.powerTarget())
    }
    val openAssistantSettings: () -> Unit = {
        if (!AssistantRoleHelper.openSystemSettings(context)) {
            Toast.makeText(context, context.getString(R.string.settings_open_assistant_failed), Toast.LENGTH_SHORT).show()
        }
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    val refreshSystemStatuses: () -> Unit = {
        coroutineScope.launch {
            val snapshot = withContext(Dispatchers.IO) {
                SettingsSystemStatus(
                    accessibilityGranted = isAgentAccessibilityEnabled(context),
                    accessibilityProtectionEnabled = AccessibilityProtectionClient.isEnabled(context),
                )
            }
            cachedSettingsSystemStatus = snapshot
            systemStatus = snapshot
        }
    }
    LaunchedEffect(Unit) {
        refreshSystemStatuses()
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                refreshSystemStatuses()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    DisposableEffect(prefs) {
        val targetPrefs = prefs ?: return@DisposableEffect onDispose {}
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { changedPrefs, key ->
            if (key == Prefs.Keys.POWER_KEY_ASSISTANT_TARGET || key == Prefs.Keys.POWER_KEY_TAKEOVER) {
                powerAssistantTarget = Prefs.powerAssistantTarget(changedPrefs)
            }
        }
        targetPrefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { targetPrefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    DisposableEffect(Unit) {
        var lastService = EtaApp.serviceInstance
        val initialCached = Prefs.cachedRemotePreferencesForUi(lastService)
        if (initialCached != null) {
            prefs = initialCached
            hasConnectedFramework = true
        }
        val listener = object : EtaApp.ServiceStateListener {
            override fun onServiceStateChanged(service: io.github.libxposed.service.XposedService?) {
                if (service === lastService && prefs != null) return
                lastService = service
                coroutineScope.launch {
                    val resolvedPrefs = withContext(Dispatchers.IO) {
                        Prefs.remotePreferencesForUi(service).also { connected ->
                            if (connected != null) {
                                enhancementHistory.captureConnected(connected)
                            }
                            Prefs.reconcileAgentPreferences(service)
                            RuntimeConfigRepository.ensureDefaults(service)
                        }
                    }
                    prefs = resolvedPrefs
                    if (resolvedPrefs != null) {
                        hasConnectedFramework = true
                    }
                }
            }
        }
        EtaApp.addServiceStateListener(listener, notifyImmediately = initialCached == null)
        onDispose { EtaApp.removeServiceStateListener(listener) }
    }
    val powerAssistantTargets = PowerAssistantTarget.entries
    val powerAssistantItems = powerAssistantTargets.map { target -> target.displayName() }
    val onPowerTargetSelect: (Int) -> Unit = { index ->
        val target = powerAssistantTargets.getOrNull(index)
        val targetPrefs = prefs
        if (target != null && targetPrefs != null) {
            if (putStringSync(
                    prefs = targetPrefs,
                    key = Prefs.Keys.POWER_KEY_ASSISTANT_TARGET,
                    value = target.persistedValue,
                )
            ) {
                powerAssistantTarget = target
                enhancementHistory.recordCommittedTarget(target)
                if (target != PowerAssistantTarget.OEM &&
                    !targetPrefs.getBoolean(Prefs.Keys.ASSISTANT_AUTO_CONFIG, false)
                ) {
                    Toast.makeText(
                        context.applicationContext,
                        context.getString(R.string.power_assistant_auto_config_hint),
                        Toast.LENGTH_LONG,
                    ).show()
                }
            } else {
                Toast.makeText(
                    context.applicationContext,
                    context.getString(R.string.settings_write_failed),
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }
    val onAccessibilityProtectionToggle: (Boolean) -> Unit = { enabled ->
        if (!accessibilityProtectionPending) {
            accessibilityProtectionPending = true
            AccessibilityProtectionClient.setEnabled(
                context = context,
                enabled = enabled,
            ) { result ->
                accessibilityProtectionPending = false
                val updated = systemStatus.copy(
                    accessibilityProtectionEnabled = result.enabled,
                    accessibilityGranted = isAgentAccessibilityEnabled(context),
                )
                cachedSettingsSystemStatus = updated
                systemStatus = updated
                val failureMessage = when (result.status) {
                    AccessibilityProtectionClient.ControlStatus.APPLIED -> null
                    AccessibilityProtectionClient.ControlStatus.UNAVAILABLE ->
                        context.getString(R.string.accessibility_protection_unavailable)
                    AccessibilityProtectionClient.ControlStatus.REJECTED ->
                        context.getString(R.string.accessibility_protection_rejected)
                }
                if (failureMessage != null) {
                    Toast.makeText(
                        context.applicationContext,
                        failureMessage,
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        }
    }

    val isFlatShell = LocalChatShellMode.current == ChatShellMode.FlatMinimal
    val flatPalette = rememberFlatChatPalette()
    var searchQuery by rememberSaveable { mutableStateOf("") }
    val flatListState = rememberLazyListState()
    val flatScope = rememberCoroutineScope()

    val updateOverlay: @Composable () -> Unit = {
        val overlayBackdrop = currentGlassOverlayBackdrop()
        val activeUpdate = availableUpdate ?: retainedUpdate
        AppUpdateDialog(
            show = availableUpdate != null,
            release = activeUpdate,
            currentVersionName = appVersionName,
            isStartupPrompt = false,
            backdrop = overlayBackdrop,
            onDismiss = { availableUpdate = null },
            onDismissFinished = { if (availableUpdate == null) retainedUpdate = null },
            onIgnoreVersion = AppUpdateManager::dismissUpdate,
            onOpenUrl = openUrl,
            onCopyPasscode = copyToClipboard,
        )

        AgentRoundBudgetDialog(
            show = showRoundBudgetDialog,
            currentBudget = roundBudget,
            backdrop = overlayBackdrop,
            onDismiss = { showRoundBudgetDialog = false },
            onSave = { updated ->
                if (Prefs.setRoundBudget(updated, EtaApp.serviceInstance)) {
                    roundBudget = updated
                    showRoundBudgetDialog = false
                } else {
                    Toast.makeText(
                        context.applicationContext,
                        context.getString(R.string.settings_write_failed),
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            },
        )

        GlassDialog(
            show = showFeedbackDialog,
            backdrop = overlayBackdrop,
            title = stringResource(R.string.ui_about_feedback_title),
            summary = stringResource(R.string.about_feedback_dialog_summary),
            onDismissRequest = { showFeedbackDialog = false },
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TextButton(
                    text = stringResource(R.string.about_feedback_txc),
                    onClick = {
                        showFeedbackDialog = false
                        openUrl(EtaFlatLinks.FEEDBACK_FORM_URL)
                    },
                    colors = ButtonDefaults.textButtonColorsPrimary(),
                    modifier = Modifier.fillMaxWidth(),
                )
                TextButton(
                    text = stringResource(R.string.about_feedback_github),
                    onClick = {
                        showFeedbackDialog = false
                        openUrl(EtaFlatLinks.ISSUES_URL)
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TextButton(
                        text = stringResource(R.string.about_feedback_copy_diag),
                        onClick = {
                            copyToClipboard(
                                "Eta Flat Diagnostics",
                                CrashReportStore.buildDiagnosticBundleText(context),
                                context.getString(R.string.about_feedback_diag_copied),
                            )
                        },
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        text = stringResource(R.string.about_feedback_share_diag),
                        onClick = {
                            val shareIntent = CrashReportStore.createShareDiagnosticIntent(context)
                            if (shareIntent != null) {
                                runCatching {
                                    context.startActivity(
                                        Intent.createChooser(
                                            shareIntent,
                                            context.getString(R.string.about_feedback_share_diag),
                                        ),
                                    )
                                }.onFailure {
                                    Toast.makeText(
                                        context.applicationContext,
                                        context.getString(R.string.crash_share_failed),
                                        Toast.LENGTH_SHORT,
                                    ).show()
                                }
                            } else {
                                Toast.makeText(
                                    context.applicationContext,
                                    context.getString(R.string.crash_share_failed),
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
                TextButton(
                    text = stringResource(R.string.action_cancel),
                    onClick = { showFeedbackDialog = false },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        GlassDialog(
            show = showCommunityDialog,
            backdrop = overlayBackdrop,
            title = "${stringResource(R.string.about_community_title)} · ${EtaFlatLinks.QQ_GROUP_NAME}",
            summary = stringResource(R.string.about_community_dialog_summary),
            onDismissRequest = { showCommunityDialog = false },
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TextButton(
                    text = stringResource(R.string.about_community_open_link),
                    onClick = {
                        showCommunityDialog = false
                        openUrl(EtaFlatLinks.QQ_GROUP_JOIN_URL)
                    },
                    colors = ButtonDefaults.textButtonColorsPrimary(),
                    modifier = Modifier.fillMaxWidth(),
                )
                TextButton(
                    text = stringResource(R.string.about_community_copy_number),
                    onClick = {
                        copyToClipboard(
                            "QQ Group",
                            EtaFlatLinks.QQ_GROUP_NUMBER,
                            context.getString(R.string.about_community_copied),
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                TextButton(
                    text = stringResource(R.string.action_cancel),
                    onClick = { showCommunityDialog = false },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        GlassDialog(
            show = showDonateDialog,
            backdrop = overlayBackdrop,
            title = stringResource(R.string.about_donate_title),
            summary = stringResource(R.string.about_donate_message),
            onDismissRequest = { showDonateDialog = false },
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(216.dp)
                        .clip(RoundedCornerShape(18.dp))
                        .background(Color.White)
                        .border(0.5.dp, Color(0xFFE5E7EB), RoundedCornerShape(18.dp))
                        .padding(10.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Image(
                        painter = painterResource(id = R.drawable.ic_donate_qr),
                        contentDescription = stringResource(R.string.about_donate_title),
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TextButton(
                        text = stringResource(R.string.action_cancel),
                        onClick = { showDonateDialog = false },
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        text = stringResource(R.string.about_donate_save_qr),
                        onClick = {
                            coroutineScope.launch {
                                val saved = withContext(Dispatchers.IO) {
                                    saveDonateQrToGallery(context.applicationContext)
                                }
                                Toast.makeText(
                                    context.applicationContext,
                                    context.getString(
                                        if (saved) R.string.about_donate_saved else R.string.about_donate_save_failed,
                                    ),
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                        },
                        colors = ButtonDefaults.textButtonColorsPrimary(),
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }

    val modelProviderTitle = stringResource(R.string.ui_model_provider_e8c7f5)
    val tokenUsageTitle = stringResource(R.string.token_usage_title)
    val tokenUsageSummary = stringResource(R.string.token_usage_settings_summary)
    val thinkingTitle = stringResource(R.string.ui_deep_thinking_enabled_by_default_c032d6)
    val autoCompactionTitle = stringResource(R.string.settings_auto_compaction)
    val conversationTitleSettingsTitle = stringResource(R.string.conversation_title_settings_title)
    val memoryTitle = stringResource(R.string.ui_memory_b55ff5)
    val skillsTitle = stringResource(R.string.route_skills)
    val pluginsTitle = stringResource(R.string.route_plugins)
    val mcpTitle = stringResource(R.string.route_mcp_servers)
    val subagentsTitle = stringResource(R.string.ui_misc_route_subagents)
    val charactersTitle = stringResource(R.string.conversation_dock_characters)
    val scheduledTasksTitle = stringResource(R.string.route_scheduled_tasks)
    val toolsListTitle = stringResource(R.string.settings_tools_list)
    val webToolsTitle = stringResource(R.string.web_tools_settings_title)
    val imageGenTitle = stringResource(R.string.image_gen_settings_title)
    val virtualDisplayTitle = stringResource(R.string.settings_virtual_display_title)
    val appInspectTitle = stringResource(R.string.app_inspect_settings_title)
    val appInspectSummary = stringResource(R.string.app_inspect_settings_row_summary)
    val linuxEnvTitle = stringResource(R.string.ui_linux_tool_environment_314d22)
    val appearanceTitle = stringResource(R.string.appearance_title)
    val speechTitle = stringResource(R.string.speech_settings_title)
    val languageTitle = stringResource(R.string.settings_language)
    val externalLinkTitle = stringResource(R.string.settings_external_link_confirm)
    val externalLinkItems = listOf(
        stringResource(R.string.link_confirm_mode_always),
        stringResource(R.string.link_confirm_mode_24h),
        stringResource(R.string.link_confirm_mode_never),
    )
    var externalLinkMode by remember {
        mutableStateOf(ExternalLinkPreferences.getMode(context))
    }
    val keepScreenOnTitle = stringResource(R.string.settings_keep_screen_on)
    val dataBackupTitle = stringResource(R.string.data_backup_title)
    val etaSystemAssistantTitle = stringResource(R.string.ui_eta_system_assistant_003e9b)
    val assistantOverlayTitle = stringResource(R.string.assistant_overlay_settings_title)
    val powerButtonTitle = stringResource(R.string.ui_long_press_the_power_button_1958d0)
    val autoSetAssistantTitle = stringResource(R.string.ui_automatically_set_default_assistant_f86963)
    val gestureBarCircleTitle = stringResource(R.string.ui_long_press_on_the_gesture_bar_triggers_a_circle_to_s_b80117)
    val doubleFingerCircleTitle = stringResource(R.string.ui_long_press_with_two_fingers_to_trigger_a_circle_sear_ab597a)
    val permissionHealthTitle = stringResource(R.string.ui_permission_health_3048bb)
    val accessibilityToolsTitle = stringResource(R.string.ui_accessibility_enhancement_tools_8fd257)
    val enforceAccessibilityTitle = stringResource(R.string.ui_enforce_accessibility_55e838)
    val capabilityEnhancementsTitle = stringResource(R.string.capability_enhancements)
    val aboutVersionTitle = stringResource(R.string.ui_about_version_title)
    val aboutUpdateTitle = stringResource(R.string.ui_about_update_title)
    val aboutUpdateChecking = stringResource(R.string.ui_about_update_checking)
    val aboutFeedbackTitle = stringResource(R.string.ui_about_feedback_title)
    val aboutGithubTitle = stringResource(R.string.about_github_star_title)
    val aboutGithubHint = stringResource(R.string.about_github_star_hint)
    val aboutUpstreamTitle = stringResource(R.string.about_upstream_title)
    val aboutUpstreamSummary = stringResource(R.string.about_upstream_summary)
    val aboutCommunityTitle = stringResource(R.string.about_community_title)
    val aboutCommunitySummary = stringResource(R.string.about_community_summary)
    val aboutDonateTitle = stringResource(R.string.about_donate_title)
    val aboutDonateSummary = stringResource(R.string.about_donate_summary)
    val selfHelpDoctorTitle = stringResource(R.string.self_help_doctor_title)
    val selfHelpDoctorSummary = stringResource(R.string.self_help_doctor_summary)

    val allSections = buildList {
        add(
            SettingsSectionSpec(
                key = "section_agent",
                title = stringResource(R.string.settings_llm_providers),
                rows = listOf(
                    SettingsRowSpec(listOf(modelProviderTitle, providerSummary)) {
                        ArrowPreference(
                            title = modelProviderTitle,
                            summary = providerSummary,
                            startAction = { SettingsIcon(Icons.Rounded.Cloud) },
                            onClick = { onNavigate(AppRoute.ModelProviders) },
                        )
                    },
                    SettingsRowSpec(listOf(tokenUsageTitle, tokenUsageSummary, "token", "统计", "用量", "监控", "cache", "tps")) {
                        ArrowPreference(
                            title = tokenUsageTitle,
                            summary = tokenUsageSummary,
                            startAction = { SettingsIcon(Icons.Rounded.BarChart) },
                            onClick = { onNavigate(AppRoute.TokenUsage) },
                        )
                    },
                    SettingsRowSpec(listOf(thinkingTitle)) {
                        SwitchPref(
                            context = context,
                            prefs = agentPrefs,
                            title = thinkingTitle,
                            key = Prefs.Keys.AGENT_THINKING_ENABLED,
                            icon = Icons.Rounded.Psychology,
                            history = enhancementHistory,
                        )
                    },
                    SettingsRowSpec(listOf(defaultEffortTitle, defaultEffortUnsupported)) {
                        if (effortOptions.size > 1) {
                            GlassDropdownPreference(
                                title = defaultEffortTitle,
                                items = effortLabels,
                                selectedIndex = selectedEffortIndex,
                                backdrop = currentGlassOverlayBackdrop(),
                                enabled = defaultEffortEnabled,
                                onSelectedIndexChange = onDefaultEffortSelect,
                                startAction = {
                                    SettingsIcon(
                                        icon = Icons.Rounded.Tune,
                                        enabled = defaultEffortEnabled,
                                    )
                                },
                            )
                        } else {
                            BasicComponent(
                                title = defaultEffortTitle,
                                summary = defaultEffortUnsupported,
                                startAction = {
                                    SettingsIcon(
                                        icon = Icons.Rounded.Tune,
                                        enabled = false,
                                    )
                                },
                                enabled = false,
                            )
                        }
                    },
                    SettingsRowSpec(
                        listOf(roundBudgetTitle, roundBudgetSummary, "轮数", "预算", "上限", "编排", "循环", "rounds", "budget", "limit"),
                    ) {
                        ArrowPreference(
                            title = roundBudgetTitle,
                            summary = roundBudgetSummary,
                            enabled = agentPrefs != null,
                            startAction = { SettingsIcon(Icons.Rounded.Autorenew, enabled = agentPrefs != null) },
                            onClick = { showRoundBudgetDialog = true },
                        )
                    },
                ),
            ),
        )
        add(
            SettingsSectionSpec(
                key = "section_conversation_memory",
                title = stringResource(R.string.settings_conversation_memory),
                rows = listOf(
                    SettingsRowSpec(listOf(autoCompactionTitle)) {
                        SwitchPref(
                            context = context,
                            prefs = agentPrefs,
                            title = autoCompactionTitle,
                            key = Prefs.Keys.AGENT_AUTO_COMPACTION_ENABLED,
                            icon = Icons.Rounded.Compress,
                            history = enhancementHistory,
                        )
                    },
                    SettingsRowSpec(listOf(conversationTitleSettingsTitle)) {
                        ArrowPreference(
                            title = conversationTitleSettingsTitle,
                            startAction = { SettingsIcon(Icons.Rounded.AutoAwesome) },
                            onClick = { onNavigate(AppRoute.ConversationTitleSettings) },
                        )
                    },
                    SettingsRowSpec(listOf(memoryTitle)) {
                        ArrowPreference(
                            title = memoryTitle,
                            startAction = { SettingsIcon(Icons.AutoMirrored.Rounded.MenuBook) },
                            onClick = { onNavigate(AppRoute.Memory) },
                        )
                    },
                ),
            ),
        )
        add(
            SettingsSectionSpec(
                key = "section_extensions",
                title = stringResource(R.string.settings_extensions),
                rows = listOf(
                    SettingsRowSpec(listOf(skillsTitle)) {
                        ArrowPreference(
                            title = skillsTitle,
                            startAction = { SettingsIcon(Icons.Rounded.ImportContacts) },
                            onClick = { onNavigate(AppRoute.Skills) },
                        )
                    },
                    SettingsRowSpec(listOf(pluginsTitle)) {
                        ArrowPreference(
                            title = pluginsTitle,
                            startAction = { SettingsIcon(Icons.Rounded.Extension) },
                            onClick = { onNavigate(AppRoute.Plugins) },
                        )
                    },
                    SettingsRowSpec(listOf(mcpTitle)) {
                        ArrowPreference(
                            title = mcpTitle,
                            startAction = { SettingsIcon(Icons.Rounded.AccountTree) },
                            onClick = { onNavigate(AppRoute.McpServers) },
                        )
                    },
                    SettingsRowSpec(listOf(subagentsTitle)) {
                        ArrowPreference(
                            title = subagentsTitle,
                            startAction = { SettingsIcon(Icons.Rounded.JoinLeft) },
                            onClick = { onNavigate(AppRoute.Subagents) },
                        )
                    },
                    SettingsRowSpec(listOf(charactersTitle)) {
                        ArrowPreference(
                            title = charactersTitle,
                            startAction = { SettingsIcon(Icons.Rounded.SportsBar) },
                            onClick = { onNavigate(AppRoute.Characters) },
                        )
                    },
                    SettingsRowSpec(listOf(scheduledTasksTitle)) {
                        ArrowPreference(
                            title = scheduledTasksTitle,
                            startAction = { SettingsIcon(Icons.Rounded.Schedule) },
                            onClick = { onNavigate(AppRoute.ScheduledTasks) },
                        )
                    },
                ),
            ),
        )
        add(
            SettingsSectionSpec(
                key = "section_tools",
                title = stringResource(R.string.ui_tool_a72ef1),
                rows = listOf(
                    SettingsRowSpec(listOf(toolsListTitle)) {
                        ArrowPreference(
                            title = toolsListTitle,
                            startAction = { SettingsIcon(Icons.Rounded.Dashboard) },
                            onClick = { onNavigate(AppRoute.Tools) },
                        )
                    },
                    SettingsRowSpec(listOf(webToolsTitle)) {
                        ArrowPreference(
                            title = webToolsTitle,
                            startAction = { SettingsIcon(Icons.Rounded.TravelExplore) },
                            onClick = { onNavigate(AppRoute.WebToolsSettings) },
                        )
                    },
                    SettingsRowSpec(listOf(imageGenTitle)) {
                        ArrowPreference(
                            title = imageGenTitle,
                            startAction = { SettingsIcon(Icons.Rounded.Image) },
                            onClick = { onNavigate(AppRoute.ImageGenSettings) },
                        )
                    },
                    SettingsRowSpec(listOf(virtualDisplayTitle)) {
                        SwitchPref(
                            context = context,
                            prefs = agentPrefs,
                            title = virtualDisplayTitle,
                            key = Prefs.Keys.AGENT_VIRTUAL_DISPLAY_ENABLED,
                            icon = Icons.Rounded.PictureInPictureAlt,
                            history = enhancementHistory,
                        )
                    },
                    SettingsRowSpec(listOf(appInspectTitle, appInspectSummary, "透视", "内存", "View", "反无障碍", "列表提取", "inspect")) {
                        AppInspectSettingsRow(
                            context = context,
                            prefs = agentPrefs,
                            title = appInspectTitle,
                            baseSummary = appInspectSummary,
                            onOpenDetail = { onNavigate(AppRoute.AppInspectSettings) },
                        )
                    },
                    SettingsRowSpec(listOf(linuxEnvTitle)) {
                        ArrowPreference(
                            title = linuxEnvTitle,
                            startAction = { SettingsIcon(Icons.Rounded.Inventory2) },
                            onClick = { onNavigate(AppRoute.LinuxEnvironment) },
                        )
                    },
                ),
            ),
        )
        add(
            SettingsSectionSpec(
                key = "section_general",
                title = stringResource(R.string.settings_general),
                rows = listOf(
                    SettingsRowSpec(listOf(appearanceTitle, "主题", "壁纸", "液态玻璃", "缩放", "启动", "新会话", "开屏建议", "快捷指令")) {
                        ArrowPreference(
                            title = appearanceTitle,
                            startAction = { SettingsIcon(Icons.Rounded.Palette) },
                            onClick = { onNavigate(AppRoute.AppearanceSettings) },
                        )
                    },
                    SettingsRowSpec(listOf(stringResource(R.string.app_icon_settings_title), "图标", "桌面", "快捷方式", "icon")) {
                        ArrowPreference(
                            title = stringResource(R.string.app_icon_settings_title),
                            startAction = { SettingsIcon(Icons.Rounded.Dashboard) },
                            onClick = { onNavigate(AppRoute.AppIconSettings) },
                        )
                    },
                    SettingsRowSpec(listOf(speechTitle)) {
                        ArrowPreference(
                            title = speechTitle,
                            startAction = { SettingsIcon(Icons.Rounded.Mic) },
                            onClick = { onNavigate(AppRoute.SpeechSettings) },
                        )
                    },
                    SettingsRowSpec(listOf(languageTitle)) {
                        LanguagePreference(
                            startAction = { SettingsIcon(Icons.Rounded.Language) },
                        )
                    },
                    SettingsRowSpec(listOf(externalLinkTitle, "scheme", "链接")) {
                        GlassDropdownPreference(
                            title = externalLinkTitle,
                            items = externalLinkItems,
                            selectedIndex = externalLinkMode.ordinal,
                            backdrop = currentGlassOverlayBackdrop(),
                            onSelectedIndexChange = { idx ->
                                ExternalLinkConfirmMode.entries.getOrNull(idx)?.let { mode ->
                                    ExternalLinkPreferences.applyMode(context, mode)
                                    externalLinkMode = mode
                                }
                            },
                            startAction = { SettingsIcon(Icons.Rounded.Link) },
                        )
                    },
                    SettingsRowSpec(listOf(keepScreenOnTitle)) {
                        SwitchPref(
                            context = context,
                            prefs = agentPrefs,
                            title = keepScreenOnTitle,
                            key = Prefs.Keys.AGENT_KEEP_SCREEN_ON_ENABLED,
                            icon = Icons.Rounded.BrightnessHigh,
                            history = enhancementHistory,
                        )
                    },
                    SettingsRowSpec(listOf(dataBackupTitle)) {
                        ArrowPreference(
                            title = dataBackupTitle,
                            startAction = { SettingsIcon(Icons.Rounded.Description) },
                            onClick = { onNavigate(AppRoute.DataBackup) },
                        )
                    },
                ),
            ),
        )
        add(
            SettingsSectionSpec(
                key = "section_assistant_takeover",
                title = stringResource(R.string.ui_system_assistant_takes_over_f46043),
                rows = buildList {
                    add(
                        SettingsRowSpec(listOf(etaSystemAssistantTitle)) {
                            ArrowPreference(
                                title = etaSystemAssistantTitle,
                                startAction = { SettingsIcon(Icons.Rounded.SupportAgent) },
                                onClick = openAssistantSettings,
                            )
                        },
                    )
                    add(
                        SettingsRowSpec(listOf(assistantOverlayTitle)) {
                            ArrowPreference(
                                title = assistantOverlayTitle,
                                startAction = { SettingsIcon(Icons.Rounded.ChatBubble) },
                                onClick = { onNavigate(AppRoute.AssistantOverlaySettings) },
                            )
                        },
                    )
                    if (prefs != null || hasConnectedFramework) {
                        add(
                            SettingsRowSpec(listOf(powerButtonTitle)) {
                                GlassDropdownPreference(
                                    title = powerButtonTitle,
                                    items = powerAssistantItems,
                                    selectedIndex = powerAssistantTargets.indexOf(powerAssistantTarget),
                                    backdrop = currentGlassOverlayBackdrop(),
                                    onSelectedIndexChange = onPowerTargetSelect,
                                    startAction = {
                                        SettingsIcon(
                                            icon = Icons.Rounded.PowerSettingsNew,
                                            enabled = prefs != null,
                                        )
                                    },
                                    enabled = prefs != null,
                                )
                            },
                        )
                        add(
                            SettingsRowSpec(listOf(autoSetAssistantTitle)) {
                                SwitchPref(
                                    context = context,
                                    prefs = prefs,
                                    title = autoSetAssistantTitle,
                                    key = Prefs.Keys.ASSISTANT_AUTO_CONFIG,
                                    icon = Icons.Rounded.Settings,
                                )
                            },
                        )
                    }
                },
            ),
        )
        if (prefs != null || hasConnectedFramework) {
            add(
                SettingsSectionSpec(
                    key = "section_circle_to_search",
                    title = stringResource(R.string.ui_search_in_one_turn_179584),
                    rows = listOf(
                        SettingsRowSpec(listOf(gestureBarCircleTitle)) {
                            SwitchPref(
                                context = context,
                                prefs = prefs,
                                title = gestureBarCircleTitle,
                                key = Prefs.Keys.GESTURE_BAR_CIRCLE_TO_SEARCH,
                                icon = Icons.Rounded.SwipeUp,
                            )
                        },
                        SettingsRowSpec(listOf(doubleFingerCircleTitle)) {
                            SwitchPref(
                                context = context,
                                prefs = prefs,
                                title = doubleFingerCircleTitle,
                                key = Prefs.Keys.DOUBLE_FINGER_CIRCLE_TO_SEARCH,
                                icon = Icons.Rounded.TouchApp,
                            )
                        },
                    ),
                ),
            )
        }
        add(
            SettingsSectionSpec(
                key = "section_permissions",
                title = stringResource(R.string.settings_permissions_enhancements),
                rows = buildList {
                    add(
                        SettingsRowSpec(listOf(permissionHealthTitle)) {
                            ArrowPreference(
                                title = permissionHealthTitle,
                                startAction = { SettingsIcon(MiuixIcons.Glass.SecurityStatus) },
                                onClick = { onNavigate(AppRoute.Permissions) },
                            )
                        },
                    )
                    add(
                        SettingsRowSpec(listOf(accessibilityToolsTitle)) {
                            ArrowPreference(
                                title = accessibilityToolsTitle,
                                startAction = { SettingsIcon(Icons.Rounded.AccessibilityNew) },
                                endActions = {
                                    val enabled = accessibilityGranted || AgentAccessibilityService.isAvailable()
                                    Text(
                                        text = stringResource(
                                            if (enabled) R.string.status_enabled else R.string.status_disabled,
                                        ),
                                        fontSize = MiuixTheme.textStyles.body2.fontSize,
                                        color = if (enabled) {
                                            MiuixTheme.colorScheme.onSurfaceVariantActions
                                        } else {
                                            MiuixTheme.colorScheme.primary
                                        },
                                    )
                                },
                                onClick = {
                                    runCatching {
                                        context.startActivity(
                                            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS),
                                        )
                                    }
                                },
                            )
                        },
                    )
                    if (prefs != null || hasConnectedFramework) {
                        add(
                            SettingsRowSpec(listOf(enforceAccessibilityTitle)) {
                                SwitchPreference(
                                    title = enforceAccessibilityTitle,
                                    checked = accessibilityProtectionEnabled,
                                    onCheckedChange = onAccessibilityProtectionToggle,
                                    startAction = {
                                        SettingsIcon(
                                            icon = Icons.Rounded.Lock,
                                            enabled = prefs != null && !accessibilityProtectionPending,
                                        )
                                    },
                                    enabled = prefs != null && !accessibilityProtectionPending,
                                )
                            },
                        )
                    }
                    add(
                        SettingsRowSpec(listOf(capabilityEnhancementsTitle)) {
                            ArrowPreference(
                                title = capabilityEnhancementsTitle,
                                startAction = { SettingsIcon(Icons.Rounded.Security) },
                                onClick = { onNavigate(AppRoute.SystemEnhance) },
                            )
                        },
                    )
                },
            ),
        )
        add(
            SettingsSectionSpec(
                key = "section_about",
                title = stringResource(R.string.ui_about_bed172),
                rows = listOf(
                    SettingsRowSpec(
                        listOf(
                            selfHelpDoctorTitle,
                            selfHelpDoctorSummary,
                            "排障", "自检", "急救", "故障", "修复", "doctor", "bug", "崩溃", "purge",
                        ),
                    ) {
                        ArrowPreference(
                            title = selfHelpDoctorTitle,
                            summary = selfHelpDoctorSummary,
                            startAction = { SettingsIcon(Icons.Rounded.Build) },
                            onClick = { onNavigate(AppRoute.SelfHelpDoctor) },
                        )
                    },
                    SettingsRowSpec(listOf(aboutVersionTitle, appVersionSummary)) {
                        BasicComponent(
                            title = aboutVersionTitle,
                            summary = appVersionSummary,
                            startAction = { SettingsIcon(Icons.Rounded.Info) },
                        )
                    },
                    SettingsRowSpec(listOf(aboutUpdateTitle, aboutUpdateChecking)) {
                        val badgeRelease = updateBadgeState.availableRelease
                        ArrowPreference(
                            title = aboutUpdateTitle,
                            summary = when {
                                checkingUpdate -> aboutUpdateChecking
                                badgeRelease != null -> stringResource(R.string.ui_update_badge_new_version, badgeRelease.version)
                                else -> null
                            },
                            startAction = {
                                SettingsIcon(
                                    icon = Icons.Rounded.SystemUpdate,
                                    enabled = !checkingUpdate,
                                    showBadge = updateBadgeState.showBadge,
                                )
                            },
                            enabled = !checkingUpdate,
                            onClick = checkForUpdate,
                        )
                    },
                    SettingsRowSpec(listOf(aboutFeedbackTitle, "GitHub", "兔小巢", "日志", "反馈")) {
                        ArrowPreference(
                            title = aboutFeedbackTitle,
                            startAction = { SettingsIcon(Icons.Rounded.BugReport) },
                            onClick = { showFeedbackDialog = true },
                        )
                    },
                    SettingsRowSpec(listOf(aboutCommunityTitle, aboutCommunitySummary, EtaFlatLinks.QQ_GROUP_NUMBER)) {
                        ArrowPreference(
                            title = aboutCommunityTitle,
                            summary = aboutCommunitySummary,
                            startAction = { SettingsIcon(Icons.Rounded.Group) },
                            onClick = { showCommunityDialog = true },
                        )
                    },
                    SettingsRowSpec(listOf(aboutGithubTitle, aboutGithubHint)) {
                        ArrowPreference(
                            title = aboutGithubTitle,
                            summary = aboutGithubHint,
                            startAction = { SettingsIcon(Icons.Rounded.Code) },
                            onClick = { openUrl(EtaFlatLinks.REPO_URL) },
                        )
                    },
                    SettingsRowSpec(listOf(aboutUpstreamTitle, aboutUpstreamSummary)) {
                        ArrowPreference(
                            title = aboutUpstreamTitle,
                            summary = aboutUpstreamSummary,
                            startAction = { SettingsIcon(Icons.Rounded.AutoAwesome) },
                            onClick = { openUrl(EtaFlatLinks.UPSTREAM_REPO_URL) },
                        )
                    },
                    SettingsRowSpec(listOf(aboutDonateTitle, aboutDonateSummary, "赞赏", "苏傩")) {
                        ArrowPreference(
                            title = aboutDonateTitle,
                            summary = aboutDonateSummary,
                            startAction = { SettingsIcon(Icons.Rounded.Favorite) },
                            onClick = { showDonateDialog = true },
                        )
                    },
                ),
            ),
        )
    }

    val activeQuery = if (isFlatShell) searchQuery.trim() else ""
    val visibleSections = if (activeQuery.isEmpty()) {
        allSections
    } else {
        allSections.mapNotNull { section ->
            if (matchesSettingsQuery(activeQuery, listOf(section.title))) {
                section
            } else {
                val matchedRows = section.rows.filter { row ->
                    matchesSettingsQuery(activeQuery, row.searchTexts)
                }
                if (matchedRows.isEmpty()) null else section.copy(rows = matchedRows)
            }
        }
    }

    val renderVisibleSections: LazyListScope.() -> Unit = {
        if (isFlatShell && visibleSections.isEmpty()) {
            item(key = "settings_search_empty") {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp, vertical = 64.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = stringResource(R.string.flat_settings_search_empty),
                        style = MiuixTheme.textStyles.body2,
                        color = flatPalette.textSecondary,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        } else {
            visibleSections.forEach { section ->
                item(key = "${section.key}_title") {
                    SettingsSectionHeading(section.title)
                }
                item(key = section.key) {
                    SettingsGroupCard {
                        section.rows.forEach { row ->
                            row.content()
                        }
                    }
                }
            }
        }
    }

    if (isFlatShell) {
        val canvasColor = if (flatPalette.isDark) Color(0xFF0E0F12) else Color(0xFFF6F7F9)
        val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(canvasColor),
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                FlatSettingsTopBar(
                    title = stringResource(R.string.ui_set_up_7debf9),
                    onBack = onBack,
                    trailingButton = {
                        FlatCircleIconButton(
                            onClick = {
                                searchQuery = ""
                                flatScope.launch {
                                    val count = flatListState.layoutInfo.totalItemsCount
                                    if (count > 0) {
                                        flatListState.animateScrollToItem(count - 1)
                                    }
                                }
                            },
                            size = 38.dp,
                            contentDescription = stringResource(R.string.flat_settings_about_menu),
                            palette = flatPalette,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Info,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                                tint = flatPalette.textPrimary,
                            )
                        }
                    },
                )
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                ) {
                    LazyColumn(
                        state = flatListState,
                        modifier = Modifier
                            .fillMaxSize()
                            .windowInsetsPadding(
                                WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal),
                            )
                            .scrollEndHaptic()
                            .overScrollVertical(),
                        contentPadding = PaddingValues(top = 6.dp, bottom = navBottom + 92.dp),
                        overscrollEffect = null,
                        content = renderVisibleSections,
                    )
                    FlatSettingsFloatingSearchBar(
                        query = searchQuery,
                        onQueryChange = { searchQuery = it },
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .windowInsetsPadding(WindowInsets.ime.exclude(WindowInsets.navigationBars)),
                    )
                }
            }
            updateOverlay()
        }
    } else {
        ScaffoldPage(
            title = stringResource(R.string.ui_set_up_7debf9),
            onBack = onBack,
            overlay = updateOverlay,
            content = renderVisibleSections,
        )
    }
}

@Composable
private fun SwitchPref(
    context: Context,
    prefs: SharedPreferences?,
    title: String,
    summary: String? = null,
    key: String,
    icon: ImageVector,
    history: EnhancementSettingsHistory = remember(context.applicationContext) {
        EnhancementSettingsHistory(context)
    },
) {
    val enabled = prefs != null
    val default = Prefs.Keys.BOOLEAN_DEFAULTS[key] ?: true
    var checked by remember(prefs, key) {
        mutableStateOf(prefs?.getBoolean(key, default) ?: history.checked(key, default))
    }
    DisposableEffect(prefs, key) {
        val targetPrefs = prefs ?: return@DisposableEffect onDispose {}
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { changedPrefs, changedKey ->
            if (changedKey == key) {
                checked = changedPrefs.getBoolean(key, default)
            }
        }
        targetPrefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { targetPrefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val onToggle: (Boolean) -> Unit = { value ->
        val targetPrefs = prefs
        if (targetPrefs != null) {
            if (putBooleanSync(targetPrefs, key, value)) {
                checked = value
                history.recordCommittedBoolean(key, value)
                if (key in Prefs.Keys.LOCAL_AGENT_KEYS) {
                    Prefs.reconcileAgentPreferences(EtaApp.serviceInstance)
                }
            } else {
                Toast.makeText(
                    context.applicationContext,
                    context.getString(R.string.settings_write_failed),
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    SwitchPreference(
        title = title,
        summary = summary,
        checked = checked,
        onCheckedChange = onToggle,
        startAction = {
            SettingsIcon(icon = icon, enabled = enabled)
        },
        enabled = enabled,
    )
}

@Composable
private fun AppInspectSettingsRow(
    context: Context,
    prefs: SharedPreferences?,
    title: String,
    baseSummary: String,
    onOpenDetail: () -> Unit,
) {
    val rootState by RootAccess.state.collectAsStateWithLifecycle()
    var cfg by remember(prefs) {
        mutableStateOf(AppInspectConfig.fromPreferences(prefs))
    }
    DisposableEffect(prefs) {
        val targetPrefs = prefs ?: return@DisposableEffect onDispose {}
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { changedPrefs, _ ->
            cfg = AppInspectConfig.fromPreferences(changedPrefs)
        }
        targetPrefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { targetPrefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val effectiveSummary = if (cfg.enabled && cfg.effectiveTier == AppInspectTier.ADVANCED) {
        stringResource(R.string.app_inspect_settings_row_summary_advanced, baseSummary)
    } else {
        baseSummary
    }
    BasicComponent(
        title = title,
        summary = effectiveSummary,
        startAction = {
            SettingsIcon(icon = Icons.Rounded.Security, enabled = prefs != null)
        },
        endActions = {
            Switch(
                checked = cfg.enabled,
                onCheckedChange = { checked ->
                    val target = prefs ?: return@Switch
                    if (checked && !rootState.isGranted) {
                        Toast.makeText(
                            context.applicationContext,
                            context.getString(R.string.app_inspect_root_required_toast),
                            Toast.LENGTH_SHORT,
                        ).show()
                        return@Switch
                    }
                    if (putBooleanSync(target, Prefs.Keys.AGENT_APP_INSPECT_ENABLED, checked)) {
                        cfg = cfg.copy(enabled = checked)
                        Prefs.reconcileAgentPreferences(EtaApp.serviceInstance)
                    } else {
                        Toast.makeText(
                            context.applicationContext,
                            context.getString(R.string.settings_write_failed),
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                },
                enabled = prefs != null,
            )
        },
        onClick = onOpenDetail,
        enabled = prefs != null,
    )
}

private fun putBooleanSync(
    prefs: SharedPreferences,
    key: String,
    value: Boolean,
): Boolean =
    runCatching { prefs.edit().putBoolean(key, value).commit() }.getOrDefault(false)

private fun putStringSync(
    prefs: SharedPreferences,
    key: String,
    value: String,
): Boolean =
    runCatching { prefs.edit().putString(key, value).commit() }.getOrDefault(false)

@Composable
private fun PowerAssistantTarget.displayName(): String =
    when (this) {
        PowerAssistantTarget.OEM -> stringResource(R.string.power_assistant_system_default)
        PowerAssistantTarget.GEMINI -> "Gemini"
        PowerAssistantTarget.ETA -> "Eta"
    }

private fun isAgentAccessibilityEnabled(context: Context): Boolean {
    val expected = ComponentName(
        context,
        AgentAccessibilityService::class.java,
    ).flattenToString()
    val enabledServices = Settings.Secure.getString(
        context.contentResolver,
        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
    ).orEmpty()
    return enabledServices.split(':').any { it.equals(expected, ignoreCase = true) }
}

private fun saveDonateQrToGallery(context: Context): Boolean = runCatching {
    val bitmap = BitmapFactory.decodeResource(context.resources, R.drawable.ic_donate_qr) ?: return false
    val values = ContentValues().apply {
        put(MediaStore.Images.Media.DISPLAY_NAME, "eta_flat_donate_qr.jpg")
        put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
        put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/EtaFlat")
        put(MediaStore.Images.Media.IS_PENDING, 1)
    }
    val resolver = context.contentResolver
    val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return false
    try {
        resolver.openOutputStream(uri)?.use { out ->
            check(bitmap.compress(Bitmap.CompressFormat.JPEG, 95, out))
        } ?: return false
        values.clear()
        values.put(MediaStore.Images.Media.IS_PENDING, 0)
        resolver.update(uri, values, null, null)
        true
    } catch (t: Throwable) {
        resolver.delete(uri, null, null)
        throw t
    } finally {
        bitmap.recycle()
    }
}.getOrDefault(false)
