package io.github.mangi.eta.ui.screens.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.eta.R
import io.github.mangi.eta.data.model.AppearanceAccentColor
import io.github.mangi.eta.data.model.AppearancePaletteStyle
import io.github.mangi.eta.data.model.AppearanceSettings
import io.github.mangi.eta.data.model.AppearanceThemeMode
import io.github.mangi.eta.data.model.ChatBackgroundSettings
import io.github.mangi.eta.data.model.ChatBackgroundType
import io.github.mangi.eta.data.model.ChatChromeStyle
import io.github.mangi.eta.data.model.CustomQuickPrompt
import io.github.mangi.eta.data.model.DEFAULT_INTERFACE_SCALE
import io.github.mangi.eta.data.model.EmptyStateSuggestionMode
import io.github.mangi.eta.data.model.MAX_INTERFACE_SCALE
import io.github.mangi.eta.data.model.MIN_INTERFACE_SCALE
import io.github.mangi.eta.data.model.StartupConversationMode
import io.github.mangi.eta.data.model.normalizeInterfaceScale
import io.github.mangi.eta.data.repository.AppearanceSettingsRepository
import io.github.mangi.eta.ui.app.LocalAppearanceSettings
import io.github.mangi.eta.ui.components.DialogActions
import io.github.mangi.eta.ui.components.ScaffoldPage
import io.github.mangi.eta.ui.components.chat.shell.ChatBackgroundStorage
import io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop
import java.util.UUID
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.glass.GlassDropdownPreference
import top.yukonga.miuix.kmp.glass.GlassTextField
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun AppearanceSettingsScreen(
    onBack: () -> Unit,
    onOpenAppIconSettings: () -> Unit = {},
) {
    val context = LocalContext.current
    val appearance = LocalAppearanceSettings.current
    val coroutineScope = rememberCoroutineScope()

    fun update(transform: (AppearanceSettings) -> AppearanceSettings) {
        coroutineScope.launch {
            AppearanceSettingsRepository.update(transform)
        }
    }

    val wallpaperPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia(),
    ) { uri ->
        if (uri != null) {
            coroutineScope.launch {
                val importedPath = ChatBackgroundStorage.importWallpaper(context, uri)
                if (!importedPath.isNullOrBlank()) {
                    AppearanceSettingsRepository.update { current ->
                        val switchingIntoImage = current.chatBackground.type != ChatBackgroundType.CUSTOM_IMAGE
                        current.copy(
                            chatBackground = current.chatBackground.copy(
                                type = ChatBackgroundType.CUSTOM_IMAGE,
                                customImagePath = importedPath,
                                blurDp = if (switchingIntoImage) 6f else current.chatBackground.blurDp,
                                dimAlpha = if (switchingIntoImage) 0.22f else current.chatBackground.dimAlpha,
                                surfaceStyle = if (switchingIntoImage) {
                                    io.github.mangi.eta.data.model.ChatMessageSurfaceStyle.TRANSLUCENT_CARD
                                } else {
                                    current.chatBackground.surfaceStyle
                                },
                                cardAlpha = if (switchingIntoImage) 0.82f else current.chatBackground.cardAlpha,
                            ),
                        )
                    }
                }
            }
        }
    }

    val themeModes = AppearanceThemeMode.entries
    val themeModeLabels = listOf(
        stringResource(R.string.appearance_theme_system),
        stringResource(R.string.appearance_theme_light),
        stringResource(R.string.appearance_theme_dark),
    )
    val paletteStyles = AppearancePaletteStyle.entries
    val paletteLabels = listOf(
        stringResource(R.string.appearance_palette_tonal_spot),
        stringResource(R.string.appearance_palette_neutral),
        stringResource(R.string.appearance_palette_vibrant),
        stringResource(R.string.appearance_palette_expressive),
        stringResource(R.string.appearance_palette_rainbow),
        stringResource(R.string.appearance_palette_fruit_salad),
        stringResource(R.string.appearance_palette_monochrome),
        stringResource(R.string.appearance_palette_fidelity),
        stringResource(R.string.appearance_palette_content),
        stringResource(R.string.appearance_palette_cmf),
    )
    val accentColors = AppearanceAccentColor.entries
    val accentLabels = listOf(
        stringResource(R.string.appearance_accent_system),
        stringResource(R.string.appearance_accent_blue),
        stringResource(R.string.appearance_accent_purple),
        stringResource(R.string.appearance_accent_pink),
        stringResource(R.string.appearance_accent_red),
        stringResource(R.string.appearance_accent_orange),
        stringResource(R.string.appearance_accent_yellow),
        stringResource(R.string.appearance_accent_green),
        stringResource(R.string.appearance_accent_teal),
    )
    val startupModes = StartupConversationMode.entries
    val startupModeLabels = listOf(
        stringResource(R.string.appearance_startup_last_conversation),
        stringResource(R.string.appearance_startup_new_conversation),
    )
    val suggestionModes = EmptyStateSuggestionMode.entries
    val suggestionModeLabels = listOf(
        stringResource(R.string.appearance_empty_suggestions_smart),
        stringResource(R.string.appearance_empty_suggestions_custom),
        stringResource(R.string.appearance_empty_suggestions_hidden),
    )
    var editingPrompt by remember { mutableStateOf<CustomQuickPrompt?>(null) }
    var showPromptEditor by remember { mutableStateOf(false) }

    ScaffoldPage(
        title = stringResource(R.string.appearance_title),
        onBack = onBack,
    ) {
        item(key = "appearance_color") {
            val backdrop = currentGlassOverlayBackdrop()
            SmallTitle(text = stringResource(R.string.appearance_group_color))
            Card(
                modifier = Modifier
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 12.dp),
            ) {
                GlassDropdownPreference(
                    title = stringResource(R.string.appearance_theme_mode),
                    items = themeModeLabels,
                    selectedIndex = appearance.themeMode.ordinal,
                    backdrop = backdrop,
                    onSelectedIndexChange = { index ->
                        themeModes.getOrNull(index)?.let { mode ->
                            update { current -> current.copy(themeMode = mode) }
                        }
                    },
                )
                SwitchPreference(
                    title = stringResource(R.string.appearance_monet),
                    checked = appearance.monetEnabled,
                    onCheckedChange = { enabled ->
                        update { current -> current.copy(monetEnabled = enabled) }
                    },
                )
                AnimatedVisibility(
                    visible = appearance.monetEnabled,
                    enter = expandVertically(expandFrom = Alignment.Top) + fadeIn(),
                    exit = shrinkVertically(shrinkTowards = Alignment.Top) + fadeOut(),
                ) {
                    Column {
                        GlassDropdownPreference(
                            title = stringResource(R.string.appearance_palette_style),
                            items = paletteLabels,
                            selectedIndex = appearance.paletteStyle.ordinal,
                            backdrop = backdrop,
                            onSelectedIndexChange = { index ->
                                paletteStyles.getOrNull(index)?.let { style ->
                                    update { current -> current.copy(paletteStyle = style) }
                                }
                            },
                        )
                        GlassDropdownPreference(
                            title = stringResource(R.string.appearance_accent_color),
                            items = accentLabels,
                            selectedIndex = appearance.accentColor.ordinal,
                            backdrop = backdrop,
                            onSelectedIndexChange = { index ->
                                accentColors.getOrNull(index)?.let { accent ->
                                    update { current -> current.copy(accentColor = accent) }
                                }
                            },
                        )
                        SwitchPreference(
                            title = stringResource(R.string.appearance_pure_black),
                            checked = appearance.pureBlackEnabled,
                            onCheckedChange = { enabled ->
                                update { current -> current.copy(pureBlackEnabled = enabled) }
                            },
                        )
                    }
                }
            }
        }

        item(key = "appearance_chat_background") {
            ChatBackgroundSettingsSection(
                settings = appearance.chatBackground,
                hasCustomWallpaper = !appearance.chatBackground.customImagePath.isNullOrBlank(),
                onUpdate = { transformBg ->
                    update { current ->
                        current.copy(chatBackground = transformBg(current.chatBackground))
                    }
                },
                onPickCustomWallpaper = {
                    wallpaperPicker.launch(
                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                    )
                },
                onResetDefault = {
                    coroutineScope.launch {
                        ChatBackgroundStorage.clearCustomWallpaper(context)
                        AppearanceSettingsRepository.update { current ->
                            current.copy(chatBackground = ChatBackgroundSettings())
                        }
                    }
                },
            )
        }

        item(key = "appearance_interface") {
            SmallTitle(text = stringResource(R.string.appearance_group_interface))
            Card(
                modifier = Modifier
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 12.dp),
            ) {
                SwitchPreference(
                    title = stringResource(R.string.appearance_swipe_dismiss),
                    checked = appearance.swipeDismissEnabled,
                    onCheckedChange = { enabled ->
                        update { current -> current.copy(swipeDismissEnabled = enabled) }
                    },
                )
                SwitchPreference(
                    title = stringResource(R.string.appearance_predictive_back),
                    checked = appearance.predictiveBackEnabled,
                    onCheckedChange = { enabled ->
                        update { current -> current.copy(predictiveBackEnabled = enabled) }
                    },
                )
                SwitchPreference(
                    title = stringResource(R.string.appearance_show_message_timestamp),
                    summary = stringResource(R.string.appearance_show_message_timestamp_summary),
                    checked = appearance.showMessageTimestamp,
                    onCheckedChange = { enabled ->
                        update { current -> current.copy(showMessageTimestamp = enabled) }
                    },
                )
                SwitchPreference(
                    title = stringResource(R.string.appearance_enter_to_send),
                    summary = stringResource(R.string.appearance_enter_to_send_summary),
                    checked = appearance.enterToSendEnabled,
                    onCheckedChange = { enabled ->
                        update { current -> current.copy(enterToSendEnabled = enabled) }
                    },
                )
                GlassDropdownPreference(
                    title = stringResource(R.string.appearance_startup_conversation_mode),
                    summary = stringResource(R.string.appearance_startup_conversation_mode_summary),
                    items = startupModeLabels,
                    selectedIndex = appearance.startupConversationMode.ordinal,
                    backdrop = currentGlassOverlayBackdrop(),
                    onSelectedIndexChange = { idx ->
                        startupModes.getOrNull(idx)?.let { mode ->
                            update { current -> current.copy(startupConversationMode = mode) }
                        }
                    },
                )
                if (isRuntimeShaderSupported()) {
                    SwitchPreference(
                        title = stringResource(R.string.appearance_liquid_glass_chrome),
                        summary = stringResource(R.string.appearance_liquid_glass_chrome_summary),
                        checked = appearance.chatChromeStyle == ChatChromeStyle.LIQUID_GLASS,
                        onCheckedChange = { enabled ->
                            update { current ->
                                current.copy(
                                    chatChromeStyle = if (enabled) {
                                        ChatChromeStyle.LIQUID_GLASS
                                    } else {
                                        ChatChromeStyle.FLAT_MINIMAL
                                    },
                                )
                            }
                        },
                    )
                    SwitchPreference(
                        title = stringResource(R.string.appearance_progressive_blur),
                        summary = stringResource(R.string.appearance_progressive_blur_summary),
                        checked = appearance.progressiveBlurEnabled,
                        onCheckedChange = { enabled ->
                            update { current -> current.copy(progressiveBlurEnabled = enabled) }
                        },
                    )
                }
                InterfaceScalePreferenceItem(
                    scale = appearance.interfaceScale,
                    onCommitScale = { nextScale ->
                        update { current ->
                            current.copy(interfaceScale = nextScale).normalized()
                        }
                    },
                )
                ArrowPreference(
                    title = stringResource(R.string.app_icon_settings_title),
                    summary = stringResource(R.string.app_icon_entry_summary),
                    onClick = onOpenAppIconSettings,
                )
            }
        }

        item(key = "appearance_empty_suggestions") {
            val backdrop = currentGlassOverlayBackdrop()
            SmallTitle(text = stringResource(R.string.appearance_group_empty_suggestions))
            Card(
                modifier = Modifier
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 12.dp),
            ) {
                GlassDropdownPreference(
                    title = stringResource(R.string.appearance_empty_suggestions_mode),
                    summary = stringResource(R.string.appearance_empty_suggestions_mode_summary),
                    items = suggestionModeLabels,
                    selectedIndex = appearance.emptyStateSuggestionMode.ordinal,
                    backdrop = backdrop,
                    onSelectedIndexChange = { idx ->
                        suggestionModes.getOrNull(idx)?.let { mode ->
                            update { current -> current.copy(emptyStateSuggestionMode = mode) }
                        }
                    },
                )
                AnimatedVisibility(
                    visible = appearance.emptyStateSuggestionMode == EmptyStateSuggestionMode.HIDDEN,
                    enter = expandVertically(expandFrom = Alignment.Top) + fadeIn(),
                    exit = shrinkVertically(shrinkTowards = Alignment.Top) + fadeOut(),
                ) {
                    SwitchPreference(
                        title = stringResource(R.string.appearance_hide_empty_greeting),
                        summary = stringResource(R.string.appearance_hide_empty_greeting_summary),
                        checked = appearance.hideEmptyStateGreeting,
                        onCheckedChange = { enabled ->
                            update { current -> current.copy(hideEmptyStateGreeting = enabled) }
                        },
                    )
                }
                AnimatedVisibility(
                    visible = appearance.emptyStateSuggestionMode == EmptyStateSuggestionMode.CUSTOM,
                    enter = expandVertically(expandFrom = Alignment.Top) + fadeIn(),
                    exit = shrinkVertically(shrinkTowards = Alignment.Top) + fadeOut(),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        appearance.customQuickPrompts.forEach { item ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(MiuixTheme.colorScheme.onSurface.copy(alpha = 0.04f))
                                    .clickable {
                                        editingPrompt = item
                                        showPromptEditor = true
                                    }
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = item.title,
                                        style = MiuixTheme.textStyles.body2.copy(fontWeight = FontWeight.Medium),
                                        color = MiuixTheme.colorScheme.onSurface,
                                    )
                                    Text(
                                        text = item.prompt,
                                        style = MiuixTheme.textStyles.footnote1,
                                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                        maxLines = 1,
                                    )
                                }
                                Icon(
                                    imageVector = Icons.Rounded.Edit,
                                    contentDescription = null,
                                    modifier = Modifier.size(17.dp),
                                    tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                )
                                Box(
                                    modifier = Modifier
                                        .size(28.dp)
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable {
                                            update { current ->
                                                current.copy(
                                                    customQuickPrompts = current.customQuickPrompts.filterNot { it.id == item.id },
                                                )
                                            }
                                        },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.DeleteOutline,
                                        contentDescription = stringResource(R.string.action_delete),
                                        modifier = Modifier.size(18.dp),
                                        tint = MiuixTheme.colorScheme.error,
                                    )
                                }
                            }
                        }
                        if (appearance.customQuickPrompts.size < 6) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(MiuixTheme.colorScheme.primary.copy(alpha = 0.10f))
                                    .clickable {
                                        editingPrompt = null
                                        showPromptEditor = true
                                    }
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.Center,
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Add,
                                    contentDescription = null,
                                    modifier = Modifier.size(17.dp),
                                    tint = MiuixTheme.colorScheme.primary,
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = stringResource(
                                        R.string.appearance_custom_prompt_add,
                                        appearance.customQuickPrompts.size,
                                    ),
                                    style = MiuixTheme.textStyles.body2.copy(fontWeight = FontWeight.Medium),
                                    color = MiuixTheme.colorScheme.primary,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    val titleState = remember(showPromptEditor, editingPrompt?.id) {
        TextFieldState(editingPrompt?.title.orEmpty())
    }
    val promptState = remember(showPromptEditor, editingPrompt?.id) {
        TextFieldState(editingPrompt?.prompt.orEmpty())
    }
    var sendImmediately by remember(showPromptEditor, editingPrompt?.id) {
        mutableStateOf(editingPrompt?.sendImmediately ?: false)
    }
    GlassDialog(
        show = showPromptEditor,
        backdrop = currentGlassOverlayBackdrop(),
        title = stringResource(
            if (editingPrompt == null) R.string.appearance_custom_prompt_new_title
            else R.string.appearance_custom_prompt_edit_title,
        ),
        onDismissRequest = { showPromptEditor = false },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            GlassTextField(
                state = titleState,
                lineLimits = TextFieldLineLimits.SingleLine,
                label = stringResource(R.string.appearance_custom_prompt_title_hint),
                modifier = Modifier.fillMaxWidth(),
            )
            GlassTextField(
                state = promptState,
                lineLimits = TextFieldLineLimits.MultiLine(minHeightInLines = 2, maxHeightInLines = 5),
                label = stringResource(R.string.appearance_custom_prompt_body_hint),
                modifier = Modifier.fillMaxWidth(),
            )
            SwitchPreference(
                title = stringResource(R.string.appearance_custom_prompt_send_immediately),
                summary = stringResource(R.string.appearance_custom_prompt_send_immediately_summary),
                checked = sendImmediately,
                onCheckedChange = { sendImmediately = it },
            )
            DialogActions(
                confirmText = stringResource(R.string.action_save),
                confirmEnabled = titleState.text.isNotBlank() && promptState.text.isNotBlank(),
                onCancel = { showPromptEditor = false },
                onConfirm = {
                    val cleanTitle = titleState.text.toString().trim()
                    val cleanPrompt = promptState.text.toString().trim()
                    if (cleanTitle.isNotEmpty() && cleanPrompt.isNotEmpty()) {
                        val existing = editingPrompt
                        update { current ->
                            val nextList = if (existing == null) {
                                current.customQuickPrompts + CustomQuickPrompt(
                                    id = UUID.randomUUID().toString(),
                                    title = cleanTitle,
                                    prompt = cleanPrompt,
                                    sendImmediately = sendImmediately,
                                )
                            } else {
                                current.customQuickPrompts.map {
                                    if (it.id == existing.id) {
                                        it.copy(
                                            title = cleanTitle,
                                            prompt = cleanPrompt,
                                            sendImmediately = sendImmediately,
                                        )
                                    } else {
                                        it
                                    }
                                }
                            }
                            current.copy(customQuickPrompts = nextList)
                        }
                    }
                    showPromptEditor = false
                },
            )
        }
    }
}

private val InterfaceScalePresets = floatArrayOf(0.85f, 0.95f, 1.0f, 1.10f)

@Composable
private fun InterfaceScalePreferenceItem(
    scale: Float,
    onCommitScale: (Float) -> Unit,
) {
    val persistedScale = normalizeInterfaceScale(scale)
    var draftScale by remember { mutableFloatStateOf(persistedScale) }
    LaunchedEffect(persistedScale) {
        draftScale = persistedScale
    }

    val latestPersistedScale by rememberUpdatedState(persistedScale)
    val currentCommit by rememberUpdatedState(onCommitScale)
    val isDark = MiuixTheme.colorScheme.background.luminance() < 0.5f
    val primary = MiuixTheme.colorScheme.primary
    val secondaryInk = MiuixTheme.colorScheme.onSurfaceVariantSummary
    val primaryInk = MiuixTheme.colorScheme.onSurface
    val trackBg = if (isDark) Color.White.copy(alpha = 0.16f) else Color.Black.copy(alpha = 0.10f)
    val knobCore = if (isDark) Color(0xFF1E1F22) else Color.White
    val density = LocalDensity.current
    val trackHeight = with(density) { 5.dp.toPx() }
    val knobRadius = with(density) { 9.dp.toPx() }

    val span = MAX_INTERFACE_SCALE - MIN_INTERFACE_SCALE
    fun resolveScaleAt(x: Float, width: Float): Float {
        if (width <= 0f) return draftScale
        val raw = MIN_INTERFACE_SCALE + (x / width).coerceIn(0f, 1f) * span
        return normalizeInterfaceScale(raw)
    }

    val draftPercent = (draftScale * 100f).roundToInt()
    val isDefault = abs(draftScale - DEFAULT_INTERFACE_SCALE) < 0.005f
    val fraction = ((draftScale - MIN_INTERFACE_SCALE) / span).coerceIn(0f, 1f)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.appearance_interface_scale),
                    style = MiuixTheme.textStyles.body1.copy(fontWeight = FontWeight.Medium),
                    color = primaryInk,
                )
                Text(
                    text = stringResource(R.string.appearance_interface_scale_summary),
                    style = MiuixTheme.textStyles.footnote1,
                    color = secondaryInk,
                )
            }
            Text(
                text = "$draftPercent%",
                style = MiuixTheme.textStyles.body2.copy(
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 14.sp,
                ),
                color = primary,
            )
            if (!isDefault) {
                val resetShape = RoundedCornerShape(10.dp)
                Box(
                    modifier = Modifier
                        .clip(resetShape)
                        .background(primary.copy(alpha = 0.12f), resetShape)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            role = Role.Button,
                        ) {
                            draftScale = DEFAULT_INTERFACE_SCALE
                            currentCommit(DEFAULT_INTERFACE_SCALE)
                        }
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = stringResource(R.string.appearance_interface_scale_reset),
                        style = MiuixTheme.textStyles.footnote2.copy(fontWeight = FontWeight.Medium),
                        color = primary,
                    )
                }
            }
        }

        // 拖动时仅更新本地 draftScale，不即时改动全局 LocalDensity，避免手指与滑块互相漂移。
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(28.dp)
                .pointerInput(Unit) {
                    detectTapGestures { offset ->
                        val next = resolveScaleAt(offset.x, size.width.toFloat())
                        draftScale = next
                        currentCommit(next)
                    }
                }
                .pointerInput(Unit) {
                    detectHorizontalDragGestures(
                        onDragStart = { offset ->
                            draftScale = resolveScaleAt(offset.x, size.width.toFloat())
                        },
                        onHorizontalDrag = { change, _ ->
                            change.consume()
                            draftScale = resolveScaleAt(change.position.x, size.width.toFloat())
                        },
                        onDragEnd = {
                            currentCommit(draftScale)
                        },
                        onDragCancel = {
                            draftScale = latestPersistedScale
                        },
                    )
                },
        ) {
            val centerY = size.height / 2f
            val usable = (size.width - knobRadius * 2f).coerceAtLeast(1f)
            val startX = knobRadius
            val knobX = startX + usable * fraction
            val top = centerY - trackHeight / 2f

            drawRoundRect(
                color = trackBg,
                topLeft = Offset(startX, top),
                size = Size(usable, trackHeight),
                cornerRadius = CornerRadius(trackHeight / 2f, trackHeight / 2f),
            )
            if (fraction > 0f) {
                drawRoundRect(
                    color = primary,
                    topLeft = Offset(startX, top),
                    size = Size(usable * fraction, trackHeight),
                    cornerRadius = CornerRadius(trackHeight / 2f, trackHeight / 2f),
                )
            }
            drawCircle(color = primary, radius = knobRadius, center = Offset(knobX, centerY))
            drawCircle(color = knobCore, radius = knobRadius * 0.52f, center = Offset(knobX, centerY))
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            InterfaceScalePresets.forEach { preset ->
                val selected = abs(draftScale - preset) < 0.005f
                val chipShape = RoundedCornerShape(10.dp)
                val chipBg = if (selected) {
                    primary.copy(alpha = 0.14f)
                } else {
                    if (isDark) Color.White.copy(alpha = 0.06f) else Color.Black.copy(alpha = 0.04f)
                }
                val chipBorder = if (selected) {
                    primary.copy(alpha = 0.36f)
                } else {
                    if (isDark) Color.White.copy(alpha = 0.10f) else Color.Black.copy(alpha = 0.08f)
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(chipShape)
                        .background(chipBg, chipShape)
                        .border(0.6.dp, chipBorder, chipShape)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            role = Role.Button,
                        ) {
                            draftScale = preset
                            currentCommit(preset)
                        }
                        .padding(vertical = 6.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "${(preset * 100f).roundToInt()}%",
                        style = MiuixTheme.textStyles.footnote2.copy(
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        ),
                        color = if (selected) primary else secondaryInk,
                    )
                }
            }
        }
    }
}
