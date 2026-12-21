package io.github.mangi.eta.ui.markdown.rich

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle

/**
 * 轻量代码词法高亮：纯 Kotlin 逐字符扫描，不引入任何第三方语法分析依赖。
 *
 * 三条硬约束：
 * 1. [AnnotatedString.text] 与输入逐字符一致 —— 只追加 [SpanStyle]，绝不增删字符，
 *    保证复制、逐字显现（SmoothTextReveal）与源文本严格对齐；
 * 2. 未知语言、空串、无法识别的片段一律安全回落，不抛异常；
 * 3. 线性扫描，无正则回溯，长代码块在后台线程也不失控。
 */
internal object CodeSyntaxHighlighter {

    fun highlight(
        code: String,
        language: String?,
        palette: CodeHighlightPalette,
    ): AnnotatedString {
        if (code.isEmpty()) return AnnotatedString(code)
        val spec = languageSpec(language) ?: return AnnotatedString(code)
        val spans = when (spec.family) {
            LanguageFamily.Markup -> highlightMarkup(code, palette)
            LanguageFamily.Json -> highlightJson(code, palette)
            LanguageFamily.Generic -> highlightGeneric(code, palette, spec.config)
        }
        return if (spans.isEmpty()) AnnotatedString(code) else AnnotatedString(code, spans)
    }

    // ---------------------------------------------------------------- 通用扫描

    private fun highlightGeneric(
        code: String,
        palette: CodeHighlightPalette,
        config: LexConfig,
    ): List<AnnotatedString.Range<SpanStyle>> {
        val spans = ArrayList<AnnotatedString.Range<SpanStyle>>()
        val length = code.length
        val block = config.blockComment

        fun mark(start: Int, end: Int, color: Color) {
            val from = start.coerceIn(0, length)
            val to = end.coerceIn(0, length)
            if (to > from) spans.add(AnnotatedString.Range(SpanStyle(color = color), from, to))
        }

        var i = 0
        while (i < length) {
            val c = code[i]

            if (block != null && code.startsWith(block.first, i)) {
                val closeAt = code.indexOf(block.second, i + block.first.length)
                val stop = if (closeAt < 0) length else closeAt + block.second.length
                mark(i, stop, palette.comment)
                i = stop
                continue
            }

            if (config.supportsPreprocessor && c == '#' && (i == 0 || code[i - 1] == '\n')) {
                val nl = code.indexOf('\n', i)
                val stop = if (nl < 0) length else nl
                mark(i, stop, palette.annotation)
                i = stop
                continue
            }

            val linePrefix = config.lineComments.firstOrNull { code.startsWith(it, i) }
            if (linePrefix != null) {
                val nl = code.indexOf('\n', i)
                val stop = if (nl < 0) length else nl
                mark(i, stop, palette.comment)
                i = stop
                continue
            }

            val quote = config.quotes.firstOrNull { code.startsWith(it, i) }
            if (quote != null) {
                val stop = scanStringEnd(code, i, quote)
                mark(i, stop, palette.string)
                i = stop
                continue
            }

            if (config.supportsAnnotations && c == '@') {
                var j = i + 1
                var consumed = false
                while (j < length && (code[j].isLetterOrDigit() || code[j] == '_' || code[j] == '.')) {
                    j++
                    consumed = true
                }
                if (consumed) {
                    mark(i, j, palette.annotation)
                    i = j
                    continue
                }
            }

            if (config.supportsDollarVars && c == '$') {
                var j = i + 1
                if (j < length && code[j] == '{') {
                    val closeAt = code.indexOf('}', j)
                    val stop = if (closeAt < 0) length else closeAt + 1
                    mark(i, stop, palette.annotation)
                    i = stop
                    continue
                }
                var consumed = false
                while (j < length && (code[j].isLetterOrDigit() || code[j] == '_')) {
                    j++
                    consumed = true
                }
                if (consumed) {
                    mark(i, j, palette.annotation)
                    i = j
                    continue
                }
            }

            if (c.isDigit() || (c == '.' && i + 1 < length && code[i + 1].isDigit())) {
                val stop = scanNumberEnd(code, i)
                mark(i, stop, palette.number)
                i = stop
                continue
            }

            if (isIdentifierStart(c)) {
                var j = i + 1
                while (j < length && isIdentifierPart(code[j])) j++
                val word = code.substring(i, j)
                val probe = if (config.caseInsensitiveKeywords) word.lowercase() else word
                val color = when {
                    config.keywords.contains(probe) -> palette.keyword
                    config.supportsUpperCamelTypes && looksLikeTypeName(word) -> palette.type
                    isCallSite(code, j) -> palette.function
                    else -> null
                }
                if (color != null) mark(i, j, color)
                i = j
                continue
            }

            if (PUNCTUATION_CHARS.indexOf(c) >= 0) {
                mark(i, i + 1, palette.punctuation)
                i++
                continue
            }

            i++
        }
        return spans
    }

    // -------------------------------------------------------------------- JSON

    private fun highlightJson(
        code: String,
        palette: CodeHighlightPalette,
    ): List<AnnotatedString.Range<SpanStyle>> {
        val spans = ArrayList<AnnotatedString.Range<SpanStyle>>()
        val length = code.length

        fun mark(start: Int, end: Int, color: Color) {
            val from = start.coerceIn(0, length)
            val to = end.coerceIn(0, length)
            if (to > from) spans.add(AnnotatedString.Range(SpanStyle(color = color), from, to))
        }

        var i = 0
        while (i < length) {
            val c = code[i]
            when {
                code.startsWith("//", i) || code.startsWith("/*", i) || c == '#' -> {
                    if (code.startsWith("/*", i)) {
                        val closeAt = code.indexOf("*/", i + 2)
                        val stop = if (closeAt < 0) length else closeAt + 2
                        mark(i, stop, palette.comment)
                        i = stop
                    } else {
                        val nl = code.indexOf('\n', i)
                        val stop = if (nl < 0) length else nl
                        mark(i, stop, palette.comment)
                        i = stop
                    }
                }

                c == '"' -> {
                    val stop = scanStringEnd(code, i, "\"")
                    val isKey = nextNonSpace(code, stop) == ':'
                    mark(i, stop, if (isKey) palette.type else palette.string)
                    i = stop
                }

                c == '-' || c.isDigit() -> {
                    val digitStart = if (c == '-') i + 1 else i
                    if (digitStart < length && code[digitStart].isDigit()) {
                        val stop = scanNumberEnd(code, digitStart)
                        mark(i, stop, palette.number)
                        i = stop
                    } else {
                        mark(i, i + 1, palette.punctuation)
                        i++
                    }
                }

                c.isLetter() -> {
                    var j = i + 1
                    while (j < length && code[j].isLetter()) j++
                    val word = code.substring(i, j)
                    if (word == "true" || word == "false" || word == "null") {
                        mark(i, j, palette.keyword)
                    }
                    i = j
                }

                c == '{' || c == '}' || c == '[' || c == ']' || c == ':' || c == ',' -> {
                    mark(i, i + 1, palette.punctuation)
                    i++
                }

                else -> i++
            }
        }
        return spans
    }

    // -------------------------------------------------------------- XML / HTML

    private fun highlightMarkup(
        code: String,
        palette: CodeHighlightPalette,
    ): List<AnnotatedString.Range<SpanStyle>> {
        val spans = ArrayList<AnnotatedString.Range<SpanStyle>>()
        val length = code.length

        fun mark(start: Int, end: Int, color: Color) {
            val from = start.coerceIn(0, length)
            val to = end.coerceIn(0, length)
            if (to > from) spans.add(AnnotatedString.Range(SpanStyle(color = color), from, to))
        }

        /** 从 [start] 处的 [open] 起，到对应 [close] 结束，标记整段并返回新游标。 */
        fun block(start: Int, open: String, close: String, color: Color): Int {
            val bodyStart = start + open.length
            val closeAt = if (bodyStart > length) -1 else code.indexOf(close, bodyStart)
            val stop = if (closeAt < 0) length else closeAt + close.length
            mark(start, stop, color)
            return stop
        }

        var i = 0
        while (i < length) {
            val c = code[i]
            when {
                code.startsWith("<!--", i) -> i = block(i, "<!--", "-->", palette.comment)

                code.startsWith("<![CDATA[", i) -> i = block(i, "<![CDATA[", "]]>", palette.string)

                code.startsWith("<?", i) -> i = block(i, "<?", "?>", palette.annotation)

                c == '<' -> {
                    mark(i, i + 1, palette.punctuation)
                    var j = i + 1
                    if (j < length && code[j] == '/') {
                        mark(j, j + 1, palette.punctuation)
                        j++
                    } else if (j < length && code[j] == '!') {
                        j++
                    }
                    val nameStart = j
                    while (j < length && (code[j].isLetterOrDigit() || code[j] == ':' || code[j] == '-' || code[j] == '_')) j++
                    if (j > nameStart) mark(nameStart, j, palette.type)
                    while (j < length && code[j] != '>') {
                        val ch = code[j]
                        if (ch == '"' || ch == '\'') {
                            val stop = scanStringEnd(code, j, ch.toString())
                            mark(j, stop, palette.string)
                            j = stop
                            continue
                        }
                        if (ch == '=' || ch == '/') {
                            mark(j, j + 1, palette.punctuation)
                            j++
                            continue
                        }
                        if (isIdentifierStart(ch)) {
                            val attrStart = j
                            while (j < length && (isIdentifierPart(code[j]) || code[j] == '-')) j++
                            mark(attrStart, j, palette.function)
                            continue
                        }
                        j++
                    }
                    if (j < length && code[j] == '>') {
                        mark(j, j + 1, palette.punctuation)
                        j++
                    }
                    i = j
                }

                c == '&' -> {
                    val semi = code.indexOf(';', i)
                    if (semi > i + 1 && semi <= i + 12) {
                        mark(i, semi + 1, palette.annotation)
                        i = semi + 1
                    } else {
                        i++
                    }
                }

                else -> i++
            }
        }
        return spans
    }

    // ------------------------------------------------------------------ 工具

    private fun isIdentifierStart(c: Char): Boolean = c.isLetter() || c == '_' || c == '$'

    private fun isIdentifierPart(c: Char): Boolean = c.isLetterOrDigit() || c == '_' || c == '$'

    /** 大驼峰类型名：首字母大写且至少一个小写字母（排除 `MAX_SIZE` 这类常量与单字母泛型）。 */
    private fun looksLikeTypeName(word: String): Boolean {
        if (word.length < 2) return false
        if (!word[0].isUpperCase()) return false
        return word.any { it.isLowerCase() }
    }

    /** 标识符后紧跟 `(` 视为调用点（跳过空白），用于函数名着色。 */
    private fun isCallSite(code: String, identEnd: Int): Boolean {
        var j = identEnd
        while (j < code.length && (code[j] == ' ' || code[j] == '\t')) j++
        return j < code.length && code[j] == '('
    }

    private fun nextNonSpace(code: String, from: Int): Char? {
        var j = from
        while (j < code.length && code[j].isWhitespace()) j++
        return if (j < code.length) code[j] else null
    }

    /**
     * 扫描字符串/字符字面量，返回结束下标（不含）。
     * 单字符引号遇到换行即视为未闭合提前收束，避免整段代码被吞成字符串。
     */
    private fun scanStringEnd(code: String, start: Int, quote: String): Int {
        val length = code.length
        val singleLine = quote.length == 1 && quote != "`"
        var i = start + quote.length
        while (i < length) {
            val c = code[i]
            if (singleLine && c == '\\') {
                i += 2
                continue
            }
            if (singleLine && c == '\n') return i
            if (code.startsWith(quote, i)) return (i + quote.length).coerceAtMost(length)
            i++
        }
        return length
    }

    private fun scanNumberEnd(code: String, start: Int): Int {
        val length = code.length
        var i = start
        if (code[i] == '0' && i + 1 < length &&
            (code[i + 1] == 'x' || code[i + 1] == 'X' || code[i + 1] == 'b' || code[i + 1] == 'B')
        ) {
            i += 2
            while (i < length && (code[i].isLetterOrDigit() || code[i] == '_')) i++
            return i
        }
        while (i < length && (code[i].isDigit() || code[i] == '_')) i++
        if (i < length && code[i] == '.' && i + 1 < length && code[i + 1].isDigit()) {
            i++
            while (i < length && (code[i].isDigit() || code[i] == '_')) i++
        }
        if (i < length && (code[i] == 'e' || code[i] == 'E')) {
            val save = i
            i++
            if (i < length && (code[i] == '+' || code[i] == '-')) i++
            if (i < length && code[i].isDigit()) {
                while (i < length && code[i].isDigit()) i++
            } else {
                i = save
            }
        }
        while (i < length && isNumericSuffix(code[i])) i++
        return i
    }

    private fun isNumericSuffix(c: Char): Boolean = when (c) {
        'f', 'F', 'L', 'l', 'u', 'U', 'd', 'D' -> true
        else -> false
    }

    // ------------------------------------------------------------ 语言声明表

    private fun languageSpec(raw: String?): LanguageSpec? {
        val head = raw?.trim()?.lowercase()?.substringBefore(' ')?.substringBefore(',')?.trim().orEmpty()
        if (head.isEmpty()) return null
        val key = head.trim('{', '}', '.', '`')
        return when (key) {
            "kotlin", "kt", "kts" -> LanguageSpec(LanguageFamily.Generic, KOTLIN)
            "java" -> LanguageSpec(LanguageFamily.Generic, JAVA)
            "python", "py", "python3" -> LanguageSpec(LanguageFamily.Generic, PYTHON)
            "javascript", "js", "jsx", "mjs", "cjs" -> LanguageSpec(LanguageFamily.Generic, JAVASCRIPT)
            "typescript", "ts", "tsx" -> LanguageSpec(LanguageFamily.Generic, TYPESCRIPT)
            "json", "jsonc", "json5" -> LanguageSpec(LanguageFamily.Json)
            "bash", "sh", "shell", "zsh", "console", "shellscript" -> LanguageSpec(LanguageFamily.Generic, SHELL)
            "sql", "mysql", "postgresql", "postgres", "sqlite", "plsql" -> LanguageSpec(LanguageFamily.Generic, SQL)
            "xml", "html", "htm", "xhtml", "svg", "vue", "markup" -> LanguageSpec(LanguageFamily.Markup)
            "c", "h", "cpp", "c++", "cc", "cxx", "hpp", "objc", "objective-c" -> LanguageSpec(LanguageFamily.Generic, C_FAMILY)
            "mermaid", "mmd" -> LanguageSpec(LanguageFamily.Generic, MERMAID)
            else -> null
        }
    }
}

private enum class LanguageFamily { Generic, Markup, Json }

private class LanguageSpec(val family: LanguageFamily, val config: LexConfig = LexConfig())

private class LexConfig(
    val keywords: Set<String> = emptySet(),
    val lineComments: List<String> = emptyList(),
    val blockComment: Pair<String, String>? = null,
    val quotes: List<String> = listOf("\""),
    val supportsAnnotations: Boolean = false,
    val supportsDollarVars: Boolean = false,
    val supportsUpperCamelTypes: Boolean = true,
    val supportsPreprocessor: Boolean = false,
    val caseInsensitiveKeywords: Boolean = false,
)

private const val PUNCTUATION_CHARS = "(){}[]<>;:,.=+-*/%&|^!~?"

private val KOTLIN_KEYWORDS = setOf(
    "as", "break", "class", "continue", "do", "else", "false", "for", "fun", "if", "in",
    "interface", "is", "null", "object", "package", "return", "super", "this", "throw",
    "true", "try", "typealias", "typeof", "val", "var", "when", "while", "by", "catch",
    "constructor", "delegate", "dynamic", "field", "file", "finally", "get", "import",
    "init", "param", "property", "receiver", "set", "setparam", "where", "actual",
    "abstract", "annotation", "companion", "const", "crossinline", "data", "enum",
    "expect", "external", "final", "infix", "inline", "inner", "internal", "lateinit",
    "noinline", "open", "operator", "out", "override", "private", "protected", "public",
    "reified", "sealed", "suspend", "tailrec", "vararg", "it",
)

private val JAVA_KEYWORDS = setOf(
    "abstract", "assert", "boolean", "break", "byte", "case", "catch", "char", "class",
    "const", "continue", "default", "do", "double", "else", "enum", "extends", "final",
    "finally", "float", "for", "goto", "if", "implements", "import", "instanceof", "int",
    "interface", "long", "native", "new", "package", "private", "protected", "public",
    "return", "short", "static", "strictfp", "super", "switch", "synchronized", "this",
    "throw", "throws", "transient", "try", "void", "volatile", "while", "true", "false",
    "null", "var", "record", "sealed", "permits", "yield",
)

private val PYTHON_KEYWORDS = setOf(
    "and", "as", "assert", "async", "await", "break", "class", "continue", "def", "del",
    "elif", "else", "except", "False", "finally", "for", "from", "global", "if", "import",
    "in", "is", "lambda", "None", "nonlocal", "not", "or", "pass", "raise", "return",
    "True", "try", "while", "with", "yield", "self", "match", "case",
)

private val JAVASCRIPT_KEYWORDS = setOf(
    "var", "let", "const", "function", "return", "if", "else", "for", "while", "do",
    "switch", "case", "break", "continue", "new", "delete", "typeof", "instanceof",
    "this", "super", "class", "extends", "import", "export", "default", "from", "as",
    "async", "await", "try", "catch", "finally", "throw", "yield", "of", "in", "null",
    "undefined", "true", "false", "void", "static", "get", "set",
)

private val TYPESCRIPT_KEYWORDS = JAVASCRIPT_KEYWORDS + setOf(
    "interface", "type", "enum", "implements", "namespace", "declare", "readonly",
    "public", "private", "protected", "abstract", "any", "number", "string", "boolean",
    "never", "unknown", "object", "keyof", "infer", "satisfies", "is", "asserts",
)

private val SHELL_KEYWORDS = setOf(
    "if", "then", "else", "elif", "fi", "for", "while", "until", "do", "done", "case",
    "esac", "function", "in", "select", "time", "return", "local", "export", "readonly",
    "declare", "unset", "shift", "source", "alias", "set", "trap", "break", "continue",
    "eval", "exec", "exit", "echo",
)

private val SQL_KEYWORDS = setOf(
    "select", "from", "where", "insert", "into", "values", "update", "set", "delete",
    "create", "table", "drop", "alter", "add", "column", "primary", "key", "foreign",
    "references", "join", "inner", "left", "right", "outer", "full", "cross", "on",
    "group", "by", "order", "having", "limit", "offset", "as", "distinct", "union", "all",
    "and", "or", "not", "null", "is", "in", "like", "between", "exists", "case", "when",
    "then", "else", "end", "asc", "desc", "count", "sum", "avg", "min", "max", "index",
    "view", "database", "begin", "commit", "rollback", "default", "constraint", "unique",
)

private val C_KEYWORDS = setOf(
    "auto", "break", "case", "char", "const", "continue", "default", "do", "double",
    "else", "enum", "extern", "float", "for", "goto", "if", "inline", "int", "long",
    "register", "restrict", "return", "short", "signed", "sizeof", "static", "struct",
    "switch", "typedef", "union", "unsigned", "void", "volatile", "while", "class",
    "namespace", "template", "typename", "public", "private", "protected", "virtual",
    "override", "bool", "nullptr", "true", "false", "new", "delete", "using", "try",
    "catch", "throw", "constexpr", "noexcept", "mutable", "explicit", "friend",
    "operator", "this", "static_cast", "dynamic_cast", "reinterpret_cast",
)

private val MERMAID_KEYWORDS = setOf(
    "flowchart", "graph", "subgraph", "end", "sequencediagram", "participant", "actor",
    "autonumber", "note", "loop", "alt", "else", "opt", "par", "and", "rect",
    "classdiagram", "class", "statediagram", "state", "erdiagram", "gantt", "dateformat",
    "section", "title", "pie", "mindmap", "journey", "timeline", "quadrantchart",
    "direction", "lr", "rl", "tb", "bt", "click", "style", "classdef", "linkstyle",
)

private val KOTLIN = LexConfig(
    keywords = KOTLIN_KEYWORDS,
    lineComments = listOf("//"),
    blockComment = "/*" to "*/",
    quotes = listOf("\"\"\"", "\"", "'"),
    supportsAnnotations = true,
)

private val JAVA = LexConfig(
    keywords = JAVA_KEYWORDS,
    lineComments = listOf("//"),
    blockComment = "/*" to "*/",
    quotes = listOf("\"\"\"", "\"", "'"),
    supportsAnnotations = true,
)

private val PYTHON = LexConfig(
    keywords = PYTHON_KEYWORDS,
    lineComments = listOf("#"),
    blockComment = null,
    quotes = listOf("\"\"\"", "'''", "\"", "'"),
    supportsAnnotations = true,
)

private val JAVASCRIPT = LexConfig(
    keywords = JAVASCRIPT_KEYWORDS,
    lineComments = listOf("//"),
    blockComment = "/*" to "*/",
    quotes = listOf("\"", "'", "`"),
)

private val TYPESCRIPT = LexConfig(
    keywords = TYPESCRIPT_KEYWORDS,
    lineComments = listOf("//"),
    blockComment = "/*" to "*/",
    quotes = listOf("\"", "'", "`"),
)

private val SHELL = LexConfig(
    keywords = SHELL_KEYWORDS,
    lineComments = listOf("#"),
    blockComment = null,
    quotes = listOf("\"", "'"),
    supportsDollarVars = true,
    supportsUpperCamelTypes = false,
)

private val SQL = LexConfig(
    keywords = SQL_KEYWORDS,
    lineComments = listOf("--"),
    blockComment = "/*" to "*/",
    quotes = listOf("'", "\""),
    caseInsensitiveKeywords = true,
    supportsUpperCamelTypes = false,
)

private val C_FAMILY = LexConfig(
    keywords = C_KEYWORDS,
    lineComments = listOf("//"),
    blockComment = "/*" to "*/",
    quotes = listOf("\"", "'"),
    supportsPreprocessor = true,
)

private val MERMAID = LexConfig(
    keywords = MERMAID_KEYWORDS,
    lineComments = listOf("%%"),
    blockComment = null,
    quotes = listOf("\"", "'"),
    supportsUpperCamelTypes = false,
    caseInsensitiveKeywords = true,
)
