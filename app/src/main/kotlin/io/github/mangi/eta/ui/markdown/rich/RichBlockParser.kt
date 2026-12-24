package io.github.mangi.eta.ui.markdown.rich

import io.github.mangi.eta.ui.markdown.safeLinkUrl
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * 富 Markdown 围栏块解析器：对 JSON 容错、对流式/非法输入安全降级。
 */
internal object RichBlockParser {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    fun normalizeLanguage(language: String?): String =
        language?.trim()?.lowercase().orEmpty()

    fun isRichJsonFence(language: String?): Boolean = when (normalizeLanguage(language)) {
        "eta-chart", "chart",
        "eta-gallery", "eta-images",
        "eta-task", "eta-status",
        "eta-ui", "eta-form",
        "eta-doc", "eta-writing", "eta-document",
        "eta-video", "video",
        -> true
        else -> false
    }

    fun isMermaidFence(language: String?): Boolean =
        normalizeLanguage(language) == "mermaid"

    fun placeholderLabelFor(language: String?): String = when (normalizeLanguage(language)) {
        "eta-chart", "chart" -> "Chart"
        "eta-gallery", "eta-images" -> "Gallery"
        "eta-task", "eta-status" -> "Task"
        "eta-ui", "eta-form" -> "Form"
        "eta-doc", "eta-writing", "eta-document" -> "Document"
        "eta-video", "video" -> "Video"
        else -> "RichBlock"
    }

    fun parseMermaid(rawBody: String): MermaidBlockSpec {
        val trimmed = rawBody.trim()
        val lines = trimmed.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toList()

        var title: String? = null
        var firstDirective: String? = null
        var statementCount = 0

        for (line in lines) {
            if (line.startsWith("%%")) {
                if (title == null && line.contains("title:", ignoreCase = true)) {
                    title = line.substringAfter("title:", "").trim().takeIf { it.isNotEmpty() }
                }
                continue
            }
            if (firstDirective == null) {
                firstDirective = line
            } else {
                statementCount += 1
                if (title == null && line.startsWith("title ", ignoreCase = true)) {
                    title = line.substringAfter("title ", "").trim().takeIf { it.isNotEmpty() }
                }
            }
        }

        val kind = detectMermaidKind(firstDirective.orEmpty())
        val nodeHint = when {
            statementCount > 0 -> statementCount
            lines.isNotEmpty() -> 1
            else -> 0
        }
        return MermaidBlockSpec(
            code = trimmed,
            kind = kind,
            title = title,
            nodeCountHint = nodeHint,
        )
    }

    private fun detectMermaidKind(firstLine: String): MermaidDiagramKind {
        val lower = firstLine.lowercase()
        return when {
            lower.startsWith("flowchart") || lower.startsWith("graph") -> MermaidDiagramKind.Flowchart
            lower.startsWith("sequencediagram") -> MermaidDiagramKind.Sequence
            lower.startsWith("classdiagram") -> MermaidDiagramKind.ClassDiagram
            lower.startsWith("statediagram") -> MermaidDiagramKind.StateDiagram
            lower.startsWith("erdiagram") -> MermaidDiagramKind.ErDiagram
            lower.startsWith("gantt") -> MermaidDiagramKind.Gantt
            lower.startsWith("pie") -> MermaidDiagramKind.Pie
            lower.startsWith("mindmap") -> MermaidDiagramKind.Mindmap
            else -> MermaidDiagramKind.Unknown
        }
    }

    fun parseChart(rawBody: String): ChartBlockSpec? {
        val dto = runCatching { json.decodeFromString<ChartPayloadDto>(rawBody.trim()) }.getOrNull()
            ?: return null
        val rawSlices = if (dto.slices.isNotEmpty()) dto.slices else dto.data
        val seriesScalarSlices = dto.series.mapNotNull { s ->
            val label = s.name.trim()
            val scalar = (s.data as? JsonPrimitive)?.contentOrNull?.toFloatOrNull()
            if (label.isEmpty() || scalar == null || !scalar.isFinite() || scalar < 0f) return@mapNotNull null
            ChartDataPoint(
                label = label,
                value = scalar,
                colorHex = (s.colorHex ?: s.color)?.takeIf { it.isNotBlank() },
            )
        }
        val kind = when (dto.type?.trim()?.lowercase()) {
            "bar" -> ChartKind.Bar
            "line" -> ChartKind.Line
            "donut", "pie" -> ChartKind.Donut
            else -> when {
                rawSlices.isNotEmpty() || seriesScalarSlices.isNotEmpty() -> ChartKind.Donut
                dto.series.isNotEmpty() -> ChartKind.Bar
                else -> return null
            }
        }

        val cleanSeries = dto.series
            .mapNotNull { s ->
                val arrayData = (s.data as? JsonArray)
                    ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.toFloatOrNull() }
                    .orEmpty()
                val resolvedValues = if (s.values.isNotEmpty()) s.values else arrayData
                if (resolvedValues.isEmpty() || !resolvedValues.all(Float::isFinite)) return@mapNotNull null
                val resolvedColor = (s.colorHex ?: s.color)?.takeIf { it.isNotBlank() }
                ChartSeries(
                    name = s.name.ifBlank { "Series" },
                    values = resolvedValues,
                    colorHex = resolvedColor,
                )
            }
        val cleanSlices = if (rawSlices.isNotEmpty()) {
            rawSlices.mapNotNull { p ->
                val resolvedLabel = p.label.ifBlank { p.name }.trim()
                val resolvedValue = p.value ?: p.data
                if (resolvedLabel.isEmpty() || resolvedValue == null || !resolvedValue.isFinite() || resolvedValue < 0f) {
                    return@mapNotNull null
                }
                val resolvedColor = (p.colorHex ?: p.color)?.takeIf { it.isNotBlank() }
                ChartDataPoint(
                    label = resolvedLabel,
                    value = resolvedValue,
                    colorHex = resolvedColor,
                )
            }
        } else {
            seriesScalarSlices
        }

        val valid = when (kind) {
            ChartKind.Donut -> cleanSlices.isNotEmpty()
            ChartKind.Bar, ChartKind.Line -> cleanSeries.isNotEmpty()
        }
        if (!valid) return null

        val maxLen = cleanSeries.maxOfOrNull { it.values.size } ?: 0
        val xAxisLabels = extractXAxisLabels(dto.xAxis)
        val resolvedLabels = when {
            dto.labels.isNotEmpty() -> dto.labels
            dto.categories.isNotEmpty() -> dto.categories
            xAxisLabels.isNotEmpty() -> xAxisLabels
            maxLen > 0 -> List(maxLen) { idx -> "${idx + 1}" }
            else -> emptyList()
        }

        return ChartBlockSpec(
            kind = kind,
            title = dto.title?.trim()?.takeIf { it.isNotEmpty() },
            subtitle = dto.subtitle?.trim()?.takeIf { it.isNotEmpty() },
            unit = dto.unit?.trim()?.takeIf { it.isNotEmpty() },
            labels = resolvedLabels,
            series = cleanSeries,
            slices = cleanSlices,
        )
    }

    private fun extractXAxisLabels(xAxis: JsonElement?): List<String> = when (xAxis) {
        is JsonArray -> xAxis.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }
        is JsonObject -> extractXAxisLabels(xAxis["data"] ?: xAxis["categories"] ?: xAxis["labels"])
        else -> emptyList()
    }

    fun parseImageGrid(rawBody: String): ImageGridSpec? {
        val trimmed = rawBody.trim()
        if (trimmed.isEmpty()) return null
        val root = runCatching { json.parseToJsonElement(trimmed) }.getOrNull() ?: return null
        val title: String?
        val subtitle: String?
        val badge: String?
        val layout: ImageGalleryLayout
        val rawArray: JsonArray
        when (root) {
            is JsonArray -> {
                title = null
                subtitle = null
                badge = null
                layout = ImageGalleryLayout.Auto
                rawArray = root
            }
            is JsonObject -> {
                title = root.stringProp("title", "name", "heading")
                subtitle = root.stringProp("subtitle", "query", "keyword", "tag")
                badge = root.stringProp("badge", "tagLabel", "hint", "status")
                layout = when (root.stringProp("layout", "style", "mode")?.lowercase()) {
                    "stack", "carousel", "card", "deck" -> ImageGalleryLayout.Stack
                    "grid" -> ImageGalleryLayout.Grid
                    else -> ImageGalleryLayout.Auto
                }
                val preferred = listOf("items", "images", "photos", "gallery", "list", "data", "results")
                    .firstNotNullOfOrNull { key -> root[key] as? JsonArray }
                rawArray = preferred
                    ?: (root.values.firstOrNull { it is JsonArray } as? JsonArray)
                    ?: return null
            }
            else -> return null
        }

        val items = rawArray
            .mapNotNull { elem ->
                when (elem) {
                    is JsonPrimitive -> {
                        val url = elem.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                        ImageGridItemSpec(url = url, caption = null)
                    }
                    is JsonObject -> {
                        val url = elem.stringProp("url", "src", "path", "image", "uri", "link", "href")
                            ?: return@mapNotNull null
                        val titleText = elem.stringProp("title", "name")
                        val caption = elem.stringProp("caption", "alt", "label", "description", "desc", "text")
                        val author = elem.stringProp("author", "artist", "creator", "userName", "user")
                        val meta = elem.stringProp("meta", "likes", "bookmarks", "stats", "source_site", "site")
                        val referer = elem.stringProp("referer", "referrer")
                        val fallbackUrl = elem.stringProp("fallback_url", "fallbackUrl", "thumb", "thumbnail", "turl")
                        val sourceUrl = elem.stringProp("source_url", "sourceUrl", "pageUrl", "purl")
                        val ratio = elem.floatProp("aspectRatio", "aspect_ratio", "ratio")
                            ?.takeIf { it.isFinite() && it > 0.1f && it < 10f }
                        ImageGridItemSpec(
                            url = url,
                            caption = caption ?: titleText,
                            aspectRatio = ratio,
                            title = titleText,
                            author = author,
                            meta = meta,
                            referer = referer,
                            fallbackUrl = fallbackUrl,
                            sourceUrl = sourceUrl,
                        )
                    }
                    else -> null
                }
            }
            .take(8)
        if (items.isEmpty()) return null
        return ImageGridSpec(
            title = title,
            items = items,
            layout = layout,
            subtitle = subtitle,
            badge = badge,
        )
    }

    private fun JsonObject.stringProp(vararg keys: String): String? =
        keys.firstNotNullOfOrNull { key ->
            (this[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        }

    private fun JsonObject.floatProp(vararg keys: String): Float? =
        keys.firstNotNullOfOrNull { key ->
            (this[key] as? JsonPrimitive)?.contentOrNull?.trim()?.toFloatOrNull()
        }

    private fun JsonObject.intProp(vararg keys: String): Int? =
        keys.firstNotNullOfOrNull { key ->
            (this[key] as? JsonPrimitive)?.contentOrNull?.trim()?.toFloatOrNull()?.toInt()
        }

    fun parseVideoCard(rawBody: String): VideoCardSpec? {
        val trimmed = rawBody.trim()
        if (trimmed.isEmpty()) return null

        val root = runCatching { json.parseToJsonElement(trimmed) }.getOrNull()
        if (root is JsonObject) {
            val rawUrl = root.stringProp("url", "src", "path", "video", "uri") ?: return null
            val url = sanitizeVideoSource(rawUrl) ?: return null
            val title = root.stringProp("title", "name", "heading")
            val subtitle = root.stringProp("subtitle", "description", "desc", "caption")
            val poster = root.stringProp("posterUrl", "poster_url", "poster", "cover", "thumbnail", "thumb")
            val duration = root.intProp("durationSeconds", "duration_seconds", "duration")
                ?.takeIf { it in 1..(24 * 60 * 60) }
            val ratio = root.floatProp("aspectRatio", "aspect_ratio", "ratio")
                ?.takeIf { it.isFinite() && it in 0.4f..3.0f }
            val referer = root.stringProp("referer", "referrer")
            val sourceUrl = root.stringProp("sourceUrl", "source_url", "pageUrl", "page_url")
                ?.let { safeLinkUrl(it) }
            return VideoCardSpec(
                url = url,
                title = title,
                subtitle = subtitle,
                posterUrl = poster,
                durationSeconds = duration,
                aspectRatio = ratio,
                referer = referer,
                sourceUrl = sourceUrl,
            )
        }

        // 单行容错：直接传入公开视频 URL 或手机本地绝对路径
        val singleLine = trimmed.lineSequence()
            .map { it.trim().trim('"', '\'', '<', '>') }
            .firstOrNull { it.isNotEmpty() }
            ?: return null
        val safeUrl = sanitizeVideoSource(singleLine) ?: return null
        return VideoCardSpec(url = safeUrl)
    }

    fun isDirectPlayableVideoSource(url: String): Boolean {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return false
        val lower = trimmed.lowercase()
        if (trimmed.startsWith("/") || lower.startsWith("file://") || lower.startsWith("content://")) {
            return true
        }
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            return false
        }
        val cleanPath = lower.substringBefore('?').substringBefore('#')
        return DIRECT_VIDEO_EXTENSIONS.any { cleanPath.endsWith(it) }
    }

    private fun sanitizeVideoSource(raw: String): String? {
        val cleaned = raw.trim()
        if (cleaned.isEmpty()) return null
        val lower = cleaned.lowercase()
        if (cleaned.startsWith("/")) return cleaned
        if (lower.startsWith("file://") || lower.startsWith("content://")) return cleaned
        return safeLinkUrl(cleaned)
    }

    private val DIRECT_VIDEO_EXTENSIONS = listOf(
        ".mp4", ".m4v", ".webm", ".mkv", ".mov", ".3gp", ".m3u8", ".mpd",
    )

    fun parseTaskStatus(rawBody: String): TaskStatusSpec? {
        val dto = runCatching { json.decodeFromString<TaskStatusPayloadDto>(rawBody.trim()) }.getOrNull()
            ?: return null
        val title = (dto.title ?: dto.name ?: dto.task)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val rawSteps = listOf(dto.steps, dto.tasks, dto.items, dto.subtasks, dto.stages)
            .firstOrNull { it.isNotEmpty() }
            .orEmpty()
        val steps = rawSteps.mapNotNull { step ->
            val stepTitle = (step.title ?: step.name ?: step.label)?.trim()?.takeIf { it.isNotEmpty() }
                ?: return@mapNotNull null
            val stepDetail = (step.detail ?: step.description)?.trim()?.takeIf { it.isNotEmpty() }
            TaskStepSpec(
                title = stepTitle,
                detail = stepDetail,
                state = parseTaskState(step.state ?: step.status, fallback = TaskStepState.Pending),
            )
        }
        val status = parseTaskState(dto.status ?: dto.state, fallback = TaskStepState.Running)
        val progress = dto.progress
            ?.takeIf { it.isFinite() }
            ?.let { if (it > 1f && it <= 100f) it / 100f else it }
            ?.coerceIn(0f, 1f)
        return TaskStatusSpec(
            title = title,
            summary = (dto.summary ?: dto.description)?.trim()?.takeIf { it.isNotEmpty() },
            status = status,
            progress = progress,
            steps = steps,
        )
    }

    private fun parseTaskState(raw: String?, fallback: TaskStepState): TaskStepState =
        when (raw?.trim()?.lowercase()) {
            "pending", "queued", "todo", "waiting" -> TaskStepState.Pending
            "running", "in_progress", "active", "working" -> TaskStepState.Running
            "completed", "done", "success", "succeeded", "finished" -> TaskStepState.Completed
            "failed", "error", "cancelled", "canceled" -> TaskStepState.Failed
            else -> fallback
        }

    fun parseInteractiveUi(rawBody: String): InteractiveUiSpec? {
        val dto = runCatching { json.decodeFromString<InteractiveUiPayloadDto>(rawBody.trim()) }.getOrNull()
            ?: return null
        val rawControls = listOf(dto.controls, dto.fields, dto.items, dto.questions, dto.inputs)
            .firstOrNull { it.isNotEmpty() }
            .orEmpty()
        val controls = rawControls.mapIndexedNotNull { index, item ->
            val kind = parseUiControlKind(item.kind ?: item.type) ?: return@mapIndexedNotNull null
            val label = (item.label ?: item.title ?: item.name)?.trim()?.takeIf { it.isNotEmpty() }
                ?: return@mapIndexedNotNull null
            val id = item.id?.trim()?.takeIf { it.isNotEmpty() } ?: "field_${index + 1}"
            val options = parseUiOptions(item.options ?: item.choices)
            val linkUrl = if (kind == UiControlKind.Link) {
                (item.url ?: item.href ?: item.link)?.let(::safeLinkUrl)
                    ?: return@mapIndexedNotNull null
            } else {
                null
            }
            when (kind) {
                UiControlKind.Radio, UiControlKind.Checkbox, UiControlKind.Segmented ->
                    if (options.isEmpty()) return@mapIndexedNotNull null
                UiControlKind.Slider, UiControlKind.TextInput, UiControlKind.Link -> Unit
            }
            val safeMin = item.min.takeIf { it.isFinite() } ?: 0f
            val safeMax = item.max.takeIf { it.isFinite() && it > safeMin } ?: (safeMin + 100f)
            val safeStep = item.step.takeIf { it.isFinite() && it > 0f } ?: 1f
            UiControlSpec(
                id = id,
                kind = kind,
                label = label,
                description = item.description?.trim()?.takeIf { it.isNotEmpty() },
                required = item.required,
                options = options,
                defaultValue = item.defaultValue?.trim()?.takeIf { it.isNotEmpty() },
                defaultValues = item.defaultValues.map { it.trim() }.filter { it.isNotEmpty() },
                min = safeMin,
                max = safeMax,
                step = safeStep,
                unit = item.unit?.trim()?.takeIf { it.isNotEmpty() },
                placeholder = item.placeholder?.trim()?.takeIf { it.isNotEmpty() },
                multiline = item.multiline,
                url = linkUrl,
                buttonText = (item.buttonText ?: item.actionText)?.trim()?.takeIf { it.isNotEmpty() },
            )
        }
        if (controls.isEmpty()) return null
        return InteractiveUiSpec(
            id = dto.id?.trim()?.takeIf { it.isNotEmpty() },
            title = dto.title?.trim()?.takeIf { it.isNotEmpty() },
            description = dto.description?.trim()?.takeIf { it.isNotEmpty() },
            submitLabel = (dto.submitLabel ?: dto.submit)?.trim()?.takeIf { it.isNotEmpty() },
            controls = controls,
        )
    }

    private fun parseUiControlKind(raw: String?): UiControlKind? =
        when (raw?.trim()?.lowercase()) {
            "radio", "single", "single_select", "select" -> UiControlKind.Radio
            "checkbox", "multi", "multi_select", "multiselect" -> UiControlKind.Checkbox
            "segmented", "segment", "toggle", "tabs" -> UiControlKind.Segmented
            "slider", "range", "number" -> UiControlKind.Slider
            "input", "text", "text_input", "textinput", "textarea" -> UiControlKind.TextInput
            "link", "url", "action_link", "deeplink", "open_url" -> UiControlKind.Link
            else -> null
        }

    private fun parseUiOptions(raw: JsonElement?): List<UiOptionSpec> {
        val array = raw as? JsonArray ?: return emptyList()
        return array.mapNotNull { elem ->
            when (elem) {
                is JsonPrimitive -> {
                    val text = elem.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                    UiOptionSpec(value = text, label = text)
                }
                is JsonObject -> {
                    val label = (elem["label"] as? JsonPrimitive)?.contentOrNull?.trim()
                    val value = (elem["value"] as? JsonPrimitive)?.contentOrNull?.trim()
                    val resolvedLabel = label?.takeIf { it.isNotEmpty() }
                        ?: value?.takeIf { it.isNotEmpty() }
                        ?: return@mapNotNull null
                    val resolvedValue = value?.takeIf { it.isNotEmpty() } ?: resolvedLabel
                    val desc = (elem["description"] as? JsonPrimitive)?.contentOrNull?.trim()
                        ?.takeIf { it.isNotEmpty() }
                    UiOptionSpec(value = resolvedValue, label = resolvedLabel, description = desc)
                }
                else -> null
            }
        }
    }

    fun parseDocumentBlock(rawBody: String): DocumentBlockSpec? {
        val trimmed = rawBody.trim()
        if (trimmed.isEmpty()) return null

        val dto = runCatching { json.decodeFromString<DocumentPayloadDto>(trimmed) }.getOrNull()
        if (dto != null) {
            val content = listOf(dto.content, dto.body, dto.text, dto.markdown)
                .firstNotNullOfOrNull { it?.trim()?.takeIf(String::isNotEmpty) }
                ?: return null
            val title = dto.title?.trim()?.takeIf { it.isNotEmpty() }
                ?: extractFirstHeading(content)
                ?: "Untitled"
            return DocumentBlockSpec(
                id = dto.id?.trim()?.takeIf { it.isNotEmpty() },
                title = title,
                kind = parseDocumentKind(dto.kind ?: dto.type),
                content = content,
                summary = (dto.summary ?: dto.description)?.trim()?.takeIf { it.isNotEmpty() },
                editable = dto.editable,
            )
        }

        // Front-matter 容错格式：`title: ... \n kind: ... \n --- \n 正文`
        val separatorMatch = Regex("""(?m)^\s*---\s*$""").find(trimmed)
        if (separatorMatch != null) {
            val headerPart = trimmed.substring(0, separatorMatch.range.first)
            val bodyPart = trimmed.substring(separatorMatch.range.last + 1).trim()
            if (bodyPart.isNotEmpty()) {
                var fmTitle: String? = null
                var fmKind: String? = null
                var fmSummary: String? = null
                var fmEditable = true
                headerPart.lineSequence().forEach { line ->
                    val colon = line.indexOf(':')
                    if (colon > 0) {
                        val key = line.substring(0, colon).trim().lowercase()
                        val value = line.substring(colon + 1).trim().trim('"', '\'')
                        when (key) {
                            "title" -> if (value.isNotEmpty()) fmTitle = value
                            "kind", "type" -> if (value.isNotEmpty()) fmKind = value
                            "summary" -> if (value.isNotEmpty()) fmSummary = value
                            "editable" -> fmEditable = value.lowercase() != "false"
                        }
                    }
                }
                val resolvedTitle = fmTitle ?: extractFirstHeading(bodyPart) ?: "Untitled"
                return DocumentBlockSpec(
                    title = resolvedTitle,
                    kind = parseDocumentKind(fmKind),
                    content = bodyPart,
                    summary = fmSummary,
                    editable = fmEditable,
                )
            }
        }
        return null
    }

    private fun extractFirstHeading(content: String): String? =
        content.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.startsWith("#") }
            ?.trimStart('#')
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

    private fun parseDocumentKind(raw: String?): DocumentBlockKind =
        when (raw?.trim()?.lowercase()) {
            "article", "post", "essay", "blog" -> DocumentBlockKind.Article
            "email", "mail", "letter" -> DocumentBlockKind.Email
            "outline", "plan", "structure" -> DocumentBlockKind.Outline
            "notes", "note", "memo" -> DocumentBlockKind.Notes
            "code", "codedoc", "code_doc", "spec", "rfc" -> DocumentBlockKind.CodeDoc
            else -> DocumentBlockKind.Generic
        }

    @Serializable
    private data class InteractiveUiPayloadDto(
        val id: String? = null,
        val title: String? = null,
        val description: String? = null,
        val submitLabel: String? = null,
        val submit: String? = null,
        val controls: List<UiControlDto> = emptyList(),
        val fields: List<UiControlDto> = emptyList(),
        val items: List<UiControlDto> = emptyList(),
        val questions: List<UiControlDto> = emptyList(),
        val inputs: List<UiControlDto> = emptyList(),
    )

    @Serializable
    private data class UiControlDto(
        val id: String? = null,
        val kind: String? = null,
        val type: String? = null,
        val label: String? = null,
        val title: String? = null,
        val name: String? = null,
        val description: String? = null,
        val required: Boolean = false,
        val options: JsonElement? = null,
        val choices: JsonElement? = null,
        val defaultValue: String? = null,
        val defaultValues: List<String> = emptyList(),
        val min: Float = 0f,
        val max: Float = 100f,
        val step: Float = 1f,
        val unit: String? = null,
        val placeholder: String? = null,
        val multiline: Boolean = false,
        val url: String? = null,
        val href: String? = null,
        val link: String? = null,
        val buttonText: String? = null,
        val actionText: String? = null,
    )

    @Serializable
    private data class DocumentPayloadDto(
        val id: String? = null,
        val title: String? = null,
        val kind: String? = null,
        val type: String? = null,
        val content: String? = null,
        val body: String? = null,
        val text: String? = null,
        val markdown: String? = null,
        val summary: String? = null,
        val description: String? = null,
        val editable: Boolean = true,
    )

    @Serializable
    private data class ChartPayloadDto(
        val type: String? = null,
        val title: String? = null,
        val subtitle: String? = null,
        val unit: String? = null,
        val labels: List<String> = emptyList(),
        val categories: List<String> = emptyList(),
        val xAxis: JsonElement? = null,
        val series: List<ChartSeriesDto> = emptyList(),
        val slices: List<ChartSliceDto> = emptyList(),
        val data: List<ChartSliceDto> = emptyList(),
    )

    @Serializable
    private data class ChartSeriesDto(
        val name: String = "",
        val values: List<Float> = emptyList(),
        val data: JsonElement? = null,
        val colorHex: String? = null,
        val color: String? = null,
    )

    @Serializable
    private data class ChartSliceDto(
        val label: String = "",
        val name: String = "",
        val value: Float? = null,
        val data: Float? = null,
        val colorHex: String? = null,
        val color: String? = null,
    )

    @Serializable
    private data class TaskStatusPayloadDto(
        val title: String? = null,
        val name: String? = null,
        val task: String? = null,
        val summary: String? = null,
        val description: String? = null,
        val status: String? = null,
        val state: String? = null,
        val progress: Float? = null,
        val steps: List<TaskStepDto> = emptyList(),
        val tasks: List<TaskStepDto> = emptyList(),
        val items: List<TaskStepDto> = emptyList(),
        val subtasks: List<TaskStepDto> = emptyList(),
        val stages: List<TaskStepDto> = emptyList(),
    )

    @Serializable
    private data class TaskStepDto(
        val title: String? = null,
        val name: String? = null,
        val label: String? = null,
        val detail: String? = null,
        val description: String? = null,
        val state: String? = null,
        val status: String? = null,
    )
}
