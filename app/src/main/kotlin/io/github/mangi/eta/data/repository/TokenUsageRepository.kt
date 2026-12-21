package io.github.mangi.eta.data.repository

import android.content.Context
import androidx.compose.runtime.Immutable
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.data.db.TokenUsageEntity
import io.github.mangi.eta.data.db.toDomain
import io.github.mangi.eta.data.model.ProviderSetting
import io.github.mangi.eta.ui.model.AgentChatMessageUi
import io.github.mangi.eta.ui.model.AgentMessageUi
import io.github.mangi.eta.ui.model.CacheUsageDiagnostics
import io.github.mangi.eta.ui.model.SystemNoticeMessageUi
import io.github.mangi.eta.ui.model.TokenUsageUi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal enum class TokenUsageTimeRange {
    TODAY,
    LAST_7_DAYS,
    LAST_30_DAYS,
    ALL,
}

@Immutable
internal data class DailyTokenUsagePoint(
    val dayKey: String,
    val label: String,
    val uncachedInputTokens: Long,
    val cachedTokens: Long,
    val outputTokens: Long,
    val reasoningTokens: Long,
    val totalTokens: Long,
    val requestCount: Int,
)

@Immutable
internal data class ModelTokenBreakdown(
    val key: String,
    val displayName: String,
    val secondaryLabel: String,
    val uncachedInputTokens: Long,
    val cachedTokens: Long,
    val outputTokens: Long,
    val totalTokens: Long,
    val requestCount: Int,
)

@Immutable
internal data class ConversationTokenBreakdown(
    val conversationId: String,
    val title: String,
    val totalTokens: Long,
    val cachedTokens: Long,
    val requestCount: Int,
    val lastTimestampMs: Long,
)

@Immutable
internal data class TokenUsageDashboardSnapshot(
    val range: TokenUsageTimeRange,
    val entryCount: Int,
    val todayTotalTokens: Long,
    val totalTokens: Long,
    val totalPromptTokens: Long,
    val uncachedInputTokens: Long,
    val cachedTokens: Long,
    val cacheWriteTokens: Long,
    val outputTokens: Long,
    val reasoningTokens: Long,
    val cacheHitRatePercent: Float,
    val totalSteps: Long,
    val totalLlmMs: Long,
    val totalToolMs: Long,
    val avgTtftMs: Long?,
    val avgOutputTokensPerSec: Double?,
    val dailyPoints: List<DailyTokenUsagePoint>,
    val modelBreakdowns: List<ModelTokenBreakdown>,
    val providerBreakdowns: List<ModelTokenBreakdown>,
    val topConversations: List<ConversationTokenBreakdown>,
)

internal object TokenUsageRepository {
    private val DAY_KEY_FORMATTER: DateTimeFormatter = DateTimeFormatter.ISO_LOCAL_DATE
    private val SHORT_DAY_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("MM/dd", Locale.US)

    suspend fun recordMessages(
        context: Context,
        conversationId: String,
        conversationTitle: String,
        providerId: String,
        providerName: String,
        modelId: String,
        modelName: String,
        messages: List<AgentChatMessageUi>,
        nowMs: Long = System.currentTimeMillis(),
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): Int = withContext(Dispatchers.IO) {
        val entities = buildEntitiesFromMessages(
            conversationId = conversationId,
            conversationTitle = conversationTitle,
            providerId = providerId,
            providerName = providerName,
            modelId = modelId,
            modelName = modelName,
            messages = messages,
            fallbackTimestampMs = nowMs,
            zoneId = zoneId,
        )
        if (entities.isEmpty()) return@withContext 0
        val inserted = EtaDatabase.get(context).tokenUsageDao().insertAllIgnore(entities)
        inserted.count { it > 0L }
    }

    suspend fun backfillFromExistingConversations(
        context: Context,
        zoneId: ZoneId = ZoneId.systemDefault(),
        nowMs: Long = System.currentTimeMillis(),
    ): Int = withContext(Dispatchers.IO) {
        val db = EtaDatabase.get(context)
        val providers = runCatching {
            db.providerDao().providers().map { it.toDomain() }
        }.getOrDefault(emptyList())
        val rows = db.tokenUsageDao().historicalUsageMessageRows()
        if (rows.isEmpty()) return@withContext 0
        val entities = rows.mapNotNull { row ->
            val usage = TokenUsageUi(
                contextTokens = row.contextTokens,
                inputTokens = row.inputTokens,
                outputTokens = row.outputTokens,
                reasoningTokens = row.reasoningTokens,
                cachedTokens = row.cachedTokens,
                cacheWriteTokens = row.cacheWriteTokens,
                requestKind = if (row.type == "system_notice") "system_notice" else "chat",
                stepCount = row.stepCount,
                llmMs = row.llmMs,
                toolMs = row.toolMs,
                ttftMs = row.ttftMs,
                ttftSteps = row.ttftSteps,
                decodeMs = row.decodeMs,
                decodeTokens = row.decodeTokens,
            )
            if (usage.isEmpty) return@mapNotNull null
            val resolved = resolveModelMetadata(providers, row.conversationModelId)
            val timestampMs = when {
                row.createdAt > 0L -> row.createdAt
                row.conversationUpdatedAt > 0L -> row.conversationUpdatedAt
                else -> nowMs
            }
            toEntity(
                conversationId = row.conversationId,
                conversationTitle = row.conversationTitle,
                messageId = row.messageId,
                providerId = resolved.providerId,
                providerName = resolved.providerName,
                modelId = resolved.modelId,
                modelName = resolved.modelName,
                usage = usage,
                timestampMs = timestampMs,
                zoneId = zoneId,
            )
        }
        if (entities.isEmpty()) return@withContext 0
        val inserted = db.tokenUsageDao().insertAllIgnore(entities)
        inserted.count { it > 0L }
    }

    suspend fun loadDashboardSnapshot(
        context: Context,
        range: TokenUsageTimeRange,
        nowMs: Long = System.currentTimeMillis(),
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): TokenUsageDashboardSnapshot = withContext(Dispatchers.IO) {
        val entries = EtaDatabase.get(context).tokenUsageDao().allEntries()
        buildDashboardSnapshot(entries = entries, range = range, nowMs = nowMs, zoneId = zoneId)
    }

    suspend fun exportCsv(
        context: Context,
        range: TokenUsageTimeRange,
        nowMs: Long = System.currentTimeMillis(),
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): String = withContext(Dispatchers.IO) {
        val all = EtaDatabase.get(context).tokenUsageDao().allEntries()
        val filtered = filterEntriesForRange(all, range, nowMs, zoneId)
        formatCsv(filtered)
    }

    suspend fun exportJson(
        context: Context,
        range: TokenUsageTimeRange,
        nowMs: Long = System.currentTimeMillis(),
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): String = withContext(Dispatchers.IO) {
        val all = EtaDatabase.get(context).tokenUsageDao().allEntries()
        val filtered = filterEntriesForRange(all, range, nowMs, zoneId)
        formatJson(filtered)
    }

    suspend fun clearAll(context: Context): Int = withContext(Dispatchers.IO) {
        EtaDatabase.get(context).tokenUsageDao().clearAll()
    }

    internal fun buildEntitiesFromMessages(
        conversationId: String,
        conversationTitle: String,
        providerId: String,
        providerName: String,
        modelId: String,
        modelName: String,
        messages: List<AgentChatMessageUi>,
        fallbackTimestampMs: Long = System.currentTimeMillis(),
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): List<TokenUsageEntity> {
        if (conversationId.isBlank()) return emptyList()
        return messages.mapNotNull { message ->
            val usage: TokenUsageUi?
            val timestampMs: Long
            when (message) {
                is AgentMessageUi -> {
                    if (message.isStreaming) return@mapNotNull null
                    usage = message.usage
                    timestampMs = if (message.createdAt > 0L) message.createdAt else fallbackTimestampMs
                }
                is SystemNoticeMessageUi -> {
                    if (message.running) return@mapNotNull null
                    usage = message.usage
                    timestampMs = fallbackTimestampMs
                }
                else -> return@mapNotNull null
            }
            if (usage == null || usage.isEmpty) return@mapNotNull null
            toEntity(
                conversationId = conversationId,
                conversationTitle = conversationTitle,
                messageId = message.id,
                providerId = providerId,
                providerName = providerName,
                modelId = modelId,
                modelName = modelName,
                usage = usage,
                timestampMs = timestampMs,
                zoneId = zoneId,
            )
        }
    }

    internal fun toEntity(
        conversationId: String,
        conversationTitle: String,
        messageId: String,
        providerId: String,
        providerName: String,
        modelId: String,
        modelName: String,
        usage: TokenUsageUi,
        timestampMs: Long,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): TokenUsageEntity {
        val breakdown = CacheUsageDiagnostics.resolvePromptBreakdown(usage)
        val safeTimestamp = timestampMs.coerceAtLeast(0L)
        val dayKey = dayKeyForTimestamp(safeTimestamp, zoneId)
        return TokenUsageEntity(
            entryKey = "$conversationId:$messageId",
            conversationId = conversationId,
            conversationTitle = conversationTitle.trim(),
            messageId = messageId,
            providerId = providerId.ifBlank { "unknown" },
            providerName = providerName.trim(),
            modelId = modelId.ifBlank { "unknown" },
            modelName = modelName.trim(),
            requestKind = usage.requestKind?.trim().orEmpty().ifBlank { "chat" },
            inputTokens = breakdown.promptTokens.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
            outputTokens = (usage.outputTokens ?: 0).coerceAtLeast(0),
            reasoningTokens = (usage.reasoningTokens ?: 0).coerceAtLeast(0),
            cachedTokens = breakdown.cacheReadTokens.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
            cacheWriteTokens = breakdown.cacheWriteTokens.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
            contextTokens = (usage.contextTokens ?: 0).coerceAtLeast(0),
            stepCount = (usage.stepCount ?: 1).coerceAtLeast(0),
            llmMs = (usage.llmMs ?: 0L).coerceAtLeast(0L),
            toolMs = (usage.toolMs ?: 0L).coerceAtLeast(0L),
            ttftMs = (usage.ttftMs ?: 0L).coerceAtLeast(0L),
            ttftSteps = (usage.ttftSteps ?: 0).coerceAtLeast(0),
            decodeMs = (usage.decodeMs ?: 0L).coerceAtLeast(0L),
            decodeTokens = (usage.decodeTokens ?: 0).coerceAtLeast(0),
            timestampMs = safeTimestamp,
            dayKey = dayKey,
        )
    }

    internal fun buildDashboardSnapshot(
        entries: List<TokenUsageEntity>,
        range: TokenUsageTimeRange,
        nowMs: Long = System.currentTimeMillis(),
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): TokenUsageDashboardSnapshot {
        val todayKey = dayKeyForTimestamp(nowMs, zoneId)
        val todayTotalTokens = entries.asSequence()
            .filter { it.dayKey == todayKey }
            .sumOf { it.inputTokens.toLong() + it.outputTokens.toLong() }

        val filtered = filterEntriesForRange(entries, range, nowMs, zoneId)
        var totalPrompt = 0L
        var totalCached = 0L
        var totalCacheWrite = 0L
        var totalOutput = 0L
        var totalReasoning = 0L
        var totalSteps = 0L
        var totalLlmMs = 0L
        var totalToolMs = 0L
        var totalTtftMs = 0L
        var totalTtftSteps = 0
        var totalDecodeMs = 0L
        var totalDecodeTokens = 0L

        for (item in filtered) {
            totalPrompt += item.inputTokens.toLong()
            totalCached += item.cachedTokens.toLong()
            totalCacheWrite += item.cacheWriteTokens.toLong()
            totalOutput += item.outputTokens.toLong()
            totalReasoning += item.reasoningTokens.toLong()
            totalSteps += item.stepCount.toLong()
            totalLlmMs += item.llmMs
            totalToolMs += item.toolMs
            totalTtftMs += item.ttftMs
            totalTtftSteps += item.ttftSteps
            totalDecodeMs += item.decodeMs
            totalDecodeTokens += item.decodeTokens.toLong()
        }

        val uncachedInput = (totalPrompt - totalCached - totalCacheWrite).coerceAtLeast(0L)
        val totalTokens = totalPrompt + totalOutput
        val cacheHitRate = if (totalPrompt > 0L) {
            ((totalCached.toDouble() / totalPrompt.toDouble()) * 100.0).toFloat().coerceIn(0f, 100f)
        } else {
            0f
        }
        val avgTtftMs = if (totalTtftSteps > 0 && totalTtftMs > 0L) {
            totalTtftMs / totalTtftSteps
        } else {
            null
        }
        val avgOutputTps = if (totalDecodeMs > 0L && totalDecodeTokens > 0L) {
            totalDecodeTokens.toDouble() / (totalDecodeMs.toDouble() / 1_000.0)
        } else {
            null
        }

        val dailyPoints = buildDailyPoints(filtered, range, nowMs, zoneId)
        val modelBreakdowns = filtered
            .groupBy { entry -> entry.modelName.ifBlank { entry.modelId } }
            .map { (name, items) ->
                aggregateBreakdown(
                    key = name,
                    displayName = name,
                    secondaryLabel = items.firstOrNull()?.providerName.orEmpty(),
                    items = items,
                )
            }
            .sortedByDescending { it.totalTokens }

        val providerBreakdowns = filtered
            .groupBy { entry -> entry.providerName.ifBlank { entry.providerId } }
            .map { (name, items) ->
                val modelCount = items.map { it.modelName.ifBlank { it.modelId } }.distinct().size
                aggregateBreakdown(
                    key = name,
                    displayName = name,
                    secondaryLabel = "$modelCount models",
                    items = items,
                )
            }
            .sortedByDescending { it.totalTokens }

        val topConversations = filtered
            .groupBy { it.conversationId }
            .map { (convId, items) ->
                val title = items.asReversed().firstOrNull { it.conversationTitle.isNotBlank() }?.conversationTitle
                    ?: convId.take(8)
                ConversationTokenBreakdown(
                    conversationId = convId,
                    title = title,
                    totalTokens = items.sumOf { it.inputTokens.toLong() + it.outputTokens.toLong() },
                    cachedTokens = items.sumOf { it.cachedTokens.toLong() },
                    requestCount = items.size,
                    lastTimestampMs = items.maxOfOrNull { it.timestampMs } ?: 0L,
                )
            }
            .sortedByDescending { it.totalTokens }
            .take(10)

        return TokenUsageDashboardSnapshot(
            range = range,
            entryCount = filtered.size,
            todayTotalTokens = todayTotalTokens,
            totalTokens = totalTokens,
            totalPromptTokens = totalPrompt,
            uncachedInputTokens = uncachedInput,
            cachedTokens = totalCached,
            cacheWriteTokens = totalCacheWrite,
            outputTokens = totalOutput,
            reasoningTokens = totalReasoning,
            cacheHitRatePercent = cacheHitRate,
            totalSteps = totalSteps,
            totalLlmMs = totalLlmMs,
            totalToolMs = totalToolMs,
            avgTtftMs = avgTtftMs,
            avgOutputTokensPerSec = avgOutputTps,
            dailyPoints = dailyPoints,
            modelBreakdowns = modelBreakdowns,
            providerBreakdowns = providerBreakdowns,
            topConversations = topConversations,
        )
    }

    internal fun filterEntriesForRange(
        entries: List<TokenUsageEntity>,
        range: TokenUsageTimeRange,
        nowMs: Long,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): List<TokenUsageEntity> {
        if (range == TokenUsageTimeRange.ALL) return entries
        val today = Instant.ofEpochMilli(nowMs).atZone(zoneId).toLocalDate()
        val startDate = when (range) {
            TokenUsageTimeRange.TODAY -> today
            TokenUsageTimeRange.LAST_7_DAYS -> today.minusDays(6)
            TokenUsageTimeRange.LAST_30_DAYS -> today.minusDays(29)
            TokenUsageTimeRange.ALL -> LocalDate.MIN
        }
        val startDayKey = startDate.format(DAY_KEY_FORMATTER)
        return entries.filter { it.dayKey >= startDayKey }
    }

    internal fun formatCsv(entries: List<TokenUsageEntity>): String {
        val sb = StringBuilder()
        sb.appendLine(
            "timestamp_ms,day_key,conversation_id,conversation_title,provider_name,model_name," +
                "request_kind,input_tokens,cached_tokens,cache_write_tokens,output_tokens," +
                "reasoning_tokens,total_tokens,step_count,llm_ms,tool_ms,ttft_ms,decode_ms,decode_tokens"
        )
        entries.forEach { e ->
            val total = e.inputTokens.toLong() + e.outputTokens.toLong()
            sb.append(e.timestampMs).append(',')
                .append(csvCell(e.dayKey)).append(',')
                .append(csvCell(e.conversationId)).append(',')
                .append(csvCell(e.conversationTitle)).append(',')
                .append(csvCell(e.providerName.ifBlank { e.providerId })).append(',')
                .append(csvCell(e.modelName.ifBlank { e.modelId })).append(',')
                .append(csvCell(e.requestKind)).append(',')
                .append(e.inputTokens).append(',')
                .append(e.cachedTokens).append(',')
                .append(e.cacheWriteTokens).append(',')
                .append(e.outputTokens).append(',')
                .append(e.reasoningTokens).append(',')
                .append(total).append(',')
                .append(e.stepCount).append(',')
                .append(e.llmMs).append(',')
                .append(e.toolMs).append(',')
                .append(e.ttftMs).append(',')
                .append(e.decodeMs).append(',')
                .append(e.decodeTokens).append('\n')
        }
        return sb.toString()
    }

    internal fun formatJson(entries: List<TokenUsageEntity>): String {
        val array = JSONArray()
        entries.forEach { e ->
            array.put(
                JSONObject()
                    .put("entryKey", e.entryKey)
                    .put("timestampMs", e.timestampMs)
                    .put("dayKey", e.dayKey)
                    .put("conversationId", e.conversationId)
                    .put("conversationTitle", e.conversationTitle)
                    .put("providerId", e.providerId)
                    .put("providerName", e.providerName)
                    .put("modelId", e.modelId)
                    .put("modelName", e.modelName)
                    .put("requestKind", e.requestKind)
                    .put("inputTokens", e.inputTokens)
                    .put("cachedTokens", e.cachedTokens)
                    .put("cacheWriteTokens", e.cacheWriteTokens)
                    .put("outputTokens", e.outputTokens)
                    .put("reasoningTokens", e.reasoningTokens)
                    .put("totalTokens", e.inputTokens.toLong() + e.outputTokens.toLong())
                    .put("stepCount", e.stepCount)
                    .put("llmMs", e.llmMs)
                    .put("toolMs", e.toolMs)
                    .put("ttftMs", e.ttftMs)
                    .put("decodeMs", e.decodeMs)
                    .put("decodeTokens", e.decodeTokens)
            )
        }
        return JSONObject()
            .put("count", entries.size)
            .put("entries", array)
            .toString(2)
    }

    private fun buildDailyPoints(
        filtered: List<TokenUsageEntity>,
        range: TokenUsageTimeRange,
        nowMs: Long,
        zoneId: ZoneId,
    ): List<DailyTokenUsagePoint> {
        val grouped = filtered.groupBy { it.dayKey }
        val today = Instant.ofEpochMilli(nowMs).atZone(zoneId).toLocalDate()
        val orderedDayKeys: List<String> = when (range) {
            TokenUsageTimeRange.TODAY -> listOf(today.format(DAY_KEY_FORMATTER))
            TokenUsageTimeRange.LAST_7_DAYS -> (6L downTo 0L).map { today.minusDays(it).format(DAY_KEY_FORMATTER) }
            TokenUsageTimeRange.LAST_30_DAYS -> (29L downTo 0L).map { today.minusDays(it).format(DAY_KEY_FORMATTER) }
            TokenUsageTimeRange.ALL -> grouped.keys.sorted().takeLast(30)
        }
        return orderedDayKeys.map { dayKey ->
            val items = grouped[dayKey].orEmpty()
            var prompt = 0L
            var cached = 0L
            var write = 0L
            var output = 0L
            var reasoning = 0L
            items.forEach {
                prompt += it.inputTokens.toLong()
                cached += it.cachedTokens.toLong()
                write += it.cacheWriteTokens.toLong()
                output += it.outputTokens.toLong()
                reasoning += it.reasoningTokens.toLong()
            }
            val uncached = (prompt - cached - write).coerceAtLeast(0L)
            val label = runCatching {
                LocalDate.parse(dayKey, DAY_KEY_FORMATTER).format(SHORT_DAY_FORMATTER)
            }.getOrDefault(dayKey)
            DailyTokenUsagePoint(
                dayKey = dayKey,
                label = label,
                uncachedInputTokens = uncached,
                cachedTokens = cached,
                outputTokens = output,
                reasoningTokens = reasoning,
                totalTokens = prompt + output,
                requestCount = items.size,
            )
        }
    }

    private fun aggregateBreakdown(
        key: String,
        displayName: String,
        secondaryLabel: String,
        items: List<TokenUsageEntity>,
    ): ModelTokenBreakdown {
        var prompt = 0L
        var cached = 0L
        var write = 0L
        var output = 0L
        items.forEach {
            prompt += it.inputTokens.toLong()
            cached += it.cachedTokens.toLong()
            write += it.cacheWriteTokens.toLong()
            output += it.outputTokens.toLong()
        }
        val uncached = (prompt - cached - write).coerceAtLeast(0L)
        return ModelTokenBreakdown(
            key = key,
            displayName = displayName,
            secondaryLabel = secondaryLabel,
            uncachedInputTokens = uncached,
            cachedTokens = cached,
            outputTokens = output,
            totalTokens = prompt + output,
            requestCount = items.size,
        )
    }

    private fun dayKeyForTimestamp(timestampMs: Long, zoneId: ZoneId): String =
        Instant.ofEpochMilli(timestampMs).atZone(zoneId).toLocalDate().format(DAY_KEY_FORMATTER)

    private fun csvCell(raw: String): String {
        val escaped = raw.replace("\"", "\"\"")
        return "\"$escaped\""
    }

    private data class ResolvedModelMeta(
        val providerId: String,
        val providerName: String,
        val modelId: String,
        val modelName: String,
    )

    private fun resolveModelMetadata(
        providers: List<ProviderSetting>,
        conversationModelId: String?,
    ): ResolvedModelMeta {
        if (!conversationModelId.isNullOrBlank()) {
            for (provider in providers) {
                val model = provider.models.firstOrNull {
                    it.id == conversationModelId || it.modelId == conversationModelId
                }
                if (model != null) {
                    return ResolvedModelMeta(
                        providerId = provider.id,
                        providerName = provider.name.ifBlank { provider.id },
                        modelId = model.modelId.ifBlank { model.id },
                        modelName = model.displayName.ifBlank { model.modelId.ifBlank { model.id } },
                    )
                }
            }
        }
        return ResolvedModelMeta(
            providerId = "unknown",
            providerName = "Unknown",
            modelId = conversationModelId?.takeIf { it.isNotBlank() } ?: "unknown",
            modelName = conversationModelId?.takeIf { it.isNotBlank() } ?: "Unknown",
        )
    }
}
