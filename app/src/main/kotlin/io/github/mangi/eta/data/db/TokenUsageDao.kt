package io.github.mangi.eta.data.db

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

internal data class BackfillTokenMessageRow(
    @ColumnInfo(name = "message_id") val messageId: String,
    @ColumnInfo(name = "conversation_id") val conversationId: String,
    @ColumnInfo(name = "conversation_title") val conversationTitle: String,
    @ColumnInfo(name = "conversation_model_id") val conversationModelId: String?,
    @ColumnInfo(name = "conversation_updated_at") val conversationUpdatedAt: Long,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "context_tokens") val contextTokens: Int?,
    @ColumnInfo(name = "input_tokens") val inputTokens: Int?,
    @ColumnInfo(name = "output_tokens") val outputTokens: Int?,
    @ColumnInfo(name = "reasoning_tokens") val reasoningTokens: Int?,
    @ColumnInfo(name = "cached_tokens") val cachedTokens: Int?,
    @ColumnInfo(name = "cache_write_tokens") val cacheWriteTokens: Int?,
    @ColumnInfo(name = "step_count") val stepCount: Int?,
    @ColumnInfo(name = "llm_ms") val llmMs: Long?,
    @ColumnInfo(name = "tool_ms") val toolMs: Long?,
    @ColumnInfo(name = "ttft_ms") val ttftMs: Long?,
    @ColumnInfo(name = "ttft_steps") val ttftSteps: Int?,
    @ColumnInfo(name = "decode_ms") val decodeMs: Long?,
    @ColumnInfo(name = "decode_tokens") val decodeTokens: Int?,
    @ColumnInfo(name = "type") val type: String,
)

@Dao
internal interface TokenUsageDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(entry: TokenUsageEntity): Long

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAllIgnore(entries: List<TokenUsageEntity>): List<Long>

    @Query("SELECT * FROM token_usage_ledger WHERE timestamp_ms >= :sinceMs ORDER BY timestamp_ms ASC, id ASC")
    suspend fun entriesSince(sinceMs: Long): List<TokenUsageEntity>

    @Query("SELECT * FROM token_usage_ledger ORDER BY timestamp_ms ASC, id ASC")
    suspend fun allEntries(): List<TokenUsageEntity>

    @Query("DELETE FROM token_usage_ledger")
    suspend fun clearAll(): Int

    @Query("SELECT COUNT(*) FROM token_usage_ledger")
    suspend fun count(): Int

    @Query(
        "SELECT m.id AS message_id, " +
            "m.conversation_id AS conversation_id, " +
            "c.title AS conversation_title, " +
            "c.model_id AS conversation_model_id, " +
            "c.updated_at AS conversation_updated_at, " +
            "m.created_at AS created_at, " +
            "m.context_tokens AS context_tokens, " +
            "m.input_tokens AS input_tokens, " +
            "m.output_tokens AS output_tokens, " +
            "m.reasoning_tokens AS reasoning_tokens, " +
            "m.cached_tokens AS cached_tokens, " +
            "m.cache_write_tokens AS cache_write_tokens, " +
            "m.step_count AS step_count, " +
            "m.llm_ms AS llm_ms, " +
            "m.tool_ms AS tool_ms, " +
            "m.ttft_ms AS ttft_ms, " +
            "m.ttft_steps AS ttft_steps, " +
            "m.decode_ms AS decode_ms, " +
            "m.decode_tokens AS decode_tokens, " +
            "m.type AS type " +
            "FROM conversation_messages m " +
            "INNER JOIN conversations c ON c.id = m.conversation_id " +
            "WHERE m.input_tokens IS NOT NULL " +
            "OR m.output_tokens IS NOT NULL " +
            "OR m.reasoning_tokens IS NOT NULL " +
            "OR m.cached_tokens IS NOT NULL " +
            "OR m.cache_write_tokens IS NOT NULL " +
            "OR m.context_tokens IS NOT NULL"
    )
    suspend fun historicalUsageMessageRows(): List<BackfillTokenMessageRow>
}
