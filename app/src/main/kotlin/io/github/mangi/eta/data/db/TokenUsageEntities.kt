package io.github.mangi.eta.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "token_usage_ledger",
    indices = [
        Index(value = ["entry_key"], unique = true),
        Index(value = ["timestamp_ms"]),
        Index(value = ["day_key"]),
        Index(value = ["conversation_id"]),
    ],
)
internal data class TokenUsageEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    @ColumnInfo(name = "entry_key") val entryKey: String,
    @ColumnInfo(name = "conversation_id") val conversationId: String,
    @ColumnInfo(name = "conversation_title") val conversationTitle: String,
    @ColumnInfo(name = "message_id") val messageId: String,
    @ColumnInfo(name = "provider_id") val providerId: String,
    @ColumnInfo(name = "provider_name") val providerName: String,
    @ColumnInfo(name = "model_id") val modelId: String,
    @ColumnInfo(name = "model_name") val modelName: String,
    @ColumnInfo(name = "request_kind") val requestKind: String,
    @ColumnInfo(name = "input_tokens") val inputTokens: Int,
    @ColumnInfo(name = "output_tokens") val outputTokens: Int,
    @ColumnInfo(name = "reasoning_tokens") val reasoningTokens: Int,
    @ColumnInfo(name = "cached_tokens") val cachedTokens: Int,
    @ColumnInfo(name = "cache_write_tokens") val cacheWriteTokens: Int,
    @ColumnInfo(name = "context_tokens") val contextTokens: Int,
    @ColumnInfo(name = "step_count") val stepCount: Int,
    @ColumnInfo(name = "llm_ms") val llmMs: Long,
    @ColumnInfo(name = "tool_ms") val toolMs: Long,
    @ColumnInfo(name = "ttft_ms") val ttftMs: Long,
    @ColumnInfo(name = "ttft_steps") val ttftSteps: Int,
    @ColumnInfo(name = "decode_ms") val decodeMs: Long,
    @ColumnInfo(name = "decode_tokens") val decodeTokens: Int,
    @ColumnInfo(name = "timestamp_ms") val timestampMs: Long,
    @ColumnInfo(name = "day_key") val dayKey: String,
)
