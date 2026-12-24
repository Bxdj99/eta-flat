package io.github.mangi.eta.ui.markdown.rich

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 词法高亮的不变量测试：任何语言、任何输入都必须做到
 * ① `text` 与源码逐字符相等；② 关键语义片段拿到各自的 [androidx.compose.ui.text.SpanStyle]；
 * ③ 未知语言/空串安全直通。
 */
class CodeSyntaxHighlighterTest {

    private val palette = CodeHighlightPalette.forTheme(isDark = true)

    private fun highlight(code: String, language: String?): AnnotatedString =
        CodeSyntaxHighlighter.highlight(code, language, palette)

    /** 取出 [token] 在源码中首次出现位置上的 span 颜色，没有 span 时返回 null。 */
    private fun colorAt(result: AnnotatedString, token: String, occurrence: Int = 0): Color? {
        var index = -1
        repeat(occurrence + 1) { index = result.text.indexOf(token, index + 1) }
        if (index < 0) return null
        return result.spanStyles
            .firstOrNull { index >= it.start && index < it.end }
            ?.item
            ?.color
    }

    private fun assertLossless(code: String, language: String?) {
        val result = highlight(code, language)
        assertEquals("语言=$language 高亮后文本必须与源码完全一致", code, result.text)
        assertEquals("字符长度必须一致", code.length, result.text.length)
        result.spanStyles.forEach { span ->
            assertTrue("span 起点越界: $span", span.start in 0..code.length)
            assertTrue("span 终点越界: $span", span.end in 0..code.length)
            assertTrue("span 区间必须非空: $span", span.end >= span.start)
        }
    }

    @Test
    fun everySupportedLanguageIsLossless() {
        val kotlin = """
            @Composable
            internal fun EtaBarChart(spec: ChartBlockSpec, modifier: Modifier = Modifier) {
                val ratio = 0.42f // note
                println("value=${'$'}ratio")
            }
        """.trimIndent()
        val java = """
            public class Main {
                /* block */
                public static void main(String[] args) { System.out.println("hi"); }
            }
        """.trimIndent()
        val python = """
            def solve(n: int) -> int:
                # comment
                return n ** 2 if n > 0 else None
        """.trimIndent()
        val javascript = """
            const fn = (a) => {
              // pick first
              return a?.map(x => x * 2) ?? [];
            };
        """.trimIndent()
        val typescript = """
            interface Point { x: number; y: number }
            const origin: Point = { x: 0, y: 0 };
        """.trimIndent()
        val json = """{"name":"eta","count":12,"ok":true,"nested":{"k":[1,2.5,false,null]}}"""
        val bash = """
            #!/usr/bin/env bash
            set -euo pipefail
            for f in *.kt; do echo "${'$'}{f}"; done
        """.trimIndent()
        val sql = """
            SELECT id, name FROM users WHERE age > 18 -- adults
            /* block */ ORDER BY id DESC LIMIT 10;
        """.trimIndent()
        val xml = """
            <?xml version="1.0"?>
            <!-- comment -->
            <root attr="v"><child id='2'/></root>
        """.trimIndent()
        val c = """
            #include <stdio.h>
            int main(void) { /* c */ printf("hi\n"); return 0; }
        """.trimIndent()
        val mermaid = """
            %% comment
            flowchart TD
                A[Start] --> B{Choice}
                B -->|Yes| C[End]
        """.trimIndent()

        mapOf(
            "kotlin" to kotlin, "kt" to kotlin,
            "java" to java,
            "python" to python, "py" to python,
            "javascript" to javascript, "js" to javascript,
            "typescript" to typescript, "ts" to typescript,
            "json" to json,
            "bash" to bash, "sh" to bash, "shell" to bash, "zsh" to bash,
            "sql" to sql,
            "xml" to xml, "html" to xml,
            "c" to c, "cpp" to c, "h" to c, "hpp" to c,
            "mermaid" to mermaid,
        ).forEach { (language, code) -> assertLossless(code, language) }
    }

    @Test
    fun kotlinKeywordsStringsCommentsAnnotationsUseDistinctStyles() {
        val code = """
            @Composable
            internal fun greet(name: String): String {
                // line comment
                val greeting = "hello, ${'$'}name"
                return greeting
            }
        """.trimIndent()
        val result = highlight(code, "kotlin")

        assertEquals(code, result.text)
        assertNotNull("注解应被着色", colorAt(result, "@Composable"))
        assertNotNull("关键字 fun 应被着色", colorAt(result, "fun"))
        assertNotNull("字符串字面量应被着色", colorAt(result, "\"hello"))
        assertNotNull("注释应被着色", colorAt(result, "//"))

        val annotation = colorAt(result, "@Composable")
        val keyword = colorAt(result, "fun")
        val string = colorAt(result, "\"hello")
        val comment = colorAt(result, "//")
        assertEquals(palette.annotation, annotation)
        assertEquals(palette.keyword, keyword)
        assertEquals(palette.string, string)
        assertEquals(palette.comment, comment)
        assertEquals(
            "四类语义必须拿到互不相同的颜色",
            4,
            setOf(annotation, keyword, string, comment).size,
        )
        assertEquals("大写驼峰类型应着色为 type", palette.type, colorAt(result, "String"))
        assertEquals("调用点应着色为 function", palette.function, colorAt(result, "greet"))
    }

    @Test
    fun jsonKeysNumbersAndBooleansAreHighlightedWithoutLosingCharacters() {
        val code = """{"name":"eta","version":4.1,"stable":true,"extra":null}"""
        val result = highlight(code, "json")

        assertEquals(code, result.text)
        assertEquals("键名应着色", palette.type, colorAt(result, "\"name\""))
        assertEquals("字符串值应着色", palette.string, colorAt(result, "\"eta\""))
        assertEquals("数字应着色", palette.number, colorAt(result, "4.1"))
        assertEquals("布尔字面量应着色", palette.keyword, colorAt(result, "true"))
        assertEquals("null 字面量应着色", palette.keyword, colorAt(result, "null"))
        assertEquals("标点应着色", palette.punctuation, colorAt(result, "{"))
    }

    @Test
    fun unknownLanguageAndEmptyInputPassThrough() {
        val unknown = "fun main() { println(\"x\") }"

        val unknownResult = highlight(unknown, "brainfuck")
        assertEquals(unknown, unknownResult.text)
        assertTrue("未知语言不应产生任何样式", unknownResult.spanStyles.isEmpty())

        val nullLanguage = highlight(unknown, null)
        assertEquals(unknown, nullLanguage.text)
        assertTrue("缺省语言不应产生任何样式", nullLanguage.spanStyles.isEmpty())

        val blankLanguage = highlight(unknown, "   ")
        assertEquals(unknown, blankLanguage.text)
        assertTrue(blankLanguage.spanStyles.isEmpty())

        val empty = highlight("", "kotlin")
        assertEquals("", empty.text)
        assertTrue(empty.spanStyles.isEmpty())

        val blank = highlight("\n\n   \n", "kotlin")
        assertEquals("\n\n   \n", blank.text)
    }

    @Test
    fun unterminatedLiteralsDoNotThrowOrSwallowWholeDocument() {
        val broken = "val s = \"unclosed\nval t = 1"
        val result = highlight(broken, "kotlin")
        assertEquals(broken, result.text)

        val quoteIndex = result.text.indexOf("\"unclosed")
        val stringSpan = result.spanStyles.firstOrNull {
            quoteIndex >= it.start && quoteIndex < it.end && it.item.color == palette.string
        }
        assertNotNull("未闭合字符串自身仍应着色", stringSpan)
        val newlineIndex = result.text.indexOf('\n')
        assertTrue(
            "未闭合字符串必须在换行处收束，不得吞掉后续行（span 终点 ${stringSpan!!.end}）",
            stringSpan.end <= newlineIndex,
        )

        val brokenBlock = "/* never closed\nval x = 2"
        val blockResult = highlight(brokenBlock, "kotlin")
        assertEquals(brokenBlock, blockResult.text)
        assertNotNull("未闭合块注释仍应着色", colorAt(blockResult, "/*"))

        assertLossless("", "json")
        assertLossless("\u0000\u0001\u0002", "kotlin")
    }

    @Test
    fun paletteForThemeDiffersBetweenModes() {
        val dark = CodeHighlightPalette.forTheme(isDark = true)
        val light = CodeHighlightPalette.forTheme(isDark = false)
        assertTrue("明暗主题必须给出不同的墨色", dark.plain != light.plain)
        assertTrue("明暗主题必须给出不同的关键字色", dark.keyword != light.keyword)

        val code = "val answer = 42 // deep thought"
        assertEquals(code, CodeSyntaxHighlighter.highlight(code, "kotlin", light).text)
        assertEquals(code, CodeSyntaxHighlighter.highlight(code, "kotlin", dark).text)
    }
}
