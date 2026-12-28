package io.github.mangi.eta.agent.question

import androidx.compose.runtime.Immutable
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

@Immutable
internal data class UserQuestionOption(
    val label: String,
    val description: String = "",
    val recommended: Boolean = false,
)

@Immutable
internal data class UserQuestionItem(
    val id: String,
    val question: String,
    val multiSelect: Boolean = false,
    val options: List<UserQuestionOption>,
)

@Immutable
internal data class UserQuestionPromptSpec(
    val promptId: String,
    val title: String = "",
    val questions: List<UserQuestionItem>,
) {
    fun encode(): String = JSONObject()
        .put(KEY_TYPE, WIRE_TYPE)
        .put(KEY_PROMPT_ID, promptId)
        .put(KEY_TITLE, title)
        .put(
            KEY_QUESTIONS,
            JSONArray().apply {
                questions.forEach { q ->
                    put(
                        JSONObject()
                            .put(KEY_ID, q.id)
                            .put(KEY_QUESTION, q.question)
                            .put(KEY_MULTI_SELECT, q.multiSelect)
                            .put(
                                KEY_OPTIONS,
                                JSONArray().apply {
                                    q.options.forEach { opt ->
                                        put(
                                            JSONObject()
                                                .put(KEY_LABEL, opt.label)
                                                .put(KEY_DESCRIPTION, opt.description)
                                                .put(KEY_RECOMMENDED, opt.recommended),
                                        )
                                    }
                                },
                            ),
                    )
                }
            },
        )
        .toString()

    companion object {
        private const val WIRE_TYPE = "eta_user_question_v1"
        private const val KEY_TYPE = "_type"
        private const val KEY_PROMPT_ID = "prompt_id"
        private const val KEY_TITLE = "title"
        private const val KEY_QUESTIONS = "questions"
        private const val KEY_ID = "id"
        private const val KEY_QUESTION = "question"
        private const val KEY_MULTI_SELECT = "multi_select"
        private const val KEY_OPTIONS = "options"
        private const val KEY_LABEL = "label"
        private const val KEY_DESCRIPTION = "description"
        private const val KEY_RECOMMENDED = "recommended"

        fun fromArgumentsJson(
            rawJson: String,
            promptIdOverride: String? = null,
        ): UserQuestionPromptSpec? = runCatching {
            val root = JSONObject(rawJson)
            val title = root.optString(KEY_TITLE).trim()
            val arr = root.optJSONArray(KEY_QUESTIONS) ?: return@runCatching null
            val questions = buildList {
                for (i in 0 until minOf(arr.length(), 4)) {
                    val qObj = arr.optJSONObject(i) ?: continue
                    val qText = qObj.optString(KEY_QUESTION).trim()
                    if (qText.isEmpty()) continue
                    val qId = qObj.optString(KEY_ID).trim().ifBlank { "q_${i + 1}" }
                    val multiSelect = qObj.optBoolean(KEY_MULTI_SELECT, false)
                    val optArr = qObj.optJSONArray(KEY_OPTIONS) ?: continue
                    val rawOptions = buildList {
                        for (j in 0 until minOf(optArr.length(), 8)) {
                            val optObj = optArr.optJSONObject(j) ?: continue
                            val label = stripLeadingOptionPrefix(optObj.optString(KEY_LABEL).trim())
                            if (label.isEmpty()) continue
                            val desc = optObj.optString(KEY_DESCRIPTION).trim()
                            val rec = optObj.optBoolean(KEY_RECOMMENDED, false)
                            add(UserQuestionOption(label = label, description = desc, recommended = rec))
                        }
                    }
                    val filtered = rawOptions.filterNot { isSyntheticOtherOption(it.label) }.take(6)
                    if (filtered.size < 2) return@runCatching null
                    add(
                        UserQuestionItem(
                            id = qId,
                            question = qText,
                            multiSelect = multiSelect,
                            options = filtered,
                        ),
                    )
                }
            }
            if (questions.isEmpty()) return@runCatching null
            UserQuestionPromptSpec(
                promptId = promptIdOverride?.takeIf { it.isNotBlank() }
                    ?: "uq-${UUID.randomUUID()}",
                title = title,
                questions = questions,
            )
        }.getOrNull()

        fun decode(raw: String?): UserQuestionPromptSpec? {
            if (raw.isNullOrBlank()) return null
            return runCatching {
                val obj = JSONObject(raw)
                if (obj.optString(KEY_TYPE) != WIRE_TYPE) return@runCatching null
                val promptId = obj.optString(KEY_PROMPT_ID).trim().takeIf { it.isNotEmpty() }
                    ?: return@runCatching null
                val title = obj.optString(KEY_TITLE).trim()
                val arr = obj.optJSONArray(KEY_QUESTIONS) ?: return@runCatching null
                val questions = buildList {
                    for (i in 0 until arr.length()) {
                        val qObj = arr.optJSONObject(i) ?: continue
                        val qId = qObj.optString(KEY_ID).trim().ifBlank { "q_${i + 1}" }
                        val qText = qObj.optString(KEY_QUESTION).trim()
                        if (qText.isEmpty()) continue
                        val multiSelect = qObj.optBoolean(KEY_MULTI_SELECT, false)
                        val optArr = qObj.optJSONArray(KEY_OPTIONS) ?: continue
                        val options = buildList {
                            for (j in 0 until optArr.length()) {
                                val optObj = optArr.optJSONObject(j) ?: continue
                                val label = optObj.optString(KEY_LABEL).trim()
                                if (label.isEmpty()) continue
                                add(
                                    UserQuestionOption(
                                        label = label,
                                        description = optObj.optString(KEY_DESCRIPTION).trim(),
                                        recommended = optObj.optBoolean(KEY_RECOMMENDED, false),
                                    ),
                                )
                            }
                        }
                        if (options.isNotEmpty()) {
                            add(
                                UserQuestionItem(
                                    id = qId,
                                    question = qText,
                                    multiSelect = multiSelect,
                                    options = options,
                                ),
                            )
                        }
                    }
                }
                if (questions.isEmpty()) null else UserQuestionPromptSpec(promptId, title, questions)
            }.getOrNull()
        }

        private val LEADING_LETTER_PREFIX = Regex("""^[A-Za-z][\.、:：\)\]]\s*""")

        private fun stripLeadingOptionPrefix(label: String): String =
            label.replaceFirst(LEADING_LETTER_PREFIX, "").trim()

        private fun isSyntheticOtherOption(label: String): Boolean {
            val lower = label.lowercase()
            return lower == "other" ||
                lower == "其他" ||
                lower.startsWith("其他（") ||
                lower.startsWith("其他(") ||
                lower.startsWith("other (") ||
                lower.contains("自定义填写") ||
                lower.contains("自己填写")
        }
    }
}

@Immutable
internal data class UserQuestionAnswerDraft(
    val selectedIndices: Set<Int> = emptySet(),
    val otherSelected: Boolean = false,
    val otherText: String = "",
) {
    fun isComplete(): Boolean =
        selectedIndices.isNotEmpty() || (otherSelected && otherText.isNotBlank())
}

internal data class FormattedUserQuestionReply(
    val messageToAgent: String,
    val summaryText: String,
)

internal fun optionLetterForIndex(index: Int): String =
    ('A'.code + index.coerceIn(0, 25)).toChar().toString()

internal fun formatUserQuestionAnswers(
    spec: UserQuestionPromptSpec,
    answers: Map<String, UserQuestionAnswerDraft>,
): FormattedUserQuestionReply {
    val messageLines = mutableListOf<String>()
    val summaryParts = mutableListOf<String>()
    spec.questions.forEachIndexed { qIdx, q ->
        val draft = answers[q.id] ?: UserQuestionAnswerDraft()
        val chosen = mutableListOf<String>()
        q.options.forEachIndexed { oIdx, opt ->
            if (oIdx in draft.selectedIndices) {
                chosen += "${optionLetterForIndex(oIdx)}：${opt.label}"
            }
        }
        if (draft.otherSelected && draft.otherText.isNotBlank()) {
            val letter = optionLetterForIndex(q.options.size)
            chosen += "$letter（其他）：${draft.otherText.trim()}"
        }
        val joined = if (chosen.isEmpty()) "（已跳过）" else chosen.joinToString("；")
        if (spec.questions.size == 1) {
            messageLines += "我选择：$joined"
        } else {
            messageLines += "${qIdx + 1}. ${q.question}\n→ $joined"
        }
        summaryParts += joined
    }
    return FormattedUserQuestionReply(
        messageToAgent = messageLines.joinToString("\n\n"),
        summaryText = summaryParts.joinToString(" | "),
    )
}
