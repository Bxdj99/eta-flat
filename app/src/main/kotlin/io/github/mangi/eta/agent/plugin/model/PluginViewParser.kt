package io.github.mangi.eta.agent.plugin.model

import io.github.mangi.eta.ui.markdown.rich.ChartBlockSpec
import io.github.mangi.eta.ui.markdown.rich.ChartDataPoint
import io.github.mangi.eta.ui.markdown.rich.ChartKind
import io.github.mangi.eta.ui.markdown.rich.ChartSeries
import io.github.mangi.eta.ui.markdown.rich.TaskStatusSpec
import io.github.mangi.eta.ui.markdown.rich.TaskStepSpec
import io.github.mangi.eta.ui.markdown.rich.TaskStepState
import org.json.JSONArray
import org.json.JSONObject

/**
 * 解析并裁剪声明式插件 UI JSON 树，兼容 dsh-Go (`stack`/`keyValue`/`actions`) 与简洁组件名 (`column`/`row`/`slider`)。
 */
internal object PluginViewParser {
    const val MAX_VIEW_BYTES = 32 * 1024
    const val MAX_NODES = 120
    const val MAX_DEPTH = 8
    const val MAX_CHILDREN_PER_CONTAINER = 32
    const val MAX_LIST_OR_TABLE_ROWS = 50
    const val MAX_TEXT_LENGTH = 2000

    private class ParseBudget {
        var nodesUsed = 0
        var truncated = false
        val warnings = mutableListOf<String>()

        fun tryConsumeNode(): Boolean {
            if (nodesUsed >= MAX_NODES) {
                truncated = true
                return false
            }
            nodesUsed++
            return true
        }
    }

    fun parse(rawJson: String): PluginViewDocument {
        val bytes = rawJson.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_VIEW_BYTES) {
            return PluginViewDocument(
                root = PluginViewNode.Fallback("插件视图超过 32 KiB 上限，已拒绝渲染"),
                truncated = true,
                warnings = listOf("视图体积 ${bytes.size} bytes 超过上限 $MAX_VIEW_BYTES"),
            )
        }
        val rootObj = runCatching { JSONObject(rawJson) }.getOrElse {
            return PluginViewDocument(
                root = PluginViewNode.Fallback("插件视图 JSON 格式有误"),
                warnings = listOf(it.message ?: "JSON parse error"),
            )
        }
        return parseObject(rootObj)
    }

    fun parseObject(rootObj: JSONObject): PluginViewDocument {
        val serializedSize = rootObj.toString().toByteArray(Charsets.UTF_8).size
        if (serializedSize > MAX_VIEW_BYTES) {
            return PluginViewDocument(
                root = PluginViewNode.Fallback("插件视图超过 32 KiB 上限，已拒绝渲染"),
                truncated = true,
                warnings = listOf("视图体积 $serializedSize bytes 超过上限 $MAX_VIEW_BYTES"),
            )
        }
        val budget = ParseBudget()
        val rootNode = parseNode(rootObj, depth = 0, budget = budget)
        val title = rootObj.optString("title", "").trim().take(48).takeIf { it.isNotEmpty() }
        return PluginViewDocument(
            root = rootNode,
            title = title,
            truncated = budget.truncated,
            warnings = budget.warnings,
        )
    }

    private fun parseNode(obj: JSONObject, depth: Int, budget: ParseBudget): PluginViewNode {
        if (depth >= MAX_DEPTH) {
            budget.truncated = true
            budget.warnings += "视图嵌套深度超过 $MAX_DEPTH 层"
            return PluginViewNode.Fallback("布局嵌套过深，已截断")
        }
        if (!budget.tryConsumeNode()) {
            return PluginViewNode.Fallback("组件数量超过上限 $MAX_NODES，已截断")
        }
        val type = obj.optString("type", "").trim()
        if (type.isEmpty()) {
            return PluginViewNode.Fallback("组件缺少 type 字段")
        }

        return when (type) {
            "column", "stack" -> PluginViewNode.Column(
                title = obj.optString("title", "").trim().take(48).takeIf { it.isNotEmpty() },
                gapDp = obj.optInt("gap", 10).coerceIn(0, 32),
                paddingDp = obj.optInt("padding", 0).coerceIn(0, 32),
                children = parseChildren(obj.optJSONArray("children"), depth + 1, budget),
            )

            "row" -> PluginViewNode.Row(
                gapDp = obj.optInt("gap", 8).coerceIn(0, 24),
                children = parseChildren(obj.optJSONArray("children"), depth + 1, budget),
            )

            "text" -> PluginViewNode.Text(
                text = stringifyText(obj.opt("text")).take(MAX_TEXT_LENGTH),
                sizeSp = obj.optInt("size", 14).coerceIn(10, 32),
                bold = obj.optBoolean("bold", false),
                tone = if (obj.optBoolean("muted", false)) {
                    PluginTone.MUTED
                } else {
                    PluginTone.parse(obj.optString("tone", ""))
                },
            )

            "metric" -> PluginViewNode.Metric(
                label = stringifyText(obj.opt("label")).take(64).ifEmpty { "指标" },
                value = stringifyText(obj.opt("value")).take(64).ifEmpty { "—" },
                caption = obj.opt("caption")?.takeIf { it != JSONObject.NULL }
                    ?.let { stringifyText(it).take(120) }?.takeIf { it.isNotEmpty() },
                tone = PluginTone.parse(obj.optString("tone", "")),
            )

            "keyValue", "key_value" -> parseKeyValue(obj, budget)

            "progress" -> {
                val max = obj.optDouble("max", 100.0).toFloat().let { if (it > 0f) it else 100f }
                val value = obj.optDouble("value", 0.0).toFloat().coerceIn(0f, max)
                PluginViewNode.Progress(
                    label = obj.optString("label", "").trim().take(64).takeIf { it.isNotEmpty() },
                    value = value,
                    max = max,
                    caption = obj.optString("caption", "").trim().take(64).takeIf { it.isNotEmpty() },
                    tone = PluginTone.parse(obj.optString("tone", "info")),
                )
            }

            "callout" -> PluginViewNode.Callout(
                text = stringifyText(obj.opt("text")).take(MAX_TEXT_LENGTH),
                tone = PluginTone.parse(obj.optString("tone", "info")),
            )

            "list" -> parseListBlock(obj, budget)

            "table" -> parseTable(obj, budget)

            "chart" -> parseChart(obj, budget)

            "steps" -> parseSteps(obj)

            "button" -> {
                val text = stringifyText(obj.opt("text")).ifEmpty {
                    stringifyText(obj.opt("label"))
                }.take(32).ifEmpty { "操作" }
                val action = extractActionId(obj) ?: ""
                PluginViewNode.Button(
                    text = text,
                    action = action,
                    primary = obj.optString("style", "") == "primary" || obj.optBoolean("primary", false),
                )
            }

            "actions" -> parseActions(obj)

            "slider" -> {
                val min = obj.optDouble("min", 0.0).toFloat()
                val rawMax = obj.optDouble("max", 100.0).toFloat()
                val max = if (rawMax > min) rawMax else min + 1f
                val step = obj.optDouble("step", 1.0).toFloat().let { if (it > 0f) it else 1f }
                val value = obj.optDouble("value", min.toDouble()).toFloat().coerceIn(min, max)
                PluginViewNode.Slider(
                    label = obj.optString("label", "").trim().take(48).takeIf { it.isNotEmpty() },
                    min = min,
                    max = max,
                    step = step,
                    value = value,
                    suffix = obj.optString("suffix", "").trim().take(12),
                    action = extractActionId(obj) ?: "",
                )
            }

            "switch" -> PluginViewNode.Switch(
                label = obj.optString("label", "").trim().take(64).ifEmpty { "开关" },
                detail = obj.optString("detail", "").trim().take(160).takeIf { it.isNotEmpty() },
                checked = obj.optBoolean("checked", obj.optBoolean("value", false)),
                action = extractActionId(obj) ?: "",
            )

            "options" -> parseOptions(obj)

            "textInput", "text_input" -> PluginViewNode.TextInput(
                label = obj.optString("label", "").trim().take(48).ifEmpty { "输入" },
                value = obj.optString("value", "").take(MAX_TEXT_LENGTH),
                placeholder = obj.optString("placeholder", "").take(120),
                submitLabel = obj.optString("submitLabel", "提交").trim().take(16).ifEmpty { "提交" },
                action = extractActionId(obj) ?: "",
            )

            "image" -> {
                val src = obj.optString("src", "").trim()
                if (!PluginManifestParser.isSafeRelativePath(src)) {
                    PluginViewNode.Fallback("不支持的图片路径：$src")
                } else {
                    PluginViewNode.Image(
                        src = src,
                        heightDp = obj.optInt("height", 180).coerceIn(32, 400),
                        generation = obj.optInt("generation", 0),
                        caption = obj.optString("caption", "").trim().take(120).takeIf { it.isNotEmpty() },
                    )
                }
            }

            "divider" -> PluginViewNode.Divider

            "spacer" -> PluginViewNode.Spacer(sizeDp = obj.optInt("size", 8).coerceIn(2, 48))

            else -> {
                budget.warnings += "未知组件类型: $type"
                PluginViewNode.Fallback("暂不支持的组件：$type")
            }
        }
    }

    private fun parseChildren(
        arr: JSONArray?,
        depth: Int,
        budget: ParseBudget,
    ): List<PluginViewNode> {
        if (arr == null) return emptyList()
        val out = mutableListOf<PluginViewNode>()
        val limit = minOf(arr.length(), MAX_CHILDREN_PER_CONTAINER)
        if (arr.length() > MAX_CHILDREN_PER_CONTAINER) {
            budget.truncated = true
            budget.warnings += "容器子节点超过 $MAX_CHILDREN_PER_CONTAINER，已截断"
        }
        for (i in 0 until limit) {
            val childObj = arr.optJSONObject(i) ?: continue
            out += parseNode(childObj, depth, budget)
            if (budget.nodesUsed >= MAX_NODES) break
        }
        return out
    }

    private fun parseKeyValue(obj: JSONObject, budget: ParseBudget): PluginViewNode.KeyValue {
        val items = mutableListOf<PluginViewNode.KeyValueItem>()
        val rawItems = obj.opt("items")
        when (rawItems) {
            is JSONArray -> {
                val limit = minOf(rawItems.length(), 24)
                if (rawItems.length() > 24) budget.truncated = true
                for (i in 0 until limit) {
                    val elem = rawItems.opt(i)
                    when (elem) {
                        is JSONArray -> if (elem.length() >= 2) {
                            items += PluginViewNode.KeyValueItem(
                                label = stringifyText(elem.opt(0)).take(64),
                                value = stringifyText(elem.opt(1)).take(160),
                            )
                        }
                        is JSONObject -> items += PluginViewNode.KeyValueItem(
                            label = stringifyText(elem.opt("label")).take(64),
                            value = stringifyText(elem.opt("value")).take(160),
                            tone = PluginTone.parse(elem.optString("tone", "")),
                        )
                    }
                }
            }
            is JSONObject -> {
                val keys = rawItems.keys()
                var count = 0
                while (keys.hasNext() && count < 24) {
                    val key = keys.next()
                    items += PluginViewNode.KeyValueItem(
                        label = key.take(64),
                        value = stringifyText(rawItems.opt(key)).take(160),
                    )
                    count++
                }
            }
        }
        return PluginViewNode.KeyValue(items)
    }

    private fun parseListBlock(obj: JSONObject, budget: ParseBudget): PluginViewNode.ListBlock {
        val arr = obj.optJSONArray("items") ?: JSONArray()
        val limit = minOf(arr.length(), MAX_LIST_OR_TABLE_ROWS)
        if (arr.length() > MAX_LIST_OR_TABLE_ROWS) budget.truncated = true
        val rows = mutableListOf<PluginViewNode.ListRowItem>()
        for (i in 0 until limit) {
            val item = arr.optJSONObject(i) ?: continue
            val title = stringifyText(item.opt("title")).take(120)
            if (title.isEmpty()) continue
            rows += PluginViewNode.ListRowItem(
                title = title,
                subtitle = item.opt("subtitle")?.takeIf { it != JSONObject.NULL }
                    ?.let { stringifyText(it).take(160) }?.takeIf { it.isNotEmpty() },
                trailing = item.opt("trailing")?.takeIf { it != JSONObject.NULL }
                    ?.let { stringifyText(it).take(48) }?.takeIf { it.isNotEmpty() },
                tone = PluginTone.parse(item.optString("tone", "")),
                action = extractActionId(item),
            )
        }
        return PluginViewNode.ListBlock(rows)
    }

    private fun parseTable(obj: JSONObject, budget: ParseBudget): PluginViewNode.Table {
        val colsArr = obj.optJSONArray("columns") ?: JSONArray()
        val colLimit = minOf(colsArr.length(), 8)
        val columns = (0 until colLimit).map { idx ->
            val raw = colsArr.opt(idx)
            if (raw is JSONObject) stringifyText(raw.opt("label")).take(40)
            else stringifyText(raw).take(40)
        }
        val rowsArr = obj.optJSONArray("rows") ?: JSONArray()
        val rowLimit = minOf(rowsArr.length(), MAX_LIST_OR_TABLE_ROWS)
        if (rowsArr.length() > MAX_LIST_OR_TABLE_ROWS) budget.truncated = true
        val rows = (0 until rowLimit).mapNotNull { rIdx ->
            val r = rowsArr.optJSONArray(rIdx) ?: return@mapNotNull null
            (0 until colLimit).map { cIdx ->
                stringifyText(r.opt(cIdx)).take(120)
            }
        }
        return PluginViewNode.Table(columns = columns, rows = rows)
    }

    private fun parseChart(obj: JSONObject, budget: ParseBudget): PluginViewNode.Chart {
        val kindStr = obj.optString("kind", "bar").trim().lowercase()
        val kind = when (kindStr) {
            "line" -> ChartKind.Line
            "donut", "pie" -> ChartKind.Donut
            else -> ChartKind.Bar
        }
        val categoriesArr = obj.optJSONArray("categories") ?: obj.optJSONArray("labels") ?: JSONArray()
        val pointLimit = minOf(categoriesArr.length(), 60)
        if (categoriesArr.length() > 60) budget.truncated = true
        val labels = (0 until pointLimit).map { stringifyText(categoriesArr.opt(it)).take(32) }

        val seriesArr = obj.optJSONArray("series") ?: JSONArray()
        val seriesLimit = minOf(seriesArr.length(), 6)
        val series = (0 until seriesLimit).mapNotNull { idx ->
            val sObj = seriesArr.optJSONObject(idx) ?: return@mapNotNull null
            val valsArr = sObj.optJSONArray("values") ?: JSONArray()
            val vLimit = minOf(valsArr.length(), 60)
            val values = (0 until vLimit).map { vIdx ->
                valsArr.optDouble(vIdx, 0.0).toFloat().let { if (it.isFinite()) it else 0f }
            }
            ChartSeries(
                name = sObj.optString("name", "").trim().take(32).ifEmpty { "序列${idx + 1}" },
                values = values,
            )
        }
        val slices = if (kind == ChartKind.Donut && series.isNotEmpty()) {
            val first = series.first()
            labels.zip(first.values).map { (label, value) ->
                ChartDataPoint(label = label, value = value.coerceAtLeast(0f))
            }
        } else {
            emptyList()
        }
        return PluginViewNode.Chart(
            ChartBlockSpec(
                kind = kind,
                title = obj.optString("title", "").trim().take(64).takeIf { it.isNotEmpty() },
                subtitle = obj.optString("caption", "").trim().take(120).takeIf { it.isNotEmpty() },
                unit = obj.optString("unit", "").trim().take(16).takeIf { it.isNotEmpty() },
                labels = labels,
                series = series,
                slices = slices,
            ),
        )
    }

    private fun parseSteps(obj: JSONObject): PluginViewNode.Steps {
        val arr = obj.optJSONArray("items") ?: JSONArray()
        val limit = minOf(arr.length(), 12)
        val steps = (0 until limit).mapNotNull { idx ->
            val item = arr.optJSONObject(idx) ?: return@mapNotNull null
            val label = stringifyText(item.opt("label")).take(80).ifEmpty {
                stringifyText(item.opt("title")).take(80)
            }
            if (label.isEmpty()) return@mapNotNull null
            val state = when (item.optString("status", "").trim().lowercase()) {
                "done", "completed" -> TaskStepState.Completed
                "current", "running", "in_progress" -> TaskStepState.Running
                "failed", "error" -> TaskStepState.Failed
                else -> TaskStepState.Pending
            }
            TaskStepSpec(
                title = label,
                detail = item.optString("detail", "").trim().take(160).takeIf { it.isNotEmpty() },
                state = state,
            )
        }
        val overallStatus = when {
            steps.any { it.state == TaskStepState.Failed } -> TaskStepState.Failed
            steps.any { it.state == TaskStepState.Running } -> TaskStepState.Running
            steps.isNotEmpty() && steps.all { it.state == TaskStepState.Completed } -> TaskStepState.Completed
            else -> TaskStepState.Pending
        }
        return PluginViewNode.Steps(
            TaskStatusSpec(
                title = obj.optString("title", "").trim().take(64).ifEmpty { "进度" },
                status = overallStatus,
                steps = steps,
            ),
        )
    }

    private fun parseActions(obj: JSONObject): PluginViewNode.Actions {
        val arr = obj.optJSONArray("items") ?: JSONArray()
        val limit = minOf(arr.length(), 4)
        var usedPrimary = false
        val items = (0 until limit).mapNotNull { idx ->
            val item = arr.optJSONObject(idx) ?: return@mapNotNull null
            val label = stringifyText(item.opt("label")).ifEmpty { stringifyText(item.opt("text")) }.take(24)
            val action = extractActionId(item)
            if (label.isEmpty() || action == null) return@mapNotNull null
            val wantsPrimary = item.optString("style", "") == "primary" || item.optBoolean("primary", false)
            val primary = wantsPrimary && !usedPrimary
            if (primary) usedPrimary = true
            PluginViewNode.ButtonItem(text = label, action = action, primary = primary)
        }
        return PluginViewNode.Actions(items)
    }

    private fun parseOptions(obj: JSONObject): PluginViewNode.Options {
        val arr = obj.optJSONArray("options") ?: JSONArray()
        val limit = minOf(arr.length(), 24)
        val entries = (0 until limit).mapNotNull { idx ->
            val item = arr.optJSONObject(idx) ?: return@mapNotNull null
            val label = stringifyText(item.opt("label")).take(80)
            if (label.isEmpty()) return@mapNotNull null
            val value = item.optString("value", "").trim().ifEmpty { label }
            PluginViewNode.OptionEntry(
                label = label,
                value = value,
                description = item.optString("description", "").trim().take(120).takeIf { it.isNotEmpty() },
            )
        }
        val selectedList = when (val rawSel = obj.opt("selected")) {
            is JSONArray -> (0 until rawSel.length()).mapNotNull { stringifyText(rawSel.opt(it)).takeIf { s -> s.isNotEmpty() } }
            is String -> listOf(rawSel).filter { it.isNotEmpty() }
            else -> emptyList()
        }
        return PluginViewNode.Options(
            action = extractActionId(obj) ?: obj.optString("id", "options"),
            multi = obj.optBoolean("multi", false),
            selected = selectedList,
            options = entries,
        )
    }

    private fun extractActionId(obj: JSONObject): String? {
        return when (val raw = obj.opt("action")) {
            is String -> raw.trim().take(64).takeIf { it.isNotEmpty() }
            is JSONObject -> raw.optString("id", "").trim().take(64).takeIf { it.isNotEmpty() }
            else -> obj.optString("id", "").trim().take(64).takeIf { it.isNotEmpty() }
        }
    }

    private fun stringifyText(raw: Any?): String {
        return when (raw) {
            null, JSONObject.NULL -> ""
            is Boolean -> if (raw) "是" else "否"
            else -> raw.toString()
        }
    }
}
