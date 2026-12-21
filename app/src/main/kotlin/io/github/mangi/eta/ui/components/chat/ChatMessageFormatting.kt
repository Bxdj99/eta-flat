package io.github.mangi.eta.ui.components.chat

import io.github.mangi.eta.agent.model.AgentFileReferencePromptCodec
import io.github.mangi.eta.ui.model.QuotedMessageUi
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

private val TIME_ONLY_FMT = DateTimeFormatter.ofPattern("HH:mm")
private val ZH_MONTH_DAY_TIME_FMT = DateTimeFormatter.ofPattern("M月d日 HH:mm")
private val EN_MONTH_DAY_TIME_FMT = DateTimeFormatter.ofPattern("MMM d, HH:mm", Locale.ENGLISH)
private val ZH_FULL_DATE_TIME_FMT = DateTimeFormatter.ofPattern("yyyy年M月d日 HH:mm")
private val EN_FULL_DATE_TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ENGLISH)

internal fun formatMessageTimestamp(
    epochMillis: Long,
    nowMillis: Long = System.currentTimeMillis(),
    locale: Locale = Locale.getDefault(),
    zoneId: ZoneId = ZoneId.systemDefault(),
): String {
    if (epochMillis <= 0L) return ""
    val msgTime = ZonedDateTime.ofInstant(Instant.ofEpochMilli(epochMillis), zoneId)
    val nowTime = ZonedDateTime.ofInstant(Instant.ofEpochMilli(nowMillis), zoneId)
    val isZh = locale.language.startsWith("zh", ignoreCase = true)
    return when {
        msgTime.year == nowTime.year && msgTime.dayOfYear == nowTime.dayOfYear ->
            TIME_ONLY_FMT.format(msgTime)
        msgTime.year == nowTime.year ->
            if (isZh) ZH_MONTH_DAY_TIME_FMT.format(msgTime) else EN_MONTH_DAY_TIME_FMT.format(msgTime)
        else ->
            if (isZh) ZH_FULL_DATE_TIME_FMT.format(msgTime) else EN_FULL_DATE_TIME_FMT.format(msgTime)
    }
}

internal fun extractReadableMessageText(rawContent: String): String =
    AgentFileReferencePromptCodec.parse(rawContent).request.ifBlank { rawContent }.trim()

internal fun buildQuotedPreview(
    content: String,
    maxChars: Int = 120,
): String {
    val normalized = extractReadableMessageText(content)
        .replace(Regex("\\s+"), " ")
        .trim()
    if (normalized.length <= maxChars) return normalized
    return normalized.take(maxChars.coerceAtLeast(1)).trimEnd() + "…"
}

internal fun prependQuotedMessage(
    quote: QuotedMessageUi?,
    prompt: String,
    maxQuoteChars: Int = 600,
): String {
    val trimmedPrompt = prompt.trim()
    if (quote == null) return trimmedPrompt
    val rawQuote = extractReadableMessageText(quote.content)
    if (rawQuote.isBlank()) return trimmedPrompt
    val clippedQuote = if (rawQuote.length <= maxQuoteChars) {
        rawQuote
    } else {
        rawQuote.take(maxQuoteChars.coerceAtLeast(1)).trimEnd() + "…"
    }
    val blockQuote = clippedQuote
        .lines()
        .joinToString("\n") { line ->
            if (line.isBlank()) ">" else "> $line"
        }
    return if (trimmedPrompt.isBlank()) {
        blockQuote
    } else {
        "$blockQuote\n\n$trimmedPrompt"
    }
}
