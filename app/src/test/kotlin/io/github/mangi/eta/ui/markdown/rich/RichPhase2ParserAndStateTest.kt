package io.github.mangi.eta.ui.markdown.rich

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 二期协议层与纯逻辑层的回归测试：只压 [RichBlockParser] 的新解析入口、
 * [DocumentEditHistory] 的撤销/重做栈、[RichInteractionFormatter] 的文本格式化与字数统计。
 *
 * 这些类都是纯 Kotlin 逻辑，不触碰 Compose 组合树，因此可在 JVM 单测里直接跑。
 */
class RichPhase2ParserAndStateTest {

    // ────────────────────────────── parseInteractiveUi ──────────────────────────────

    @Test
    fun parseInteractiveUiSupportsAllFiveControlKinds() {
        val spec = RichBlockParser.parseInteractiveUi(
            """
            {
              "id": "profile-form",
              "title": "Confirm profile",
              "description": "Fill in before we proceed",
              "submitLabel": "Apply",
              "controls": [
                {
                  "id": "tone",
                  "kind": "radio",
                  "label": "Tone",
                  "required": true,
                  "options": [
                    {"value": "formal", "label": "Formal", "description": "Business ready"},
                    {"value": "casual", "label": "Casual"}
                  ]
                },
                {
                  "id": "channels",
                  "kind": "checkbox",
                  "label": "Channels",
                  "defaultValues": ["email"],
                  "options": ["email", "slack", "sms"]
                },
                {
                  "id": "speed",
                  "kind": "segmented",
                  "label": "Speed",
                  "options": ["Slow", "Normal", "Fast"]
                },
                {
                  "id": "length",
                  "kind": "slider",
                  "label": "Length",
                  "min": 100,
                  "max": 500,
                  "step": 50,
                  "unit": "words",
                  "defaultValue": "250"
                },
                {
                  "id": "notes",
                  "type": "textarea",
                  "label": "Notes",
                  "placeholder": "Anything else?",
                  "multiline": true
                }
              ]
            }
            """.trimIndent(),
        )
        assertNotNull(spec)
        requireNotNull(spec)
        assertEquals("profile-form", spec.id)
        assertEquals("Confirm profile", spec.title)
        assertEquals("Apply", spec.submitLabel)
        assertEquals(5, spec.controls.size)

        assertEquals(UiControlKind.Radio, spec.controls[0].kind)
        assertTrue(spec.controls[0].required)
        assertEquals(2, spec.controls[0].options.size)
        assertEquals("Formal", spec.controls[0].options[0].label)
        assertEquals("Business ready", spec.controls[0].options[0].description)

        assertEquals(UiControlKind.Checkbox, spec.controls[1].kind)
        assertEquals(listOf("email", "slack", "sms"), spec.controls[1].options.map { it.value })
        assertEquals(listOf("email"), spec.controls[1].defaultValues)

        assertEquals(UiControlKind.Segmented, spec.controls[2].kind)
        assertEquals("Fast", spec.controls[2].options[2].label)

        assertEquals(UiControlKind.Slider, spec.controls[3].kind)
        assertEquals(100f, spec.controls[3].min, 0.0001f)
        assertEquals(500f, spec.controls[3].max, 0.0001f)
        assertEquals(50f, spec.controls[3].step, 0.0001f)
        assertEquals("words", spec.controls[3].unit)
        assertEquals("250", spec.controls[3].defaultValue)

        assertEquals(UiControlKind.TextInput, spec.controls[4].kind)
        assertTrue(spec.controls[4].multiline)
        assertEquals("Anything else?", spec.controls[4].placeholder)
    }

    @Test
    fun parseInteractiveUiAcceptsKindAndTypeAliases() {
        fun kindOf(field: String): UiControlKind? {
            val spec = RichBlockParser.parseInteractiveUi(
                """{"controls":[{"id":"c","$field":"radio","label":"L","options":["A"]}]}""",
            )
            return spec?.controls?.firstOrNull()?.kind
        }

        assertEquals(UiControlKind.Radio, kindOf("kind"))
        assertEquals(UiControlKind.Radio, kindOf("type"))

        val multi = RichBlockParser.parseInteractiveUi(
            """{"controls":[{"id":"c","type":"multi_select","label":"L","options":["A","B"]}]}""",
        )
        assertEquals(UiControlKind.Checkbox, multi?.controls?.first()?.kind)

        val range = RichBlockParser.parseInteractiveUi(
            """{"controls":[{"id":"c","kind":"range","label":"L"}]}""",
        )
        assertEquals(UiControlKind.Slider, range?.controls?.first()?.kind)
    }

    @Test
    fun parseInteractiveUiToleratesStringOptionArrays() {
        val spec = RichBlockParser.parseInteractiveUi(
            """{"controls":[{"id":"pick","kind":"radio","label":"Pick","options":["Alpha","Beta","  "]}]}""",
        )
        assertNotNull(spec)
        val options = spec!!.controls.single().options
        assertEquals(2, options.size)
        assertEquals("Alpha", options[0].value)
        assertEquals("Alpha", options[0].label)
        assertEquals("Beta", options[1].value)
    }

    @Test
    fun parseInteractiveUiDropsChoiceControlsWithoutOptions() {
        val spec = RichBlockParser.parseInteractiveUi(
            """
            {
              "controls": [
                {"id": "emptyRadio", "kind": "radio", "label": "Nothing"},
                {"id": "emptyCheckbox", "kind": "checkbox", "label": "Nothing"},
                {"id": "kept", "kind": "text", "label": "Kept"}
              ]
            }
            """.trimIndent(),
        )
        assertNotNull(spec)
        assertEquals(1, spec!!.controls.size)
        assertEquals("kept", spec.controls.single().id)
        assertEquals(UiControlKind.TextInput, spec.controls.single().kind)
    }

    @Test
    fun parseInteractiveUiRejectsMalformedAndEmptyPayloads() {
        assertNull(RichBlockParser.parseInteractiveUi("{not json"))
        assertNull(RichBlockParser.parseInteractiveUi("""{"controls":[]}"""))
        // 每个控件都缺 label → 全部被过滤 → 整体返回 null
        assertNull(
            RichBlockParser.parseInteractiveUi(
                """{"controls":[{"id":"a","kind":"text"},{"id":"b","kind":"text"}]}""",
            ),
        )
    }

    // ────────────────────────────── parseDocumentBlock ──────────────────────────────

    @Test
    fun parseDocumentBlockReadsJsonPayload() {
        val doc = RichBlockParser.parseDocumentBlock(
            """
            {
              "id": "spec-1",
              "title": "Release notes",
              "kind": "codedoc",
              "content": "# Release notes\n\n- Faster markdown\n- Flat chat shell",
              "summary": "Two improvements",
              "editable": false
            }
            """.trimIndent(),
        )
        assertNotNull(doc)
        requireNotNull(doc)
        assertEquals("spec-1", doc.id)
        assertEquals("Release notes", doc.title)
        assertEquals(DocumentBlockKind.CodeDoc, doc.kind)
        assertEquals("Two improvements", doc.summary)
        assertFalse(doc.editable)
        assertTrue(doc.content.contains("Faster markdown"))
    }

    @Test
    fun parseDocumentBlockAcceptsFrontMatterHeader() {
        val doc = RichBlockParser.parseDocumentBlock(
            """
            title: Weekly update
            kind: email
            summary: Draft to the team
            editable: true
            ---
            Hi team,

            Shipping on Friday.
            """.trimIndent(),
        )
        assertNotNull(doc)
        requireNotNull(doc)
        assertEquals("Weekly update", doc.title)
        assertEquals(DocumentBlockKind.Email, doc.kind)
        assertEquals("Draft to the team", doc.summary)
        assertTrue(doc.editable)
        assertTrue(doc.content.startsWith("Hi team"))
        assertFalse("front-matter 不应留在正文里", doc.content.contains("editable:"))
    }

    @Test
    fun parseDocumentBlockFallsBackToFirstHeading() {
        val doc = RichBlockParser.parseDocumentBlock(
            """
            {"content": "# Chapter One\n\nBody text goes here."}
            """.trimIndent(),
        )
        assertNotNull(doc)
        assertEquals("Chapter One", doc!!.title)
        assertEquals(DocumentBlockKind.Generic, doc.kind)

        val frontMatterNoTitle = RichBlockParser.parseDocumentBlock(
            """
            kind: notes
            ---
            # Scratchpad
            remember the milk
            """.trimIndent(),
        )
        assertEquals("Scratchpad", frontMatterNoTitle!!.title)
        assertEquals(DocumentBlockKind.Notes, frontMatterNoTitle.kind)
    }

    @Test
    fun parseDocumentBlockRejectsEmptyContentOrMissingSeparator() {
        assertNull(RichBlockParser.parseDocumentBlock(""))
        assertNull(RichBlockParser.parseDocumentBlock("   \n  \n"))
        assertNull(RichBlockParser.parseDocumentBlock("""{"title":"No body"}"""))
        assertNull(
            RichBlockParser.parseDocumentBlock(
                """{"content":"   "}""",
            ),
        )
        // 没有 --- 分隔符，也不是 JSON → 无法判定边界
        assertNull(RichBlockParser.parseDocumentBlock("title: Alone\nno separator here"))
        // 分隔符存在但正文为空
        assertNull(RichBlockParser.parseDocumentBlock("title: X\n---\n   "))
    }

    @Test
    fun richJsonFenceAndPlaceholderLabelsCoverPhaseTwoLanguages() {
        assertTrue(RichBlockParser.isRichJsonFence("eta-ui"))
        assertTrue(RichBlockParser.isRichJsonFence("eta-form"))
        assertTrue(RichBlockParser.isRichJsonFence("eta-doc"))
        assertTrue(RichBlockParser.isRichJsonFence("ETA-DOCUMENT"))
        assertFalse(RichBlockParser.isRichJsonFence("mermaid"))

        assertEquals("Form", RichBlockParser.placeholderLabelFor("eta-ui"))
        assertEquals("Document", RichBlockParser.placeholderLabelFor("eta-writing"))
    }

    // ───────────────────────────── DocumentEditHistory ─────────────────────────────

    @Test
    fun editHistoryCommitsAndDeduplicatesRepeatedText() {
        val history = DocumentEditHistory("v0")
        assertEquals("v0", history.current)
        assertFalse(history.canUndo)
        assertFalse(history.canRedo)

        history.commit("v1")
        history.commit("v2")
        assertEquals("v2", history.current)
        assertTrue(history.canUndo)

        // 重复提交同一内容不应产生新历史项：去重后 undo 直接回到 v1
        history.commit("v2")
        assertEquals("v1", history.undo())
        assertEquals("v0", history.undo())
        assertFalse(history.canUndo)
        assertEquals("v0", history.undo())
    }

    @Test
    fun editHistoryUndoesAndRedoesStepwise() {
        val history = DocumentEditHistory("a")
        history.commit("b")
        history.commit("c")

        assertEquals("b", history.undo())
        assertEquals("a", history.undo())
        assertFalse(history.canUndo)
        assertTrue(history.canRedo)

        assertEquals("b", history.redo())
        assertEquals("c", history.redo())
        assertFalse(history.canRedo)
        assertEquals("c", history.current)
    }

    @Test
    fun editHistoryClearsRedoBranchAfterNewCommit() {
        val history = DocumentEditHistory("a")
        history.commit("b")
        history.commit("c")
        history.undo()
        history.undo()
        assertEquals("a", history.current)
        assertTrue(history.canRedo)

        history.commit("z")
        assertEquals("z", history.current)
        assertFalse("新提交后 redo 分支必须被丢弃", history.canRedo)
        assertEquals("a", history.undo())
        assertEquals("z", history.redo())
    }

    @Test
    fun editHistoryTrimsOldestEntriesBeyondCapacity() {
        val history = DocumentEditHistory("t0", maxEntries = 3)
        history.commit("t1")
        history.commit("t2")
        history.commit("t3")
        history.commit("t4")

        assertEquals("t4", history.current)
        // 容量 3：只保留 t2 / t3 / t4，最旧的 t0、t1 被裁掉
        assertEquals("t3", history.undo())
        assertEquals("t2", history.undo())
        assertFalse("容量上限之外的更旧文本不可再撤销", history.canUndo)
        assertEquals("t2", history.current)
    }

    // ───────────────────────── RichInteractionFormatter ─────────────────────────

    @Test
    fun formSubmissionTextMapsOptionLabelsAndFormatsSliderUnits() {
        val spec = InteractiveUiSpec(
            title = "Confirm profile",
            controls = listOf(
                UiControlSpec(
                    id = "tone",
                    kind = UiControlKind.Radio,
                    label = "Tone",
                    options = listOf(
                        UiOptionSpec(value = "formal", label = "Formal"),
                        UiOptionSpec(value = "casual", label = "Casual"),
                    ),
                ),
                UiControlSpec(
                    id = "channels",
                    kind = UiControlKind.Checkbox,
                    label = "Channels",
                    options = listOf(
                        UiOptionSpec(value = "email", label = "Email"),
                        UiOptionSpec(value = "slack", label = "Slack"),
                        UiOptionSpec(value = "sms", label = "SMS"),
                    ),
                ),
                UiControlSpec(
                    id = "length",
                    kind = UiControlKind.Slider,
                    label = "Length",
                    unit = "words",
                ),
                UiControlSpec(
                    id = "notes",
                    kind = UiControlKind.TextInput,
                    label = "Notes",
                ),
            ),
        )
        val text = RichInteractionFormatter.formatFormSubmission(
            spec,
            mapOf(
                "tone" to listOf("formal"),
                "channels" to listOf("email", "sms", "unknown_value"),
                "length" to listOf("250"),
                "notes" to listOf("  keep it short  "),
            ),
        )

        val lines = text.lines()
        assertEquals("Confirm profile", lines[0])
        assertTrue("单选应映射为标签", text.contains("- Tone：Formal"))
        assertTrue("多选应按固定分隔符拼接并映射标签", text.contains("- Channels：Email、SMS、unknown_value"))
        assertTrue("滑块应带单位", text.contains("- Length：250 words"))
        assertTrue("输入框应去首尾空白", text.contains("- Notes：keep it short"))
    }

    @Test
    fun formSubmissionOmitsEmptyAnswersAndKeepsTitleOnlyWhenPresent() {
        val spec = InteractiveUiSpec(
            title = null,
            controls = listOf(
                UiControlSpec(id = "notes", kind = UiControlKind.TextInput, label = "Notes"),
            ),
        )
        assertEquals("", RichInteractionFormatter.formatFormSubmission(spec, emptyMap()))
        assertEquals(
            "",
            RichInteractionFormatter.formatFormSubmission(spec, mapOf("notes" to listOf("   "))),
        )
        assertEquals(
            "- Notes：hello",
            RichInteractionFormatter.formatFormSubmission(spec, mapOf("notes" to listOf("hello"))),
        )
    }

    @Test
    fun documentFollowUpPromptEmbedsTitleAndRevisedContent() {
        val prompt = RichInteractionFormatter.formatDocumentFollowUpPrompt(
            title = "Release notes",
            revisedContent = "  Shorter paragraph.  ",
        )
        assertTrue(prompt.contains("Release notes"))
        assertTrue(prompt.contains("Shorter paragraph."))
        assertFalse("正文首尾空白应被裁掉", prompt.endsWith("  "))

        val fallback = RichInteractionFormatter.formatDocumentFollowUpPrompt("   ", "body")
        assertTrue("空标题应有兜底文案", fallback.contains("文档"))
    }

    @Test
    fun documentCharacterCountIgnoresWhitespace() {
        assertEquals(0, RichInteractionFormatter.countDocumentCharacters(""))
        assertEquals(0, RichInteractionFormatter.countDocumentCharacters("   \n\t  "))
        assertEquals(5, RichInteractionFormatter.countDocumentCharacters("hello"))
        assertEquals(10, RichInteractionFormatter.countDocumentCharacters("hello world"))
        assertEquals(4, RichInteractionFormatter.countDocumentCharacters("中 文 字 数"))
        // 只跳过空白字符，换行不计入
        assertEquals(
            14,
            RichInteractionFormatter.countDocumentCharacters("line one\nline two"),
        )
    }

    // ───────────────────── DocumentRevisionStore（无需 Compose 组合） ─────────────

    @Test
    fun revisionStoreTracksEditedContentAndResetRestoresOriginal() {
        val store = DocumentRevisionStore()
        val key = "msg::doc"

        assertEquals("original", store.getContent(key, "original"))
        assertFalse(store.isEdited(key))

        store.saveRevision(key, "original", "revised")
        assertEquals("revised", store.getContent(key, "original"))
        assertTrue(store.isEdited(key))

        // 保存回原文视为「未修改」，记录应被移除
        store.saveRevision(key, "original", "original")
        assertEquals("original", store.getContent(key, "original"))
        assertFalse(store.isEdited(key))

        store.saveRevision(key, "original", "again")
        store.resetRevision(key)
        assertEquals("original", store.getContent(key, "original"))
        assertFalse(store.isEdited(key))
    }

    @Test
    fun formStateStoreRecordsAndClearsSubmission() {
        val store = InteractiveFormStateStore()
        val key = "msg::form"
        assertNull(store.getSubmitted(key))

        val record = SubmittedFormRecord(
            values = mapOf("tone" to listOf("formal")),
            summaryText = "Confirm profile\n- Tone：Formal",
        )
        store.markSubmitted(key, record)
        val stored = store.getSubmitted(key)
        assertNotNull(stored)
        assertEquals(listOf("formal"), stored!!.values["tone"])
        assertEquals(record.summaryText, stored.summaryText)

        store.clearSubmitted(key)
        assertNull(store.getSubmitted(key))
    }
}
