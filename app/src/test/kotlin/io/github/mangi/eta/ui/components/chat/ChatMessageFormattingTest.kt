package io.github.mangi.eta.ui.components.chat

import io.github.mangi.eta.ui.model.QuotedMessageUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale

class ChatMessageFormattingTest {

    private val zone = ZoneId.of("Asia/Shanghai")

    @Test
    fun formatMessageTimestampReturnsEmptyForNonPositiveEpoch() {
        assertEquals("", formatMessageTimestamp(0L))
        assertEquals("", formatMessageTimestamp(-100L))
    }

    @Test
    fun formatMessageTimestampSameDayUsesHourMinute() {
        val now = ZonedDateTime.of(2026, 12, 5, 17, 30, 0, 0, zone).toInstant().toEpochMilli()
        val msg = ZonedDateTime.of(2026, 12, 5, 9, 5, 0, 0, zone).toInstant().toEpochMilli()
        assertEquals("09:05", formatMessageTimestamp(msg, nowMillis = now, locale = Locale.SIMPLIFIED_CHINESE, zoneId = zone))
    }

    @Test
    fun formatMessageTimestampSameYearDifferentDayUsesMonthDayZh() {
        val now = ZonedDateTime.of(2026, 12, 5, 17, 30, 0, 0, zone).toInstant().toEpochMilli()
        val msg = ZonedDateTime.of(2026, 12, 4, 22, 21, 0, 0, zone).toInstant().toEpochMilli()
        assertEquals("12月4日 22:21", formatMessageTimestamp(msg, nowMillis = now, locale = Locale.SIMPLIFIED_CHINESE, zoneId = zone))
        assertEquals("Dec 4, 22:21", formatMessageTimestamp(msg, nowMillis = now, locale = Locale.ENGLISH, zoneId = zone))
    }

    @Test
    fun formatMessageTimestampCrossYearIncludesYear() {
        val now = ZonedDateTime.of(2026, 12, 5, 17, 30, 0, 0, zone).toInstant().toEpochMilli()
        val msg = ZonedDateTime.of(2025, 11, 14, 8, 7, 0, 0, zone).toInstant().toEpochMilli()
        assertEquals("2025年11月14日 08:07", formatMessageTimestamp(msg, nowMillis = now, locale = Locale.SIMPLIFIED_CHINESE, zoneId = zone))
        assertEquals("2025-11-14 08:07", formatMessageTimestamp(msg, nowMillis = now, locale = Locale.ENGLISH, zoneId = zone))
    }

    @Test
    fun buildQuotedPreviewFlattensWhitespaceAndTruncates() {
        val preview = buildQuotedPreview("第一行\n\n  第二行    内容", maxChars = 8)
        assertEquals("第一行 第二行…", preview)
    }

    @Test
    fun prependQuotedMessageFormatsMultilineQuoteCleanly() {
        val quote = QuotedMessageUi(
            messageId = "m1",
            role = "assistant",
            content = "第一句\n\n第二句",
            preview = "第一句 第二句",
        )
        assertEquals(
            "> 第一句\n>\n> 第二句\n\n请继续解释第二句",
            prependQuotedMessage(quote, "请继续解释第二句"),
        )
        assertEquals(
            "> 第一句\n>\n> 第二句",
            prependQuotedMessage(quote, "   "),
        )
        assertEquals("普通发送", prependQuotedMessage(null, "普通发送"))
    }

    @Test
    fun prependQuotedMessageTruncatesLongQuote() {
        val longBody = "a".repeat(700)
        val quote = QuotedMessageUi("m2", "user", longBody, "preview")
        val result = prependQuotedMessage(quote, "ok", maxQuoteChars = 20)
        assertTrue(result.startsWith("> ${"a".repeat(20)}…\n\nok"))
    }
}
