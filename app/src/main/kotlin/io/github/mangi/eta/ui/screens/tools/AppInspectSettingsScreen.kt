package io.github.mangi.eta.ui.screens.tools

import android.content.SharedPreferences
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mangi.eta.EtaApp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.device.BoundedRootCommandExecutor
import io.github.mangi.eta.agent.device.RootAccess
import io.github.mangi.eta.agent.inspect.AppInspectCalibrationProbe
import io.github.mangi.eta.agent.inspect.AppInspectConfig
import io.github.mangi.eta.agent.inspect.AppInspectTier
import io.github.mangi.eta.agent.inspect.AppInspectToolExecutor
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.ui.components.DialogActions
import io.github.mangi.eta.ui.components.FooterHint
import io.github.mangi.eta.ui.components.ScaffoldPage
import io.github.mangi.eta.ui.components.SettingsTextField
import io.github.mangi.eta.ui.components.StatusError
import io.github.mangi.eta.ui.components.StatusSuccess
import io.github.mangi.eta.ui.components.StatusWarning
import io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun AppInspectSettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val rootState by RootAccess.state.collectAsStateWithLifecycle()
    val prefs: SharedPreferences? = remember(context.applicationContext) {
        Prefs.initLocal(context)
        Prefs.localAgentPreferences()
    }

    var config by remember(prefs) {
        mutableStateOf(AppInspectConfig.fromPreferences(prefs))
    }
    var blockedInput by remember(prefs) {
        mutableStateOf(config.customBlockedPackages.sorted().joinToString("\n"))
    }
    var allowedInput by remember(prefs) {
        mutableStateOf(config.customAllowedPackages.sorted().joinToString("\n"))
    }
    var showAdvancedRiskDialog by remember { mutableStateOf(false) }
    var calibrating by remember { mutableStateOf(false) }
    var calibrationResult by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    var cachedSummary by remember { mutableStateOf<String?>(null) }

    val binaryFile = remember(context.applicationContext) {
        File(context.applicationInfo.nativeLibraryDir, AppInspectToolExecutor.BINARY_NAME)
    }

    LaunchedEffect(Unit) {
        if (!rootState.isGranted && !rootState.isChecking) {
            RootAccess.refresh(context)
        }
        cachedSummary = withContext(Dispatchers.IO) {
            AppInspectCalibrationProbe.cachedProfileSummary(context)
        }
    }

    fun persist(updated: AppInspectConfig) {
        val target = prefs ?: return
        if (AppInspectConfig.saveToPreferences(target, updated)) {
            config = updated
            Prefs.reconcileAgentPreferences(EtaApp.serviceInstance)
        } else {
            Toast.makeText(
                context.applicationContext,
                context.getString(R.string.settings_write_failed),
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    ScaffoldPage(
        title = stringResource(R.string.app_inspect_settings_title),
        onBack = onBack,
        modifier = Modifier.imePadding(),
    ) {
        item(key = "overview") {
            Column {
                SmallTitle(stringResource(R.string.app_inspect_group_general))
                Card(
                    modifier = Modifier
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 12.dp),
                ) {
                    SwitchPreference(
                        title = stringResource(R.string.app_inspect_enable_title),
                        summary = stringResource(R.string.app_inspect_enable_summary),
                        checked = config.enabled,
                        onCheckedChange = { checked ->
                            if (checked && !rootState.isGranted) {
                                Toast.makeText(
                                    context.applicationContext,
                                    context.getString(R.string.app_inspect_root_required_toast),
                                    Toast.LENGTH_SHORT,
                                ).show()
                            } else {
                                persist(config.copy(enabled = checked))
                            }
                        },
                        enabled = prefs != null,
                    )
                }

                if (Build.VERSION.SDK_INT in 1 until Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    InspectStatusBanner(
                        text = stringResource(R.string.app_inspect_android13_notice),
                        tint = StatusWarning,
                        icon = Icons.Rounded.WarningAmber,
                        modifier = Modifier
                            .padding(horizontal = 16.dp)
                            .padding(bottom = 10.dp),
                    )
                }

                if (!rootState.isGranted) {
                    InspectStatusBanner(
                        text = stringResource(R.string.app_inspect_root_missing_notice),
                        tint = StatusWarning,
                        icon = Icons.Rounded.WarningAmber,
                        modifier = Modifier
                            .padding(horizontal = 16.dp)
                            .padding(bottom = 10.dp),
                    )
                } else {
                    InspectStatusBanner(
                        text = stringResource(
                            R.string.app_inspect_root_ready_notice,
                            if (binaryFile.isFile) {
                                stringResource(R.string.app_inspect_engine_ready)
                            } else {
                                stringResource(R.string.app_inspect_engine_missing)
                            },
                        ),
                        tint = StatusSuccess,
                        icon = Icons.Rounded.CheckCircle,
                        modifier = Modifier
                            .padding(horizontal = 16.dp)
                            .padding(bottom = 10.dp),
                    )
                }
            }
        }

        item(key = "tier") {
            Column {
                SmallTitle(stringResource(R.string.app_inspect_group_tier))
                Card(
                    modifier = Modifier
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 12.dp),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        TierOptionCard(
                            title = stringResource(R.string.app_inspect_tier_standard_title),
                            summary = stringResource(R.string.app_inspect_tier_standard_summary),
                            selected = config.effectiveTier == AppInspectTier.STANDARD,
                            onClick = {
                                persist(config.copy(tier = AppInspectTier.STANDARD))
                            },
                        )
                        TierOptionCard(
                            title = stringResource(R.string.app_inspect_tier_advanced_title),
                            summary = stringResource(R.string.app_inspect_tier_advanced_summary),
                            selected = config.effectiveTier == AppInspectTier.ADVANCED,
                            onClick = {
                                if (config.advancedRiskAccepted) {
                                    persist(config.copy(tier = AppInspectTier.ADVANCED))
                                } else {
                                    showAdvancedRiskDialog = true
                                }
                            },
                        )
                    }
                }
            }
        }

        item(key = "guardrails") {
            val isAdvanced = config.effectiveTier == AppInspectTier.ADVANCED
            Column {
                SmallTitle(stringResource(R.string.app_inspect_group_privacy))
                Card(
                    modifier = Modifier
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 12.dp),
                ) {
                    SwitchPreference(
                        title = stringResource(R.string.app_inspect_redact_sensitive_title),
                        summary = if (isAdvanced) {
                            stringResource(R.string.app_inspect_redact_sensitive_summary_adv)
                        } else {
                            stringResource(R.string.app_inspect_redact_sensitive_summary_std)
                        },
                        checked = config.effectiveRedactSensitiveFields,
                        onCheckedChange = { checked ->
                            if (isAdvanced) {
                                persist(config.copy(redactSensitiveFields = checked))
                            }
                        },
                        enabled = isAdvanced,
                    )
                    SwitchPreference(
                        title = stringResource(R.string.app_inspect_allow_secure_title),
                        summary = if (isAdvanced) {
                            stringResource(R.string.app_inspect_allow_secure_summary_adv)
                        } else {
                            stringResource(R.string.app_inspect_allow_secure_summary_std)
                        },
                        checked = config.effectiveAllowSecureWindow,
                        onCheckedChange = { checked ->
                            if (isAdvanced) {
                                persist(config.copy(allowSecureWindow = checked))
                            }
                        },
                        enabled = isAdvanced,
                    )
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        SettingsTextField(
                            label = stringResource(R.string.app_inspect_blocked_packages_label),
                            value = blockedInput,
                            singleLine = false,
                            onChange = { blockedInput = it },
                        )
                        if (isAdvanced) {
                            SettingsTextField(
                                label = stringResource(R.string.app_inspect_allowed_packages_label),
                                value = allowedInput,
                                singleLine = false,
                                onChange = { allowedInput = it },
                            )
                        }
                        TextButton(
                            text = stringResource(R.string.app_inspect_save_packages),
                            onClick = {
                                val blockedSet = AppInspectConfig.parsePackageInput(blockedInput)
                                val allowedSet = if (isAdvanced) {
                                    AppInspectConfig.parsePackageInput(allowedInput)
                                } else {
                                    config.customAllowedPackages
                                }
                                persist(
                                    config.copy(
                                        customBlockedPackages = blockedSet,
                                        customAllowedPackages = allowedSet,
                                    ),
                                )
                                blockedInput = blockedSet.sorted().joinToString("\n")
                                allowedInput = allowedSet.sorted().joinToString("\n")
                                Toast.makeText(
                                    context.applicationContext,
                                    context.getString(R.string.app_inspect_packages_saved),
                                    Toast.LENGTH_SHORT,
                                ).show()
                            },
                            colors = ButtonDefaults.textButtonColorsPrimary(),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                FooterHint(
                    text = stringResource(R.string.app_inspect_privacy_footer),
                    modifier = Modifier
                        .padding(horizontal = 16.dp)
                        .padding(bottom = 12.dp),
                )
            }
        }

        item(key = "calibration") {
            Column {
                SmallTitle(stringResource(R.string.app_inspect_group_calibration))
                Card(
                    modifier = Modifier
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 12.dp),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Tune,
                                contentDescription = null,
                                tint = MiuixTheme.colorScheme.primary,
                                modifier = Modifier.size(20.dp),
                            )
                            Text(
                                text = cachedSummary?.let {
                                    stringResource(R.string.app_inspect_calibration_cached, it)
                                } ?: stringResource(R.string.app_inspect_calibration_not_run),
                                style = MiuixTheme.textStyles.footnote1,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        }

                        TextButton(
                            text = if (calibrating) {
                                stringResource(R.string.app_inspect_calibrating)
                            } else {
                                stringResource(R.string.app_inspect_run_calibration)
                            },
                            onClick = {
                                if (!calibrating && rootState.isGranted) {
                                    calibrating = true
                                    calibrationResult = null
                                    scope.launch {
                                        val outcome = withContext(Dispatchers.IO) {
                                            val exec = BoundedRootCommandExecutor(
                                                logger = AndroidAgentLogger,
                                                rootAvailable = { RootAccess.isGranted },
                                            )
                                            try {
                                                AppInspectCalibrationProbe.recalibrateNow(
                                                    context = context,
                                                    binaryFile = binaryFile,
                                                    runCommand = exec::execute,
                                                )
                                            } finally {
                                                exec.close()
                                            }
                                        }
                                        cachedSummary = withContext(Dispatchers.IO) {
                                            AppInspectCalibrationProbe.cachedProfileSummary(context)
                                        }
                                        calibrationResult = if (outcome.ok) {
                                            true to context.getString(
                                                R.string.app_inspect_calibration_success,
                                                cachedSummary.orEmpty(),
                                            )
                                        } else {
                                            false to "${outcome.errorCode}: ${outcome.message}"
                                        }
                                        calibrating = false
                                    }
                                }
                            },
                            enabled = rootState.isGranted && !calibrating && binaryFile.isFile,
                            colors = ButtonDefaults.textButtonColorsPrimary(),
                            modifier = Modifier.fillMaxWidth(),
                        )

                        calibrationResult?.let { (ok, msg) ->
                            InspectStatusBanner(
                                text = msg,
                                tint = if (ok) StatusSuccess else StatusError,
                                icon = if (ok) Icons.Rounded.CheckCircle else Icons.Rounded.ErrorOutline,
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.height(12.dp))
            }
        }
    }

    GlassDialog(
        show = showAdvancedRiskDialog,
        backdrop = currentGlassOverlayBackdrop(),
        title = stringResource(R.string.app_inspect_risk_dialog_title),
        summary = stringResource(R.string.app_inspect_risk_dialog_summary),
        onDismissRequest = { showAdvancedRiskDialog = false },
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(MiuixTheme.colorScheme.errorContainer.copy(alpha = 0.25f))
                    .padding(12.dp),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Security,
                    contentDescription = null,
                    tint = MiuixTheme.colorScheme.error,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = stringResource(R.string.app_inspect_risk_dialog_bullets),
                    style = MiuixTheme.textStyles.footnote1.copy(lineHeight = 18.sp),
                    color = MiuixTheme.colorScheme.onSurface,
                )
            }
            DialogActions(
                confirmText = stringResource(R.string.app_inspect_risk_dialog_confirm),
                onCancel = { showAdvancedRiskDialog = false },
                onConfirm = {
                    showAdvancedRiskDialog = false
                    persist(
                        config.copy(
                            tier = AppInspectTier.ADVANCED,
                            advancedRiskAccepted = true,
                        ),
                    )
                },
            )
        }
    }
}

@Composable
private fun InspectStatusBanner(
    text: String,
    tint: Color,
    icon: ImageVector,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(12.dp)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(tint.copy(alpha = 0.12f))
            .border(0.5.dp, tint.copy(alpha = 0.35f), shape)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier
                .padding(top = 1.dp)
                .size(18.dp),
        )
        Text(
            text = text,
            style = MiuixTheme.textStyles.footnote1.copy(lineHeight = 18.sp),
            color = MiuixTheme.colorScheme.onSurface,
        )
    }
}

@Composable
private fun TierOptionCard(
    title: String,
    summary: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(14.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(
                if (selected) {
                    MiuixTheme.colorScheme.primary.copy(alpha = 0.10f)
                } else {
                    MiuixTheme.colorScheme.surfaceVariant.copy(alpha = 0.25f)
                },
            )
            .border(
                width = if (selected) 1.dp else 0.5.dp,
                color = if (selected) {
                    MiuixTheme.colorScheme.primary.copy(alpha = 0.65f)
                } else {
                    MiuixTheme.colorScheme.outline.copy(alpha = 0.22f)
                },
                shape = shape,
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(
            imageVector = if (selected) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked,
            contentDescription = null,
            tint = if (selected) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurfaceVariantSummary,
            modifier = Modifier
                .padding(top = 2.dp)
                .size(20.dp),
        )
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = title,
                style = MiuixTheme.textStyles.body2.copy(
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                ),
                color = MiuixTheme.colorScheme.onSurface,
            )
            Text(
                text = summary,
                style = MiuixTheme.textStyles.footnote1.copy(fontSize = 12.sp, lineHeight = 17.sp),
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }
    }
}
