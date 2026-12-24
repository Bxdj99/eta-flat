package io.github.mangi.eta.agent.question

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UserQuestionModelsTest {

    @Test
    fun parsesSpecStripsPrefixesAndSyntheticOtherOptionAndRoundTrips() {
        val raw = """
            {
              "title": "选择界面风格",
              "questions": [
                {
                  "id": "style",
                  "question": "希望采用哪种风格？",
                  "multi_select": false,
                  "options": [
                    { "label": "A. 极简扁平", "description": "轻量零阴影", "recommended": true },
                    { "label": "B：液态玻璃", "description": "折射毛玻璃" },
                    { "label": "其他（自定义填写）" }
                  ]
                }
              ]
            }
        """.trimIndent()

        val spec = UserQuestionPromptSpec.fromArgumentsJson(raw, promptIdOverride = "uq-fixed")
        assertNotNull(spec)
        requireNotNull(spec)
        assertEquals("uq-fixed", spec.promptId)
        assertEquals(1, spec.questions.size)
        val q = spec.questions.single()
        assertEquals(2, q.options.size)
        assertEquals("极简扁平", q.options[0].label)
        assertTrue(q.options[0].recommended)
        assertEquals("液态玻璃", q.options[1].label)

        val decoded = UserQuestionPromptSpec.decode(spec.encode())
        assertEquals(spec, decoded)
    }

    @Test
    fun rejectsQuestionWithFewerThanTwoRealOptions() {
        val raw = """
            {
              "questions": [
                {
                  "question": "只有一项",
                  "options": [
                    { "label": "仅此一项" },
                    { "label": "Other" }
                  ]
                }
              ]
            }
        """.trimIndent()
        assertNull(UserQuestionPromptSpec.fromArgumentsJson(raw))
    }

    @Test
    fun formatsMultiSelectAndCustomOtherReplyCorrectly() {
        val raw = """
            {
              "questions": [
                {
                  "id": "q1",
                  "question": "主选哪一项？",
                  "multi_select": false,
                  "options": [
                    { "label": "方案一" },
                    { "label": "方案二" }
                  ]
                },
                {
                  "id": "q2",
                  "question": "需要哪些附加能力？",
                  "multi_select": true,
                  "options": [
                    { "label": "离线缓存" },
                    { "label": "导出报告" }
                  ]
                }
              ]
            }
        """.trimIndent()
        val spec = UserQuestionPromptSpec.fromArgumentsJson(raw, promptIdOverride = "uq-2")!!
        val answers = mapOf(
            "q1" to UserQuestionAnswerDraft(selectedIndices = setOf(1)),
            "q2" to UserQuestionAnswerDraft(
                selectedIndices = setOf(0),
                otherSelected = true,
                otherText = "加个定时清理",
            ),
        )
        assertTrue(answers.values.all { it.isComplete() })
        assertFalse(UserQuestionAnswerDraft(otherSelected = true, otherText = "   ").isComplete())

        val formatted = formatUserQuestionAnswers(spec, answers)
        assertTrue(formatted.messageToAgent.contains("B：方案二"))
        assertTrue(formatted.messageToAgent.contains("A：离线缓存；C（其他）：加个定时清理"))
        assertTrue(formatted.summaryText.contains("B：方案二"))
    }
}
