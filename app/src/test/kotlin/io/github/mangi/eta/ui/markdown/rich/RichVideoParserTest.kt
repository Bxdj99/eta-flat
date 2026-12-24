package io.github.mangi.eta.ui.markdown.rich

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RichVideoParserTest {

    @Test
    fun fenceLanguageAndPlaceholderRecognition() {
        assertTrue(RichBlockParser.isRichJsonFence("eta-video"))
        assertTrue(RichBlockParser.isRichJsonFence("VIDEO"))
        assertEquals("Video", RichBlockParser.placeholderLabelFor("eta-video"))
        assertEquals("Video", RichBlockParser.placeholderLabelFor("video"))
    }

    @Test
    fun parsesJsonPayloadWithFieldAliases() {
        val raw = """
            {
              "src": "https://cdn.example.com/demo/clip.mp4?token=123",
              "name": "演示视频",
              "caption": "4K 样片",
              "cover": "https://cdn.example.com/demo/poster.jpg",
              "duration": 95,
              "ratio": 1.777,
              "referrer": "https://example.com/",
              "source_url": "https://example.com/watch/1"
            }
        """.trimIndent()
        val parsed = RichBlockParser.parseVideoCard(raw)
        assertNotNull(parsed)
        assertEquals("https://cdn.example.com/demo/clip.mp4?token=123", parsed!!.url)
        assertEquals("演示视频", parsed.title)
        assertEquals("4K 样片", parsed.subtitle)
        assertEquals("https://cdn.example.com/demo/poster.jpg", parsed.posterUrl)
        assertEquals(95, parsed.durationSeconds)
        assertEquals(1.777f, parsed.aspectRatio!!, 0.001f)
        assertEquals("https://example.com/", parsed.referer)
        assertEquals("https://example.com/watch/1", parsed.sourceUrl)
    }

    @Test
    fun fallsBackToSingleLineUrlOrLocalPathAndRejectsUnsafeSchemes() {
        val local = RichBlockParser.parseVideoCard("/sdcard/Movies/test_clip.mp4")
        assertEquals("/sdcard/Movies/test_clip.mp4", local?.url)

        val content = RichBlockParser.parseVideoCard("content://media/external/video/media/42")
        assertEquals("content://media/external/video/media/42", content?.url)

        assertNull(RichBlockParser.parseVideoCard("""{"url":"javascript:alert(1)"}"""))
        assertNull(RichBlockParser.parseVideoCard("data:text/html,<script>alert(1)</script>"))
        assertNull(RichBlockParser.parseVideoCard("   "))
    }

    @Test
    fun directPlayableSourceDetectionHandlesLocalStreamsAndWebPages() {
        assertTrue(RichBlockParser.isDirectPlayableVideoSource("/storage/emulated/0/Movies/demo.mp4"))
        assertTrue(RichBlockParser.isDirectPlayableVideoSource("file:///sdcard/Download/v.mkv"))
        assertTrue(RichBlockParser.isDirectPlayableVideoSource("content://media/external/video/media/9"))
        assertTrue(RichBlockParser.isDirectPlayableVideoSource("https://cdn.example.com/live/stream.m3u8?auth=ok#t=10"))
        assertTrue(RichBlockParser.isDirectPlayableVideoSource("http://cdn.example.com/movie.WEBM"))

        assertFalse(RichBlockParser.isDirectPlayableVideoSource("https://www.bilibili.com/video/BV1xx411c7mD"))
        assertFalse(RichBlockParser.isDirectPlayableVideoSource("https://www.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertFalse(RichBlockParser.isDirectPlayableVideoSource(""))
    }
}
