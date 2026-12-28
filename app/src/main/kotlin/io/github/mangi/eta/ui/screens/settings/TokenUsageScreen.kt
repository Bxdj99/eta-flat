package io.github.mangi.eta.ui.screens.settings

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.eta.R
import io.github.mangi.eta.data.repository.AppearanceSettingsRepository
import io.github.mangi.eta.data.repository.DailyTokenUsagePoint
import io.github.mangi.eta.data.repository.ModelTokenBreakdown
import io.github.mangi.eta.data.repository.TokenUsageDashboardSnapshot
import io.github.mangi.eta.data.repository.TokenUsageRepository
import io.github.mangi.eta.data.repository.TokenUsageTimeRange
import io.github.mangi.eta.ui.app.LocalAppearanceSettings
import io.github.mangi.eta.ui.components.DialogActions
import io.github.mangi.eta.ui.components.ScaffoldPage
import io.github.mangi.eta.ui.components.StatusError
import io.github.mangi.eta.ui.components.StatusWarning
import io.github.mangi.eta.ui.components.chat.formatStatDuration
import io.github.mangi.eta.ui.components.chat.formatTokensPerSecond
import io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.glass.GlassTextField
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.text.NumberFormat
import java.util.Locale

@Composable
internal fun TokenUsageScreen(
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val appearance = LocalAppearanceSettings.current
    val scope = rememberCoroutineScope()

    var selectedRange by remember { mutableStateOf(TokenUsageTimeRange.LAST_7_DAYS) }
    var snapshot by remember { mutableStateOf<TokenUsageDashboardSnapshot?>(null) }
    var breakdownTab by remember { mutableIntStateOf(0) } // 0 = model, 1 = provider
    var selectedDayIndex by remember { mutableIntStateOf(-1) }
    var showBudgetDialog by remember { mutableStateOf(false) }
    var showClearDialog by remember { mutableStateOf(false) }
    var isBackfilling by remember { mutableStateOf(false) }
    var reloadNonce by remember { mutableIntStateOf(0) }
    var autoBackfilled by remember { mutableStateOf(false) }

    val csvExporter = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/csv"),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    val content = TokenUsageRepository.exportCsv(context, selectedRange)
                    context.contentResolver.openOutputStream(uri)?.use { stream ->
                        stream.write(content.toByteArray(Charsets.UTF_8))
                    } ?: error("OpenOutputStream failed")
                }.isSuccess
            }
            Toast.makeText(
                context,
                context.getString(if (ok) R.string.token_usage_export_success else R.string.token_usage_export_failed),
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    val jsonExporter = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    val content = TokenUsageRepository.exportJson(context, selectedRange)
                    context.contentResolver.openOutputStream(uri)?.use { stream ->
                        stream.write(content.toByteArray(Charsets.UTF_8))
                    } ?: error("OpenOutputStream failed")
                }.isSuccess
            }
            Toast.makeText(
                context,
                context.getString(if (ok) R.string.token_usage_export_success else R.string.token_usage_export_failed),
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    LaunchedEffect(selectedRange, reloadNonce) {
        if (!autoBackfilled) {
            autoBackfilled = true
            withContext(Dispatchers.IO) {
                runCatching { TokenUsageRepository.backfillFromExistingConversations(context) }
            }
        }
        val loaded = TokenUsageRepository.loadDashboardSnapshot(context, selectedRange)
        snapshot = loaded
        selectedDayIndex = loaded.dailyPoints.indexOfLast { it.totalTokens > 0L }
            .let { if (it >= 0) it else loaded.dailyPoints.lastIndex }
    }

    val currentSnapshot = snapshot
    val primaryColor = MiuixTheme.colorScheme.primary
    val cacheColor = Color(0xFF26A69A)
    val outputColor = Color(0xFFAB47BC)

    ScaffoldPage(
        title = stringResource(R.string.token_usage_title),
        onBack = onBack,
    ) {
        item {
            Spacer(modifier = Modifier.height(6.dp))
            RangeSelectorRow(
                selectedRange = selectedRange,
                onSelect = { selectedRange = it },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
            )
            Spacer(modifier = Modifier.height(12.dp))
        }

        if (currentSnapshot != null) {
            item {
                DailyBudgetCard(
                    todayTokens = currentSnapshot.todayTotalTokens,
                    dailyBudget = appearance.dailyTokenBudget,
                    onEditBudget = { showBudgetDialog = true },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                )
                Spacer(modifier = Modifier.height(12.dp))
            }

            item {
                OverviewKpiGrid(
                    snapshot = currentSnapshot,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                )
                Spacer(modifier = Modifier.height(12.dp))
            }

            if (currentSnapshot.dailyPoints.isNotEmpty()) {
                item {
                    SmallTitle(text = stringResource(R.string.token_usage_daily_trend))
                    DailyTrendCard(
                        points = currentSnapshot.dailyPoints,
                        selectedIndex = selectedDayIndex,
                        onSelectDay = { selectedDayIndex = it },
                        inputColor = primaryColor,
                        cachedColor = cacheColor,
                        outputColor = outputColor,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp),
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                }
            }

            item {
                SmallTitle(text = stringResource(R.string.token_usage_distribution_title))
                DistributionCard(
                    selectedTab = breakdownTab,
                    onSelectTab = { breakdownTab = it },
                    breakdowns = if (breakdownTab == 0) {
                        currentSnapshot.modelBreakdowns
                    } else {
                        currentSnapshot.providerBreakdowns
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                )
                Spacer(modifier = Modifier.height(12.dp))
            }

            if (currentSnapshot.topConversations.isNotEmpty()) {
                item {
                    SmallTitle(text = stringResource(R.string.token_usage_top_conversations))
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp),
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            currentSnapshot.topConversations.forEachIndexed { index, conv ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Row(
                                        modifier = Modifier.weight(1f),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            text = "${index + 1}.",
                                            style = MiuixTheme.textStyles.footnote1,
                                            fontWeight = FontWeight.SemiBold,
                                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                            modifier = Modifier.width(24.dp),
                                        )
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = conv.title.ifBlank { conv.conversationId },
                                                style = MiuixTheme.textStyles.body2,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            Text(
                                                text = stringResource(
                                                    R.string.token_usage_conv_meta,
                                                    conv.requestCount,
                                                    formatCompactTokens(conv.cachedTokens),
                                                ),
                                                style = MiuixTheme.textStyles.footnote1,
                                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                            )
                                        }
                                    }
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = "${formatCompactTokens(conv.totalTokens)} tok",
                                        style = MiuixTheme.textStyles.body2,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MiuixTheme.colorScheme.primary,
                                    )
                                }
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(12.dp))
                }
            } else if (currentSnapshot.entryCount == 0) {
                item {
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.token_usage_empty_hint),
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            modifier = Modifier.padding(16.dp),
                        )
                    }
                    Spacer(modifier = Modifier.height(12.dp))
                }
            }
        }

        item {
            SmallTitle(text = stringResource(R.string.token_usage_manage_section))
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
            ) {
                ArrowPreference(
                    title = if (isBackfilling) {
                        stringResource(R.string.token_usage_backfilling)
                    } else {
                        stringResource(R.string.token_usage_backfill_title)
                    },
                    summary = stringResource(R.string.token_usage_backfill_summary),
                    enabled = !isBackfilling,
                    onClick = {
                        isBackfilling = true
                        scope.launch {
                            val count = withContext(Dispatchers.IO) {
                                runCatching {
                                    TokenUsageRepository.backfillFromExistingConversations(context)
                                }.getOrDefault(0)
                            }
                            isBackfilling = false
                            reloadNonce++
                            Toast.makeText(
                                context,
                                context.getString(R.string.token_usage_backfill_done, count),
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                    },
                )
                ArrowPreference(
                    title = stringResource(R.string.token_usage_export_csv),
                    onClick = { csvExporter.launch("eta-token-usage.csv") },
                )
                ArrowPreference(
                    title = stringResource(R.string.token_usage_export_json),
                    onClick = { jsonExporter.launch("eta-token-usage.json") },
                )
                ArrowPreference(
                    title = stringResource(R.string.token_usage_clear_title),
                    summary = stringResource(R.string.token_usage_clear_summary),
                    onClick = { showClearDialog = true },
                )
            }
            Spacer(modifier = Modifier.height(24.dp))
        }
    }

    val backdrop = currentGlassOverlayBackdrop()
    val budgetInputState = remember(showBudgetDialog, appearance.dailyTokenBudget) {
        TextFieldState(
            if (appearance.dailyTokenBudget > 0L) appearance.dailyTokenBudget.toString() else "",
        )
    }
    GlassDialog(
        show = showBudgetDialog,
        backdrop = backdrop,
        title = stringResource(R.string.token_usage_budget_dialog_title),
        summary = stringResource(R.string.token_usage_budget_dialog_summary),
        onDismissRequest = { showBudgetDialog = false },
    ) {
        Column {
            GlassTextField(
                state = budgetInputState,
                lineLimits = TextFieldLineLimits.SingleLine,
                label = stringResource(R.string.token_usage_budget_input_hint),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth(),
            )
            DialogActions(
                confirmText = stringResource(R.string.action_save),
                onCancel = { showBudgetDialog = false },
                onConfirm = {
                    val parsed = budgetInputState.text.toString().trim().toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                    scope.launch {
                        AppearanceSettingsRepository.update { it.copy(dailyTokenBudget = parsed) }
                    }
                    showBudgetDialog = false
                },
                modifier = Modifier.padding(top = 16.dp),
            )
        }
    }

    GlassDialog(
        show = showClearDialog,
        backdrop = backdrop,
        title = stringResource(R.string.token_usage_clear_title),
        summary = stringResource(R.string.token_usage_clear_confirm),
        onDismissRequest = { showClearDialog = false },
    ) {
        DialogActions(
            confirmText = stringResource(R.string.action_delete),
            onCancel = { showClearDialog = false },
            onConfirm = {
                showClearDialog = false
                scope.launch {
                    withContext(Dispatchers.IO) { TokenUsageRepository.clearAll(context) }
                    reloadNonce++
                    Toast.makeText(
                        context,
                        context.getString(R.string.token_usage_cleared_toast),
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            },
        )
    }
}

@Composable
private fun RangeSelectorRow(
    selectedRange: TokenUsageTimeRange,
    onSelect: (TokenUsageTimeRange) -> Unit,
    modifier: Modifier = Modifier,
) {
    val options = listOf(
        TokenUsageTimeRange.TODAY to R.string.token_usage_range_today,
        TokenUsageTimeRange.LAST_7_DAYS to R.string.token_usage_range_7d,
        TokenUsageTimeRange.LAST_30_DAYS to R.string.token_usage_range_30d,
        TokenUsageTimeRange.ALL to R.string.token_usage_range_all,
    )
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        options.forEach { (range, labelRes) ->
            val selected = range == selectedRange
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(14.dp))
                    .background(
                        if (selected) MiuixTheme.colorScheme.primary
                        else MiuixTheme.colorScheme.surfaceContainer,
                    )
                    .clickable { onSelect(range) }
                    .padding(vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = stringResource(labelRes),
                    style = MiuixTheme.textStyles.footnote1,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                    color = if (selected) Color.White else MiuixTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun DailyBudgetCard(
    todayTokens: Long,
    dailyBudget: Long,
    onEditBudget: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val progress = if (dailyBudget > 0L) {
        (todayTokens.toFloat() / dailyBudget.toFloat()).coerceIn(0f, 1f)
    } else {
        0f
    }
    val barColor = when {
        dailyBudget <= 0L -> MiuixTheme.colorScheme.primary
        todayTokens >= dailyBudget -> StatusError
        todayTokens >= (dailyBudget * 0.85f) -> StatusWarning
        else -> MiuixTheme.colorScheme.primary
    }
    Card(modifier = modifier) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.token_usage_today_budget_title),
                        style = MiuixTheme.textStyles.subtitle,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = if (dailyBudget > 0L) {
                            stringResource(
                                R.string.token_usage_budget_progress_text,
                                formatExactLongTokens(todayTokens),
                                formatExactLongTokens(dailyBudget),
                            )
                        } else {
                            stringResource(
                                R.string.token_usage_today_only_text,
                                formatExactLongTokens(todayTokens),
                            )
                        },
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
                TextButton(
                    text = stringResource(R.string.token_usage_budget_edit_btn),
                    onClick = onEditBudget,
                    minWidth = 0.dp,
                    minHeight = 30.dp,
                    cornerRadius = 15.dp,
                    insideMargin = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                )
            }
            if (dailyBudget > 0L) {
                Spacer(modifier = Modifier.height(10.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(8.dp)
                        .clip(CircleShape)
                        .background(MiuixTheme.colorScheme.onSurface.copy(alpha = 0.08f)),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(progress)
                            .height(8.dp)
                            .clip(CircleShape)
                            .background(barColor),
                    )
                }
            }
        }
    }
}

@Composable
private fun OverviewKpiGrid(
    snapshot: TokenUsageDashboardSnapshot,
    modifier: Modifier = Modifier,
) {
    val tpsText = snapshot.avgOutputTokensPerSec?.let { "${formatTokensPerSecond(it)} tok/s" } ?: "--"
    val ttftText = snapshot.avgTtftMs?.let { formatStatDuration(it) } ?: "--"
    val totalTimeMs = snapshot.totalLlmMs + snapshot.totalToolMs

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            KpiCard(
                label = stringResource(R.string.token_usage_kpi_total),
                value = formatCompactTokens(snapshot.totalTokens),
                subValue = stringResource(
                    R.string.token_usage_kpi_in_out,
                    formatCompactTokens(snapshot.totalPromptTokens),
                    formatCompactTokens(snapshot.outputTokens),
                ),
                modifier = Modifier.weight(1f),
            )
            KpiCard(
                label = stringResource(R.string.token_usage_kpi_cache_hit),
                value = String.format(Locale.US, "%.1f%%", snapshot.cacheHitRatePercent),
                subValue = stringResource(
                    R.string.token_usage_kpi_cached_saved,
                    formatCompactTokens(snapshot.cachedTokens),
                ),
                modifier = Modifier.weight(1f),
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            KpiCard(
                label = stringResource(R.string.token_usage_kpi_speed),
                value = tpsText,
                subValue = stringResource(R.string.token_usage_kpi_ttft, ttftText),
                modifier = Modifier.weight(1f),
            )
            KpiCard(
                label = stringResource(R.string.token_usage_kpi_activity),
                value = stringResource(R.string.token_usage_kpi_requests, snapshot.entryCount),
                subValue = stringResource(
                    R.string.token_usage_kpi_steps_time,
                    snapshot.totalSteps,
                    if (totalTimeMs > 0L) formatStatDuration(totalTimeMs) else "--",
                ),
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun KpiCard(
    label: String,
    value: String,
    subValue: String,
    modifier: Modifier = Modifier,
) {
    Card(modifier = modifier) {
        Column(modifier = Modifier.padding(14.dp)) {
            Text(
                text = label,
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = value,
                style = MiuixTheme.textStyles.title3,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = subValue,
                style = MiuixTheme.textStyles.footnote1.copy(fontSize = 11.sp),
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun DailyTrendCard(
    points: List<DailyTokenUsagePoint>,
    selectedIndex: Int,
    onSelectDay: (Int) -> Unit,
    inputColor: Color,
    cachedColor: Color,
    outputColor: Color,
    modifier: Modifier = Modifier,
) {
    val maxTotal = remember(points) {
        (points.maxOfOrNull { it.totalTokens } ?: 0L).coerceAtLeast(1L)
    }
    val trackColor = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.06f)
    val selectedHighlight = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.14f)
    val activePoint = points.getOrNull(selectedIndex) ?: points.lastOrNull()

    Card(modifier = modifier) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                LegendDot(color = inputColor, label = stringResource(R.string.token_usage_legend_input))
                LegendDot(color = cachedColor, label = stringResource(R.string.token_usage_legend_cached))
                LegendDot(color = outputColor, label = stringResource(R.string.token_usage_legend_output))
            }

            Spacer(modifier = Modifier.height(12.dp))

            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(128.dp)
                    .pointerInput(points) {
                        detectTapGestures { tap ->
                            if (points.isEmpty()) return@detectTapGestures
                            val slotWidth = size.width.toFloat() / points.size.toFloat()
                            val index = (tap.x / slotWidth).toInt().coerceIn(0, points.lastIndex)
                            onSelectDay(index)
                        }
                    },
            ) {
                val count = points.size
                if (count <= 0) return@Canvas
                val slotWidth = size.width / count.toFloat()
                val barWidth = (slotWidth * 0.56f).coerceIn(4f, 32f)
                val heightF = size.height
                val radius = CornerRadius(4f, 4f)
                val maxF = maxTotal.toFloat()

                for (i in 0 until count) {
                    val point = points[i]
                    val left = i * slotWidth + (slotWidth - barWidth) * 0.5f
                    if (i == selectedIndex) {
                        drawRoundRect(
                            color = selectedHighlight,
                            topLeft = Offset(i * slotWidth + 2f, 0f),
                            size = Size((slotWidth - 4f).coerceAtLeast(1f), heightF),
                            cornerRadius = CornerRadius(8f, 8f),
                        )
                    }
                    drawRoundRect(
                        color = trackColor,
                        topLeft = Offset(left, 0f),
                        size = Size(barWidth, heightF),
                        cornerRadius = radius,
                    )
                    if (point.totalTokens <= 0L) continue
                    val totalH = ((point.totalTokens.toFloat() / maxF) * heightF).coerceIn(4f, heightF)
                    var cursorBottom = heightF

                    val outH = (point.outputTokens.toFloat() / point.totalTokens.toFloat()) * totalH
                    val cacheH = (point.cachedTokens.toFloat() / point.totalTokens.toFloat()) * totalH
                    val inH = (totalH - outH - cacheH).coerceAtLeast(0f)

                    if (outH > 0.5f) {
                        drawRect(
                            color = outputColor,
                            topLeft = Offset(left, cursorBottom - outH),
                            size = Size(barWidth, outH),
                        )
                        cursorBottom -= outH
                    }
                    if (cacheH > 0.5f) {
                        drawRect(
                            color = cachedColor,
                            topLeft = Offset(left, cursorBottom - cacheH),
                            size = Size(barWidth, cacheH),
                        )
                        cursorBottom -= cacheH
                    }
                    if (inH > 0.5f) {
                        drawRect(
                            color = inputColor,
                            topLeft = Offset(left, cursorBottom - inH),
                            size = Size(barWidth, inH),
                        )
                    }
                }
            }

            if (activePoint != null) {
                Spacer(modifier = Modifier.height(10.dp))
                Text(
                    text = stringResource(
                        R.string.token_usage_selected_day_detail,
                        activePoint.label,
                        formatExactLongTokens(activePoint.totalTokens),
                        formatCompactTokens(activePoint.uncachedInputTokens),
                        formatCompactTokens(activePoint.cachedTokens),
                        formatCompactTokens(activePoint.outputTokens),
                        activePoint.requestCount,
                    ),
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
        }
    }
}

@Composable
private fun LegendDot(color: Color, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(color),
        )
        Spacer(modifier = Modifier.width(5.dp))
        Text(
            text = label,
            style = MiuixTheme.textStyles.footnote1,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
    }
}

@Composable
private fun DistributionCard(
    selectedTab: Int,
    onSelectTab: (Int) -> Unit,
    breakdowns: List<ModelTokenBreakdown>,
    modifier: Modifier = Modifier,
) {
    val maxTokens = remember(breakdowns) {
        (breakdowns.maxOfOrNull { it.totalTokens } ?: 0L).coerceAtLeast(1L)
    }
    Card(modifier = modifier) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(MiuixTheme.colorScheme.surfaceContainer)
                    .padding(3.dp),
            ) {
                val tabs = listOf(
                    0 to R.string.token_usage_tab_models,
                    1 to R.string.token_usage_tab_providers,
                )
                tabs.forEach { (idx, labelRes) ->
                    val selected = selectedTab == idx
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (selected) MiuixTheme.colorScheme.surface else Color.Transparent)
                            .then(
                                if (selected) {
                                    Modifier.border(
                                        width = 0.5.dp,
                                        color = MiuixTheme.colorScheme.outline.copy(alpha = 0.3f),
                                        shape = RoundedCornerShape(10.dp),
                                    )
                                } else {
                                    Modifier
                                },
                            )
                            .clickable { onSelectTab(idx) }
                            .padding(vertical = 6.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = stringResource(labelRes),
                            style = MiuixTheme.textStyles.footnote1,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (selected) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            if (breakdowns.isEmpty()) {
                Text(
                    text = stringResource(R.string.token_usage_no_records_range),
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    breakdowns.take(12).forEach { item ->
                        val ratio = (item.totalTokens.toFloat() / maxTokens.toFloat()).coerceIn(0.03f, 1f)
                        Column {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = item.displayName,
                                        style = MiuixTheme.textStyles.body2,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (item.secondaryLabel.isNotBlank()) {
                                        Text(
                                            text = "${item.secondaryLabel} · ${item.requestCount} req",
                                            style = MiuixTheme.textStyles.footnote1.copy(fontSize = 11.sp),
                                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                        )
                                    }
                                }
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = "${formatCompactTokens(item.totalTokens)} tok",
                                    style = MiuixTheme.textStyles.body2,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                            Spacer(modifier = Modifier.height(4.dp))
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(5.dp)
                                    .clip(CircleShape)
                                    .background(MiuixTheme.colorScheme.onSurface.copy(alpha = 0.08f)),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth(ratio)
                                        .height(5.dp)
                                        .clip(CircleShape)
                                        .background(MiuixTheme.colorScheme.primary),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun formatCompactTokens(tokens: Long): String = when {
    tokens >= 1_000_000_000L -> String.format(Locale.US, "%.2fB", tokens / 1_000_000_000.0)
    tokens >= 1_000_000L -> String.format(Locale.US, "%.2fM", tokens / 1_000_000.0)
    tokens >= 10_000L -> String.format(Locale.US, "%.1fK", tokens / 1_000.0)
    tokens >= 1_000L -> String.format(Locale.US, "%.2fK", tokens / 1_000.0)
    else -> tokens.toString()
}

private fun formatExactLongTokens(tokens: Long): String =
    NumberFormat.getIntegerInstance(Locale.getDefault()).format(tokens)
