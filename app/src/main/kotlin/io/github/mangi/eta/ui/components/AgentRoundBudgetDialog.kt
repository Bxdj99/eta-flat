package io.github.mangi.eta.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.model.AgentRoundBudget
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.blur.Backdrop
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.glass.GlassTextField
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun roundBudgetPresetLabel(preset: AgentRoundBudget.Preset): String = when (preset) {
    AgentRoundBudget.Preset.LIGHT -> stringResource(R.string.round_budget_preset_light)
    AgentRoundBudget.Preset.STANDARD -> stringResource(R.string.round_budget_preset_standard)
    AgentRoundBudget.Preset.HEAVY -> stringResource(R.string.round_budget_preset_heavy)
    AgentRoundBudget.Preset.UNLIMITED -> "不限"
    AgentRoundBudget.Preset.CUSTOM -> stringResource(R.string.round_budget_preset_custom)
}

@Composable
internal fun formatRoundBudgetSummary(budget: AgentRoundBudget): String = stringResource(
    R.string.round_budget_summary_format,
    roundBudgetPresetLabel(budget.preset),
    budget.effectiveNormalHardStop,
    budget.effectiveExecutorHardStop,
    budget.effectiveOrchestratorMaxCycles,
)

/**
 * 统一的「执行轮数预算」设置弹窗：供主设置页与子代理/编排设置页共用。
 */
@Composable
internal fun AgentRoundBudgetDialog(
    show: Boolean,
    currentBudget: AgentRoundBudget,
    backdrop: Backdrop?,
    onDismiss: () -> Unit,
    onSave: (AgentRoundBudget) -> Unit,
) {
    val cleanCurrent = remember(currentBudget) { currentBudget.sanitized() }
    var selectedPreset by remember { mutableStateOf(cleanCurrent.preset) }
    val normalState = rememberTextFieldState(cleanCurrent.customNormalHardStop.toString())
    val executorState = rememberTextFieldState(cleanCurrent.customExecutorHardStop.toString())
    val cyclesState = rememberTextFieldState(cleanCurrent.customOrchestratorMaxCycles.toString())

    LaunchedEffect(show, cleanCurrent) {
        if (show) {
            selectedPreset = cleanCurrent.preset
            normalState.setTextAndPlaceCursorAtEnd(cleanCurrent.customNormalHardStop.toString())
            executorState.setTextAndPlaceCursorAtEnd(cleanCurrent.customExecutorHardStop.toString())
            cyclesState.setTextAndPlaceCursorAtEnd(cleanCurrent.customOrchestratorMaxCycles.toString())
        }
    }

    val parsedNormal = normalState.text.toString().trim().toIntOrNull()
    val parsedExecutor = executorState.text.toString().trim().toIntOrNull()
    val parsedCycles = cyclesState.text.toString().trim().toIntOrNull()

    val normalValid = parsedNormal != null &&
        parsedNormal in AgentRoundBudget.MIN_NORMAL_ROUNDS..AgentRoundBudget.MAX_NORMAL_ROUNDS
    val executorValid = parsedExecutor != null &&
        parsedExecutor in AgentRoundBudget.MIN_EXECUTOR_ROUNDS..AgentRoundBudget.MAX_EXECUTOR_ROUNDS
    val cyclesValid = parsedCycles != null &&
        parsedCycles in AgentRoundBudget.MIN_ORCHESTRATOR_CYCLES..AgentRoundBudget.MAX_ORCHESTRATOR_CYCLES
    val canConfirm = selectedPreset != AgentRoundBudget.Preset.CUSTOM ||
        (normalValid && executorValid && cyclesValid)

    GlassDialog(
        show = show,
        backdrop = backdrop,
        title = stringResource(R.string.round_budget_title),
        summary = stringResource(R.string.round_budget_dialog_summary),
        onDismissRequest = onDismiss,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 480.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                AgentRoundBudget.Preset.entries.forEach { preset ->
                    val selected = preset == selectedPreset
                    val detail = if (preset == AgentRoundBudget.Preset.CUSTOM) {
                        stringResource(R.string.round_budget_custom_subtitle)
                    } else {
                        stringResource(
                            R.string.round_budget_preset_detail_format,
                            preset.normalHardStop,
                            preset.executorHardStop,
                            preset.orchestratorMaxCycles,
                        )
                    }
                    RoundBudgetPresetRow(
                        label = roundBudgetPresetLabel(preset),
                        detail = detail,
                        selected = selected,
                        onClick = { selectedPreset = preset },
                    )
                }

                if (selectedPreset == AgentRoundBudget.Preset.CUSTOM) {
                    Spacer(modifier = Modifier.height(4.dp))
                    RoundBudgetNumberField(
                        state = normalState,
                        label = stringResource(
                            R.string.round_budget_field_normal,
                            AgentRoundBudget.MIN_NORMAL_ROUNDS,
                            AgentRoundBudget.MAX_NORMAL_ROUNDS,
                        ),
                        parsedValue = parsedNormal,
                        valid = normalValid,
                        min = AgentRoundBudget.MIN_NORMAL_ROUNDS,
                        max = AgentRoundBudget.MAX_NORMAL_ROUNDS,
                        showSoftRemindHint = true,
                    )
                    RoundBudgetNumberField(
                        state = executorState,
                        label = stringResource(
                            R.string.round_budget_field_executor,
                            AgentRoundBudget.MIN_EXECUTOR_ROUNDS,
                            AgentRoundBudget.MAX_EXECUTOR_ROUNDS,
                        ),
                        parsedValue = parsedExecutor,
                        valid = executorValid,
                        min = AgentRoundBudget.MIN_EXECUTOR_ROUNDS,
                        max = AgentRoundBudget.MAX_EXECUTOR_ROUNDS,
                        showSoftRemindHint = true,
                    )
                    RoundBudgetNumberField(
                        state = cyclesState,
                        label = stringResource(
                            R.string.round_budget_field_cycles,
                            AgentRoundBudget.MIN_ORCHESTRATOR_CYCLES,
                            AgentRoundBudget.MAX_ORCHESTRATOR_CYCLES,
                        ),
                        parsedValue = parsedCycles,
                        valid = cyclesValid,
                        min = AgentRoundBudget.MIN_ORCHESTRATOR_CYCLES,
                        max = AgentRoundBudget.MAX_ORCHESTRATOR_CYCLES,
                        showSoftRemindHint = false,
                    )
                }

                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = stringResource(R.string.round_budget_safety_note),
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }

            Spacer(modifier = Modifier.height(16.dp))
            DialogActions(
                confirmText = stringResource(R.string.action_save),
                confirmEnabled = canConfirm,
                onCancel = onDismiss,
                onConfirm = {
                    val updated = if (selectedPreset == AgentRoundBudget.Preset.CUSTOM) {
                        AgentRoundBudget(
                            preset = AgentRoundBudget.Preset.CUSTOM,
                            customNormalHardStop = parsedNormal ?: cleanCurrent.customNormalHardStop,
                            customExecutorHardStop = parsedExecutor ?: cleanCurrent.customExecutorHardStop,
                            customOrchestratorMaxCycles = parsedCycles ?: cleanCurrent.customOrchestratorMaxCycles,
                        ).sanitized()
                    } else {
                        cleanCurrent.copy(preset = selectedPreset)
                    }
                    onSave(updated)
                },
            )
        }
    }
}

@Composable
private fun RoundBudgetPresetRow(
    label: String,
    detail: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(14.dp)
    val bgColor = if (selected) {
        MiuixTheme.colorScheme.primaryContainer.copy(alpha = 0.52f)
    } else {
        MiuixTheme.colorScheme.surfaceContainer.copy(alpha = 0.72f)
    }
    val borderColor = if (selected) {
        MiuixTheme.colorScheme.primary.copy(alpha = 0.72f)
    } else {
        MiuixTheme.colorScheme.outline.copy(alpha = 0.16f)
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(bgColor)
            .border(width = if (selected) 1.2.dp else 0.6.dp, color = borderColor, shape = shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = label,
                style = MiuixTheme.textStyles.body1,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                color = if (selected) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurface,
            )
            Text(
                text = detail,
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }
        if (selected) {
            Icon(
                imageVector = Icons.Rounded.Check,
                contentDescription = null,
                tint = MiuixTheme.colorScheme.primary,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@Composable
private fun RoundBudgetNumberField(
    state: androidx.compose.foundation.text.input.TextFieldState,
    label: String,
    parsedValue: Int?,
    valid: Boolean,
    min: Int,
    max: Int,
    showSoftRemindHint: Boolean,
) {
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        GlassTextField(
            state = state,
            lineLimits = TextFieldLineLimits.SingleLine,
            label = label,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth(),
        )
        when {
            !valid -> Text(
                text = stringResource(R.string.round_budget_error_range, min, max),
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
            showSoftRemindHint && parsedValue != null -> Text(
                text = stringResource(
                    R.string.round_budget_soft_remind_hint,
                    AgentRoundBudget.deriveSoftReminderRound(parsedValue),
                ),
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        }
    }
}
