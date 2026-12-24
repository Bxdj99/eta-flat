package io.github.mangi.eta.ui.screens.voice

import android.content.ActivityNotFoundException
import android.content.Intent
import android.provider.Settings
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.Column
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.voice.asr.SystemSpeechRecognizer
import io.github.mangi.eta.agent.voice.tts.openSystemTtsSettings
import io.github.mangi.eta.data.model.AsrProvider
import io.github.mangi.eta.data.model.DoubaoSpeechConfig
import io.github.mangi.eta.data.model.QwenSpeechConfig
import io.github.mangi.eta.data.model.SpeechCredentialField
import io.github.mangi.eta.data.model.SpeechRegion
import io.github.mangi.eta.data.model.TtsProvider
import io.github.mangi.eta.ui.components.SettingsTextField
import io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.glass.GlassDropdownPreference
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue

@Composable
internal fun SpeechConnectionSection(store: SpeechSettingsStore, synthesis: Boolean) {
    if (!synthesis) {
        when (store.settings.asr) {
            AsrProvider.SYSTEM -> SystemAsrConnectionSection()
            AsrProvider.MIMO -> MimoAsrConnectionSection(store)
            AsrProvider.DEEPSEEK -> DeepSeekAsrConnectionSection(store)
            AsrProvider.QWEN_REALTIME, AsrProvider.QWEN_FLASH, AsrProvider.QWEN_FILE, AsrProvider.DOUBAO ->
                QwenDoubaoConnectionSection(store, synthesis = false)
        }
        return
    }
    when (store.settings.tts) {
        TtsProvider.NONE -> Unit
        TtsProvider.SYSTEM -> SystemTtsConnectionSection()
        TtsProvider.QWEN, TtsProvider.DOUBAO -> QwenDoubaoConnectionSection(store, synthesis = true)
        TtsProvider.GEMINI -> GeminiConnectionSection(store)
        TtsProvider.MINIMAX -> MiniMaxConnectionSection(store)
        TtsProvider.MIMO -> MimoTtsConnectionSection(store)
        TtsProvider.DEEPSEEK -> DeepSeekTtsConnectionSection(store)
    }
}

@Composable
private fun SystemAsrConnectionSection() {
    val context = LocalContext.current
    val availability = remember(context.applicationContext) {
        SystemSpeechRecognizer.inspectAvailability(context)
    }
    val statusSummary = when {
        availability.available && !availability.serviceLabel.isNullOrBlank() ->
            stringResource(R.string.speech_system_asr_detected_service, availability.serviceLabel)
        availability.available && availability.onDeviceOnly ->
            stringResource(R.string.speech_system_asr_detected_on_device)
        else -> stringResource(R.string.speech_system_asr_not_detected)
    }
    Column {
        SpeechGroupCard(title = stringResource(R.string.speech_system_service_status)) {
            BasicComponent(
                title = stringResource(R.string.speech_system_asr_status_title),
                summary = statusSummary,
            )
            ArrowPreference(
                title = stringResource(R.string.speech_system_asr_open_settings),
                summary = stringResource(R.string.speech_system_asr_open_settings_summary),
                onClick = {
                    val candidates = listOf(
                        Intent(Settings.ACTION_INPUT_METHOD_SETTINGS),
                        Intent(Settings.ACTION_SETTINGS),
                    )
                    for (intent in candidates) {
                        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        try {
                            context.startActivity(intent)
                            break
                        } catch (_: ActivityNotFoundException) {
                            continue
                        } catch (_: SecurityException) {
                            continue
                        }
                    }
                },
            )
        }
        SpeechNote(stringResource(R.string.speech_system_asr_connection_note))
    }
}

@Composable
private fun SystemTtsConnectionSection() {
    val context = LocalContext.current
    Column {
        SpeechGroupCard(title = stringResource(R.string.speech_system_service_status)) {
            ArrowPreference(
                title = stringResource(R.string.speech_system_tts_open_settings),
                summary = stringResource(R.string.speech_system_tts_open_settings_summary),
                onClick = { openSystemTtsSettings(context) },
            )
        }
        SpeechNote(stringResource(R.string.speech_system_tts_connection_note))
    }
}

@Composable
internal fun SpeechApiKeyConnectionSection(
    baseUrl: String,
    apiKey: String,
    onBaseUrl: (String) -> Unit,
    onApiKey: (String) -> Unit,
    note: String,
    options: @Composable () -> Unit = {},
) {
    Column {
        SpeechGroupCard(title = stringResource(R.string.speech_group_connection)) {
            options()
            SpeechFieldColumn {
                SettingsTextField("API Key", apiKey, secret = true, onChange = { onApiKey(it.trim()) })
                SettingsTextField(stringResource(R.string.speech_base_url), baseUrl, onChange = { onBaseUrl(it.trim()) })
            }
        }
        SpeechNote(note)
    }
}

@Composable
private fun QwenDoubaoConnectionSection(store: SpeechSettingsStore, synthesis: Boolean) {
    val settings = store.settings
    val qwen = if (synthesis) settings.tts == TtsProvider.QWEN else settings.asr != AsrProvider.DOUBAO
    val keyField = when {
        qwen && synthesis -> SpeechCredentialField.QWEN_TTS
        qwen -> SpeechCredentialField.QWEN_ASR
        synthesis -> SpeechCredentialField.DOUBAO_TTS
        else -> SpeechCredentialField.DOUBAO_ASR
    }
    val secret = when (keyField) {
        SpeechCredentialField.QWEN_TTS -> store.credentials.qwenTts
        SpeechCredentialField.QWEN_ASR -> store.credentials.qwenAsr
        SpeechCredentialField.DOUBAO_TTS -> store.credentials.doubaoTts
        SpeechCredentialField.DOUBAO_ASR -> store.credentials.doubaoAsr
        else -> error("Not a provider credential")
    }
    var advanced by rememberSaveable(keyField) { mutableStateOf(false) }

    Column {
        SpeechGroupCard(title = stringResource(R.string.speech_group_connection)) {
            if (qwen) {
                val config = if (synthesis) settings.qwenTts else settings.qwenAsr
                val change: (QwenSpeechConfig) -> Unit = {
                    store.edit(if (synthesis) settings.copy(qwenTts = it) else settings.copy(qwenAsr = it))
                }
                val regionItems = listOf(
                    stringResource(R.string.speech_region_beijing),
                    stringResource(R.string.speech_region_singapore),
                )
                GlassDropdownPreference(
                    title = stringResource(R.string.speech_region),
                    items = regionItems,
                    selectedIndex = config.region.ordinal,
                    backdrop = currentGlassOverlayBackdrop(),
                    onSelectedIndexChange = { index ->
                        SpeechRegion.entries.getOrNull(index)?.let { change(config.copy(region = it)) }
                    },
                )
                SpeechFieldColumn {
                    SettingsTextField(
                        label = "API Key",
                        value = secret,
                        secret = true,
                        onChange = { store.credential(keyField, it.trim()) },
                    )
                }
            } else {
                val config = if (synthesis) settings.doubaoTts else settings.doubaoAsr
                val change: (DoubaoSpeechConfig) -> Unit = {
                    store.edit(if (synthesis) settings.copy(doubaoTts = it) else settings.copy(doubaoAsr = it))
                }
                SpeechFieldColumn {
                    SettingsTextField(
                        label = stringResource(
                            if (config.legacyAuth) R.string.speech_access_token else R.string.speech_api_key,
                        ),
                        value = secret,
                        secret = true,
                        onChange = { store.credential(keyField, it.trim()) },
                    )
                    if (config.legacyAuth) {
                        SettingsTextField(
                            label = stringResource(R.string.speech_app_id),
                            value = config.appId,
                            onChange = { change(config.copy(appId = it.trim())) },
                        )
                    }
                }
            }

            val chevronRotation by animateFloatAsState(if (advanced) 180f else 0f)
            BasicComponent(
                title = stringResource(R.string.speech_advanced),
                endActions = {
                    Icon(
                        imageVector = Icons.Rounded.ExpandMore,
                        contentDescription = stringResource(
                            if (advanced) R.string.speech_collapse else R.string.speech_expand,
                        ),
                        tint = MiuixTheme.colorScheme.onSurfaceVariantActions,
                        modifier = Modifier.rotate(chevronRotation),
                    )
                },
                onClick = { advanced = !advanced },
            )
            AnimatedVisibility(visible = advanced) {
                Column {
                    if (qwen) {
                        val config = if (synthesis) settings.qwenTts else settings.qwenAsr
                        SpeechFieldColumn {
                            SettingsTextField(
                                label = stringResource(R.string.speech_qwen_base_url_hint),
                                value = config.baseUrl,
                                onChange = { value ->
                                    store.edit(
                                        if (synthesis) settings.copy(qwenTts = config.copy(baseUrl = value.trim()))
                                        else settings.copy(qwenAsr = config.copy(baseUrl = value.trim())),
                                    )
                                },
                            )
                        }
                    } else {
                        val config = if (synthesis) settings.doubaoTts else settings.doubaoAsr
                        val onLegacyChange: (Boolean) -> Unit = { enabled ->
                            store.edit(
                                if (synthesis) settings.copy(doubaoTts = config.copy(legacyAuth = enabled))
                                else settings.copy(doubaoAsr = config.copy(legacyAuth = enabled)),
                            )
                        }
                        SwitchPreference(
                            title = stringResource(R.string.speech_legacy_auth),
                            checked = config.legacyAuth,
                            onCheckedChange = onLegacyChange,
                        )
                        SpeechFieldColumn {
                            SettingsTextField(
                                label = stringResource(R.string.speech_base_url),
                                value = config.baseUrl,
                                onChange = { value ->
                                    store.edit(
                                        if (synthesis) settings.copy(doubaoTts = config.copy(baseUrl = value.trim()))
                                        else settings.copy(doubaoAsr = config.copy(baseUrl = value.trim())),
                                    )
                                },
                            )
                            SettingsTextField(
                                label = stringResource(R.string.speech_resource_id_hint),
                                value = config.resourceId,
                                onChange = { value ->
                                    store.edit(
                                        if (synthesis) settings.copy(doubaoTts = config.copy(resourceId = value.trim()))
                                        else settings.copy(doubaoAsr = config.copy(resourceId = value.trim())),
                                    )
                                },
                            )
                        }
                    }
                }
            }
        }
        if (advanced) {
            SpeechNote(
                stringResource(
                    when {
                        qwen -> R.string.speech_qwen_base_url_note
                        synthesis -> R.string.speech_doubao_tts_note
                        else -> R.string.speech_doubao_asr_note
                    },
                ),
            )
        }
    }
}
