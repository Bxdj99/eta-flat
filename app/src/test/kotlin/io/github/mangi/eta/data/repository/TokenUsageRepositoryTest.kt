package io.github.mangi.eta.data.repository

import android.content.Context
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.data.db.TokenUsageEntity
import io.github.mangi.eta.ui.model.AgentMessageUi
import io.github.mangi.eta.ui.model.TokenUsageUi
import io.github.mangi.eta.ui.model.UserMessageUi
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.ZoneOffset

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class TokenUsageRepositoryTest {

    private val context: Context by lazy { RuntimeEnvironment.getApplication() }

    @After
    fun tearDown(): Unit = runBlocking {
        TokenUsageRepository.clearAll(context)
    }

    @Test
    fun recordMessagesIsIdempotentAndSkipsStreamingOrEmptyUsage(): Unit = runBlocking {
        val nowMs = 1_765_500_000_000L
        val messages = listOf(
            UserMessageUi(id = "u-1", content = "你好"),
            AgentMessageUi(
                id = "a-streaming",
                content = "正在输出",
                isStreaming = true,
                usage = TokenUsageUi(inputTokens = 100, outputTokens = 20),
            ),
            AgentMessageUi(
                id = "a-done",
                content = "完成了",
                isStreaming = false,
                usage = TokenUsageUi(
                    inputTokens = 1_000,
                    cachedTokens = 600,
                    outputTokens = 200,
                    reasoningTokens = 40,
                    stepCount = 2,
                    llmMs = 1_200L,
                    ttftMs = 300L,
                    ttftSteps = 1,
                    decodeMs = 1_000L,
                    decodeTokens = 200,
                ),
                createdAt = nowMs,
            ),
        )

        val firstInserted = TokenUsageRepository.recordMessages(
            context = context,
            conversationId = "conv-1",
            conversationTitle = "测试会话",
            providerId = "prov-1",
            providerName = "OpenAI",
            modelId = "gpt-5",
            modelName = "GPT-5",
            messages = messages,
            nowMs = nowMs,
            zoneId = ZoneOffset.UTC,
        )
        val secondInserted = TokenUsageRepository.recordMessages(
            context = context,
            conversationId = "conv-1",
            conversationTitle = "测试会话",
            providerId = "prov-1",
            providerName = "OpenAI",
            modelId = "gpt-5",
            modelName = "GPT-5",
            messages = messages,
            nowMs = nowMs,
            zoneId = ZoneOffset.UTC,
        )

        assertEquals(1, firstInserted)
        assertEquals(0, secondInserted)

        val snapshot = TokenUsageRepository.loadDashboardSnapshot(
            context = context,
            range = TokenUsageTimeRange.ALL,
            nowMs = nowMs,
            zoneId = ZoneOffset.UTC,
        )
        assertEquals(1, snapshot.entryCount)
        assertEquals(1_200L, snapshot.totalTokens)
        assertEquals(600L, snapshot.cachedTokens)
        assertEquals(60f, snapshot.cacheHitRatePercent, 0.1f)
        assertEquals(300L, snapshot.avgTtftMs)
        assertNotNull(snapshot.avgOutputTokensPerSec)
        assertEquals(200.0, snapshot.avgOutputTokensPerSec!!, 0.1)
    }

    @Test
    fun dashboardSnapshotFiltersTimeRangesAndExportsCsvJson() {
        val nowMs = Instant.parse("2026-12-12T10:00:00Z").toEpochMilli()
        val twoDaysAgoMs = Instant.parse("2026-12-10T10:00:00Z").toEpochMilli()
        val twentyDaysAgoMs = Instant.parse("2026-11-22T10:00:00Z").toEpochMilli()
        val entries = listOf(
            entry(id = 1L, convId = "c1", title = "今天", model = "GPT-5", input = 500, cached = 250, output = 100, ts = nowMs, dayKey = "2026-12-12"),
            entry(id = 2L, convId = "c2", title = "两天前", model = "Claude 4", input = 1_000, cached = 0, output = 300, ts = twoDaysAgoMs, dayKey = "2026-12-10"),
            entry(id = 3L, convId = "c3", title = "二十天前", model = "GPT-5", input = 2_000, cached = 1_000, output = 500, ts = twentyDaysAgoMs, dayKey = "2026-11-22"),
        )

        val today = TokenUsageRepository.buildDashboardSnapshot(entries, TokenUsageTimeRange.TODAY, nowMs, ZoneOffset.UTC)
        assertEquals(1, today.entryCount)
        assertEquals(600L, today.totalTokens)
        assertEquals(600L, today.todayTotalTokens)

        val last7 = TokenUsageRepository.buildDashboardSnapshot(entries, TokenUsageTimeRange.LAST_7_DAYS, nowMs, ZoneOffset.UTC)
        assertEquals(2, last7.entryCount)
        assertEquals(1_900L, last7.totalTokens)
        assertEquals(7, last7.dailyPoints.size)

        val last30 = TokenUsageRepository.buildDashboardSnapshot(entries, TokenUsageTimeRange.LAST_30_DAYS, nowMs, ZoneOffset.UTC)
        assertEquals(3, last30.entryCount)
        assertEquals(4_400L, last30.totalTokens)
        assertEquals("GPT-5", last30.modelBreakdowns.first().displayName)

        val csv = TokenUsageRepository.formatCsv(entries)
        assertTrue(csv.contains("timestamp_ms,day_key"))
        assertTrue(csv.contains("GPT-5"))

        val json = TokenUsageRepository.formatJson(entries)
        assertTrue(json.contains("\"count\": 3"))
        assertTrue(json.contains("Claude 4"))
    }

    @Test
    fun clearAllRemovesEntriesFromDatabase(): Unit = runBlocking {
        val db = EtaDatabase.get(context)
        db.tokenUsageDao().insertIgnore(
            entry(
                id = 0L,
                convId = "c-clear",
                title = "Clear Test",
                model = "GPT-5",
                input = 100,
                cached = 50,
                output = 25,
                ts = 1_765_500_000_000L,
                dayKey = "2026-12-12",
            )
        )
        assertEquals(1, db.tokenUsageDao().count())
        TokenUsageRepository.clearAll(context)
        assertEquals(0, db.tokenUsageDao().count())
    }

    private fun entry(
        id: Long,
        convId: String,
        title: String,
        model: String,
        input: Int,
        cached: Int,
        output: Int,
        ts: Long,
        dayKey: String,
    ) = TokenUsageEntity(
        id = id,
        entryKey = "$convId:$id:$ts",
        conversationId = convId,
        conversationTitle = title,
        messageId = "msg-$id",
        providerId = "prov",
        providerName = "Provider",
        modelId = model,
        modelName = model,
        requestKind = "chat",
        inputTokens = input,
        outputTokens = output,
        reasoningTokens = 0,
        cachedTokens = cached,
        cacheWriteTokens = 0,
        contextTokens = input + output,
        stepCount = 1,
        llmMs = 500L,
        toolMs = 0L,
        ttftMs = 150L,
        ttftSteps = 1,
        decodeMs = 500L,
        decodeTokens = output,
        timestampMs = ts,
        dayKey = dayKey,
    )
}
