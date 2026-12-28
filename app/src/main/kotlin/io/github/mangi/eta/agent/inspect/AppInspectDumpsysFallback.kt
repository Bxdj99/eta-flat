package io.github.mangi.eta.agent.inspect

import org.json.JSONArray
import org.json.JSONObject

/**
 * 32 位目标进程或极端魔改 ROM 自校准失败时的只读降级解析器：
 * 解析 `dumpsys window displays` 与 `dumpsys activity top` 输出的层次信息。
 */
internal object AppInspectDumpsysFallback {
    private val TOP_ACTIVITY_PATTERN = Regex("""ACTIVITY\s+([A-Za-z0-9_$.]+)/([A-Za-z0-9_$.]+)\s+""")
    private val RESUMED_ACTIVITY_PATTERN =
        Regex("""(?:mResumedActivity|topResumedActivity|ResumedActivity)[^\n]*?\s([A-Za-z0-9_.]+)/([A-Za-z0-9_.$]+)""")
    private val WINDOW_FOCUS_PATTERN =
        Regex("""mCurrentFocus=Window\{[^\}]*\s([A-Za-z0-9_.]+)/[^\s\}]+\}""")
    private val DISPLAY_HEADER_PATTERN = Regex("""^\s*Display\s+#(\d+)\b""", RegexOption.MULTILINE)
    private val VIEW_NODE_LINE_PATTERN =
        Regex("""^(\s*)([A-Za-z0-9_.@$]+)\{([0-9a-fA-F]+)\s+([VGIF.A-Za-z]{6,12})(?:\s+[A-Za-z.]{6,12})?\s+([-\d]+),([-\d]+)-([-\d]+),([-\d]+)(?:\s+(.*))?\}$""")
    private val ID_TOKEN_PATTERN = Regex("""(?:^|\s)(#[\da-fA-F]+|app:id/[^\s}]+|android:id/[^\s}]+)""")

    fun parseForegroundPackage(dumpsysOutput: String, displayId: Int): String? {
        if (dumpsysOutput.isBlank()) return null
        val displayBlock = extractDisplaySection(dumpsysOutput, displayId)
        val searchScope = displayBlock ?: dumpsysOutput

        RESUMED_ACTIVITY_PATTERN.find(searchScope)?.groupValues?.getOrNull(1)?.let { pkg ->
            if (isValidPackageName(pkg)) return pkg
        }
        WINDOW_FOCUS_PATTERN.find(searchScope)?.groupValues?.getOrNull(1)?.let { pkg ->
            if (isValidPackageName(pkg)) return pkg
        }
        TOP_ACTIVITY_PATTERN.findAll(searchScope).lastOrNull()?.groupValues?.getOrNull(1)?.let { pkg ->
            if (isValidPackageName(pkg)) return pkg
        }
        return null
    }

    fun parseTopViewHierarchy(
        dumpsysTopOutput: String,
        maxNodes: Int = 120,
        query: String = "",
    ): JSONObject {
        val clampedMax = maxNodes.coerceIn(1, 300)
        val trimmedQuery = query.trim()
        val lines = dumpsysTopOutput.lineSequence().toList()
        val nodes = JSONArray()
        var inHierarchy = false
        var truncated = false
        var activePackage = ""

        for (line in lines) {
            if (activePackage.isEmpty()) {
                TOP_ACTIVITY_PATTERN.find(line)?.groupValues?.getOrNull(1)?.let { pkg ->
                    if (isValidPackageName(pkg)) activePackage = pkg
                }
            }
            if (!inHierarchy) {
                if (line.trimStart().startsWith("View Hierarchy:")) {
                    inHierarchy = true
                }
                continue
            }
            if (line.isNotBlank() && !line.startsWith(" ")) break

            val match = VIEW_NODE_LINE_PATTERN.matchEntire(line) ?: continue
            val className = match.groupValues[2].substringBefore('@')
            val flags = match.groupValues[4]
            val left = match.groupValues[5].toIntOrNull() ?: 0
            val top = match.groupValues[6].toIntOrNull() ?: 0
            val right = match.groupValues[7].toIntOrNull() ?: 0
            val bottom = match.groupValues[8].toIntOrNull() ?: 0
            val tail = match.groupValues[9]

            val visibilityChar = flags.firstOrNull() ?: '.'
            if (visibilityChar == 'G') continue
            val visible = visibilityChar == 'V'
            val clickable = flags.getOrNull(5) == 'C'
            val enabled = flags.getOrNull(2) == 'E'
            val idToken = ID_TOKEN_PATTERN.find(tail)?.groupValues?.getOrNull(1).orEmpty()

            if (trimmedQuery.isNotEmpty() &&
                !className.contains(trimmedQuery, ignoreCase = true) &&
                !idToken.contains(trimmedQuery, ignoreCase = true)
            ) {
                continue
            }

            if (nodes.length() >= clampedMax) {
                truncated = true
                break
            }

            val node = JSONObject()
                .put("class", className)
                .put("bounds", JSONArray().put(left).put(top).put(right).put(bottom))
                .put("visible", visible)
                .put("enabled", enabled)
            if (clickable) node.put("clickable", true)
            if (idToken.isNotEmpty()) node.put("id", idToken)
            nodes.put(node)
        }

        return JSONObject()
            .put("ok", true)
            .put("backend", "dumpsys_fallback")
            .put("package_name", activePackage)
            .put("nodes", nodes)
            .put("node_count", nodes.length())
            .put("truncated", truncated)
            .put("note", "已回落至 dumpsys 视图树摘要（不含内存业务对象数据）")
    }

    fun isValidPackageName(name: String): Boolean =
        PACKAGE_NAME_REGEX.matches(name.trim())

    private fun extractDisplaySection(output: String, displayId: Int): String? {
        val headers = DISPLAY_HEADER_PATTERN.findAll(output).toList()
        if (headers.isEmpty()) return null
        val idx = headers.indexOfFirst { it.groupValues[1].toIntOrNull() == displayId }
        if (idx < 0) return null
        val start = headers[idx].range.first
        val end = headers.getOrNull(idx + 1)?.range?.first ?: output.length
        return output.substring(start, end)
    }

    private val PACKAGE_NAME_REGEX = Regex("""^[A-Za-z0-9_]+(\.[A-Za-z0-9_]+)+$""")
}
