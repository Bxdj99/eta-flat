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
import io.github.mangi.eta.agent.inspect.ScopeRecommend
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
    var scopeEntries by remember { mutableStateOf<List<ScopeRecommend.Entry>>(emptyList()) }
    var scopeSelected by remember { mutableStateOf<Set<String>>(emptySet()) }
    var scopeStatus by remember { mutableStateOf<String?>(null) }
    var showScopeConfirm by remember { mutableStateOf(false) }
    var pendingRiskPkg by remember { mutableStateOf<String?>(null) }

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


        item(key = "scope_recommend") {
            Column {
                SmallTitle("作用域推荐")
                Card(modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 12.dp)) {
                    Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                        Text("一键勾选必加+推荐（一键不自动选敏感/不建议）；敏感/不建议可手动勾选，勾选时风险确认，自由选择。写入需确认，自动备份可回滚。")
                        Spacer(Modifier.height(8.dp))
                        Text("已选 ${scopeSelected.size} · 已启用 ${scopeEntries.count { it.enabled }} · 必加 ${scopeEntries.count { it.tier == ScopeRecommend.Tier.MUST }} · 推荐 ${scopeEntries.count { it.tier == ScopeRecommend.Tier.RECOMMENDED }}")
                        Spacer(Modifier.height(8.dp))
                        TextButton(text = "扫描已装应用", onClick = {
                            scope.launch {
                                val entries = withContext(Dispatchers.IO) {
                                    ScopeRecommend.scan(context, ScopeRecommend.readEnabled(context.packageName))
                                }
                                scopeEntries = entries
                                scopeStatus = "扫描完成 ${entries.size} 个应用"
                            }
                        }, modifier = Modifier.fillMaxWidth())
                        TextButton(text = "一键勾选必加+推荐", onClick = {
                            scopeSelected = scopeEntries.filter {
                                !it.enabled && (it.tier == ScopeRecommend.Tier.MUST || it.tier == ScopeRecommend.Tier.RECOMMENDED)
                            }.map { it.pkg }.toSet()
                        }, modifier = Modifier.fillMaxWidth())
                        TextButton(text = "一键勾选必加", onClick = {
                            scopeSelected = scopeEntries.filter {
                                !it.enabled && it.tier == ScopeRecommend.Tier.MUST
                            }.map { it.pkg }.toSet()
                        }, modifier = Modifier.fillMaxWidth())
                        TextButton(text = "清空勾选", onClick = { scopeSelected = emptySet() },
                            modifier = Modifier.fillMaxWidth())
                        TextButton(text = "确认写入作用域 (${scopeSelected.size})", onClick = {
                            if (scopeSelected.isNotEmpty()) showScopeConfirm = true
                        }, colors = ButtonDefaults.textButtonColorsPrimary(), modifier = Modifier.fillMaxWidth())
                        TextButton(text = "回滚上次写入", onClick = {
                            scope.launch {
                                val ok = withContext(Dispatchers.IO) { ScopeRecommend.rollback() }
                                scopeStatus = if (ok) "已回滚，重启目标应用验证" else "回滚失败"
                            }
                        }, modifier = Modifier.fillMaxWidth())
                        scopeEntries.take(60).forEach { e ->
                            val tierLabel = when (e.tier) {
                                ScopeRecommend.Tier.MUST -> "必加"
                                ScopeRecommend.Tier.RECOMMENDED -> "推荐"
                                ScopeRecommend.Tier.OPTIONAL -> "可选"
                                ScopeRecommend.Tier.NOT_RECOMMENDED -> "不建议"
                            }
                            Row(modifier = Modifier.fillMaxWidth().clickable {
                                if (!e.enabled) {
                                    when {
                                        e.pkg in scopeSelected -> scopeSelected = scopeSelected - e.pkg
                                        e.sensitive || e.tier == ScopeRecommend.Tier.NOT_RECOMMENDED -> pendingRiskPkg = e.pkg
                                        else -> scopeSelected = scopeSelected + e.pkg
                                    }
                                }
                            }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(if (e.enabled) "✓已启用" else if (e.pkg in scopeSelected) "☑" else "☐")
                                Spacer(Modifier.size(8.dp))
                                Column { Text("${e.label} [$tierLabel]"); Text("${e.pkg} · ${e.reason}", fontSize = 12.sp) }
                            }
                        }
                        scopeStatus?.let { Text(it) }
                    }
                }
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
    GlassDialog(
        show = pendingRiskPkg != null,
        backdrop = currentGlassOverlayBackdrop(),
        title = "风险提示",
        summary = "该应用属于敏感/不建议类，启用内桥可能被风控检测或影响支付/验证。确认手动勾选 $pendingRiskPkg？",
        onDismissRequest = { pendingRiskPkg = null },
    ) {
        DialogActions(
            confirmText = "我已知风险，勾选",
            onCancel = { pendingRiskPkg = null },
            onConfirm = {
                pendingRiskPkg?.let { scopeSelected = scopeSelected + it }
                pendingRiskPkg = null
            },
        )
    }
    GlassDialog(
        show = showScopeConfirm,
        backdrop = currentGlassOverlayBackdrop(),
        title = "确认写入作用域",
        summary = "写入 ${scopeSelected.size} 个作用域，自动备份，失败回滚。重启目标应用后验证真 DOM。",
        onDismissRequest = { showScopeConfirm = false },
    ) {
        DialogActions(
            confirmText = "确认写入",
            onCancel = { showScopeConfirm = false },
            onConfirm = {
                showScopeConfirm = false
                scope.launch {
                    val result = withContext(Dispatchers.IO) {
                        ScopeRecommend.writeScope(context.packageName, scopeSelected.toList())
                    }
                    scopeStatus = result.fold(
                        onSuccess = { "已写入 $it 个，重启目标应用验证" },
                        onFailure = { "写入失败已回滚: ${it.message}" },
                    )
                    scopeSelected = emptySet()
                }
            },
        )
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
