package io.github.mangi.eta.ui.screens.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.BuildConfig
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.accessibility.AgentAccessibilityService
import io.github.mangi.eta.agent.device.RootAccess
import io.github.mangi.eta.core.CrashReportStore
import io.github.mangi.eta.data.update.EtaFlatLinks
import io.github.mangi.eta.ui.components.ScaffoldPage
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

private data class DoctorFaqItem(
    val id: String,
    val titleRes: Int,
    val summaryRes: Int,
    val detailRes: Int,
)

@Composable
internal fun SelfHelpDoctorScreen(
    onStartDoctorDiagnosis: (String) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val accessibilityReady = AgentAccessibilityService.current() != null
    val overlayReady = Settings.canDrawOverlays(context)
    val batteryIgnored = runCatching {
        val pm = context.getSystemService(PowerManager::class.java)
        pm?.isIgnoringBatteryOptimizations(context.packageName) == true
    }.getOrDefault(false)
    val latestCrashFile = remember(context) {
        CrashReportStore.listReports(context).firstOrNull()
    }
    val latestCrashPreview = remember(latestCrashFile) {
        latestCrashFile?.let { file ->
            runCatching {
                file.readText(Charsets.UTF_8)
                    .lineSequence()
                    .take(18)
                    .joinToString("\n")
                    .let(CrashReportStore::sanitizeSensitiveText)
            }.getOrNull()
        }
    }

    val faqs = remember {
        listOf(
            DoctorFaqItem("a11y", R.string.doctor_faq_a11y_title, R.string.doctor_faq_a11y_summary, R.string.doctor_faq_a11y_detail),
            DoctorFaqItem("capsule", R.string.doctor_faq_capsule_title, R.string.doctor_faq_capsule_summary, R.string.doctor_faq_capsule_detail),
            DoctorFaqItem("api", R.string.doctor_faq_api_title, R.string.doctor_faq_api_summary, R.string.doctor_faq_api_detail),
            DoctorFaqItem("crash", R.string.doctor_faq_crash_title, R.string.doctor_faq_crash_summary, R.string.doctor_faq_crash_detail),
            DoctorFaqItem("capture", R.string.doctor_faq_capture_title, R.string.doctor_faq_capture_summary, R.string.doctor_faq_capture_detail),
            DoctorFaqItem("update", R.string.doctor_faq_update_title, R.string.doctor_faq_update_summary, R.string.doctor_faq_update_detail),
            DoctorFaqItem("sign", R.string.doctor_faq_sign_title, R.string.doctor_faq_sign_summary, R.string.doctor_faq_sign_detail),
            DoctorFaqItem("purge", R.string.doctor_faq_purge_title, R.string.doctor_faq_purge_summary, R.string.doctor_faq_purge_detail),
        )
    }
    var expandedFaqId by remember { mutableStateOf<String?>("a11y") }

    ScaffoldPage(
        title = stringResource(R.string.self_help_doctor_title),
        onBack = onBack,
    ) {
        item {
            Spacer(modifier = Modifier.height(6.dp))
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Rounded.AutoAwesome,
                            contentDescription = null,
                            tint = MiuixTheme.colorScheme.primary,
                            modifier = Modifier.size(22.dp),
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.doctor_hero_title),
                            style = MiuixTheme.textStyles.title4,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = stringResource(R.string.doctor_hero_desc),
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    TextButton(
                        text = stringResource(R.string.doctor_cta_diagnose_now),
                        onClick = {
                            val prompt = buildSafeDoctorPrompt(
                                context = context,
                                accessibilityReady = accessibilityReady,
                                overlayReady = overlayReady,
                                batteryIgnored = batteryIgnored,
                                latestCrashPreview = latestCrashPreview,
                            )
                            onStartDoctorDiagnosis(prompt)
                        },
                        colors = ButtonDefaults.textButtonColorsPrimary(),
                        cornerRadius = 14.dp,
                        insideMargin = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            Spacer(modifier = Modifier.height(12.dp))
        }

        item {
            SmallTitle(text = stringResource(R.string.doctor_section_env_shortcuts))
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
            ) {
                ArrowPreference(
                    title = stringResource(R.string.doctor_env_a11y_title),
                    summary = stringResource(
                        if (accessibilityReady) R.string.doctor_status_ok else R.string.doctor_status_inactive,
                    ),
                    onClick = {
                        runCatching {
                            context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                        }
                    },
                )
                ArrowPreference(
                    title = stringResource(R.string.doctor_env_overlay_title),
                    summary = stringResource(
                        if (overlayReady) R.string.doctor_status_ok else R.string.doctor_status_inactive,
                    ),
                    onClick = {
                        runCatching {
                            context.startActivity(
                                Intent(
                                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    Uri.parse("package:${context.packageName}"),
                                ),
                            )
                        }
                    },
                )
                ArrowPreference(
                    title = stringResource(R.string.doctor_env_battery_title),
                    summary = stringResource(
                        if (batteryIgnored) R.string.doctor_status_battery_ignored else R.string.doctor_status_battery_restricted,
                    ),
                    onClick = {
                        runCatching {
                            context.startActivity(
                                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
                            )
                        }
                    },
                )
            }
            Spacer(modifier = Modifier.height(12.dp))
        }

        item {
            SmallTitle(text = stringResource(R.string.doctor_section_faq_title))
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
            ) {
                faqs.forEachIndexed { idx, faq ->
                    val expanded = expandedFaqId == faq.id
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { expandedFaqId = if (expanded) null else faq.id }
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(faq.titleRes),
                                    style = MiuixTheme.textStyles.body1,
                                    fontWeight = FontWeight.Medium,
                                )
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = stringResource(faq.summaryRes),
                                    style = MiuixTheme.textStyles.footnote1,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            Icon(
                                imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                                contentDescription = null,
                                tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        }
                        AnimatedVisibility(visible = expanded) {
                            Text(
                                text = stringResource(faq.detailRes),
                                style = MiuixTheme.textStyles.body2,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                modifier = Modifier.padding(top = 10.dp),
                            )
                        }
                    }
                    if (idx < faqs.lastIndex) {
                        HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                    }
                }
            }
            Spacer(modifier = Modifier.height(12.dp))
        }

        if (latestCrashPreview != null && latestCrashFile != null) {
            item {
                SmallTitle(text = stringResource(R.string.doctor_section_recent_crash))
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            text = latestCrashFile.name,
                            style = MiuixTheme.textStyles.footnote1,
                            fontWeight = FontWeight.SemiBold,
                            color = MiuixTheme.colorScheme.primary,
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = latestCrashPreview,
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        TextButton(
                            text = stringResource(R.string.doctor_copy_crash_bundle),
                            onClick = {
                                val text = CrashReportStore.buildDiagnosticBundleText(context)
                                val cm = context.getSystemService(ClipboardManager::class.java)
                                cm?.setPrimaryClip(ClipData.newPlainText("Eta Flat Diagnostic", text))
                                Toast.makeText(
                                    context,
                                    context.getString(R.string.crash_copied_toast),
                                    Toast.LENGTH_SHORT,
                                ).show()
                            },
                            cornerRadius = 12.dp,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                Spacer(modifier = Modifier.height(12.dp))
            }
        }

        item {
            SmallTitle(text = stringResource(R.string.doctor_section_support))
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
            ) {
                ArrowPreference(
                    title = stringResource(R.string.doctor_copy_qq_group),
                    summary = "${EtaFlatLinks.QQ_GROUP_NAME} · ${EtaFlatLinks.QQ_GROUP_NUMBER}",
                    onClick = {
                        val cm = context.getSystemService(ClipboardManager::class.java)
                        cm?.setPrimaryClip(ClipData.newPlainText("QQ Group", EtaFlatLinks.QQ_GROUP_NUMBER))
                        Toast.makeText(
                            context,
                            context.getString(R.string.doctor_qq_copied_toast, EtaFlatLinks.QQ_GROUP_NUMBER),
                            Toast.LENGTH_SHORT,
                        ).show()
                    },
                )
                ArrowPreference(
                    title = stringResource(R.string.doctor_open_github_issues),
                    summary = EtaFlatLinks.ISSUES_URL,
                    onClick = {
                        runCatching {
                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(EtaFlatLinks.ISSUES_URL)))
                        }
                    },
                )
            }
            Spacer(modifier = Modifier.height(24.dp))
        }
    }
}

private fun buildSafeDoctorPrompt(
    context: Context,
    accessibilityReady: Boolean,
    overlayReady: Boolean,
    batteryIgnored: Boolean,
    latestCrashPreview: String?,
): String = buildString {
    appendLine("\$eta-flat-doctor 请根据以下本地脱敏环境快照帮我自检与排障：")
    appendLine("- App 版本：${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) / ${context.packageName}")
    appendLine("- 设备系统：${Build.MANUFACTURER} ${Build.MODEL} (Android API ${Build.VERSION.SDK_INT})")
    appendLine("- 无障碍服务：${if (accessibilityReady) "已运行" else "未运行"}")
    appendLine("- 悬浮窗权限：${if (overlayReady) "已授权" else "未授权"}")
    appendLine("- 电池优化白名单：${if (batteryIgnored) "已忽略限制" else "可能受后台限制"}")
    appendLine("- Root 增强：${if (RootAccess.isGranted) "已授权" else "未授权/非Root"}")
    if (!latestCrashPreview.isNullOrBlank()) {
        appendLine("- 最近一次本地崩溃摘要：")
        appendLine("```")
        appendLine(latestCrashPreview.take(1_200))
        appendLine("```")
    }
    appendLine()
    appendLine("如果你需要了解我具体遇到了什么问题，请用 ask_user_question 弹出选项让我点选分支后再给出精准步骤。")
}
