package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.question.UserQuestionItem
import io.github.mangi.eta.agent.question.UserQuestionOption
import io.github.mangi.eta.agent.question.UserQuestionPromptSpec
import java.util.UUID
import org.json.JSONObject

/**
 * 单次 Agent run 的循环守卫。
 *
 * - 软提醒：仅在近端 tool_result 尾部追加极短提示，避免修改系统前缀击穿 KV Cache；
 * - 硬熔断：连续失败、连续超时、重复相同失败调用或超过轮次上限时优雅暂停，
 *   构造标准 [UserQuestionPromptSpec] 供用户单手拍板下一步。
 */
internal class AgentLoopGuard(
    val config: Config = Config(),
    private val promptIdFactory: () -> String = { "guard-${UUID.randomUUID()}" },
) {
    data class Config(
        val softReminderRound: Int = 8,
        val hardStopRound: Int = 999,
        val softConsecutiveFailures: Int = 2,
        val hardConsecutiveFailures: Int = 3,
        val hardConsecutiveTimeouts: Int = 2,
        val hardRepeatedFailureSignature: Int = 2,
    )

    data class ToolObservation(
        val toolName: String,
        val argsSignature: String,
        val ok: Boolean,
        val timedOut: Boolean,
        val errorCode: String? = null,
        val errorSummary: String? = null,
    )

    sealed interface GuardDecision {
        data object Continue : GuardDecision

        data class SoftRemind(
            val reasonCode: String,
            val reminderText: String,
        ) : GuardDecision

        data class HardStop(
            val reasonCode: String,
            val userSummary: String,
            val questionSpec: UserQuestionPromptSpec,
        ) : GuardDecision
    }

    private var consecutiveFailedRounds = 0
    private var consecutiveTimeoutRounds = 0
    private var nonWorkRounds = 0
    private var softRoundReminded = false
    private var softFailureRemindedForStreak = false
    private val repeatedFailureCounts = mutableMapOf<String, Int>()

    fun onToolBatchCompleted(
        round: Int,
        observations: List<ToolObservation>,
    ): GuardDecision {
        if (observations.isEmpty()) return GuardDecision.Continue
        // 纯进度同步调用（如 update_task_list）不消耗有效工作轮次，也不干扰失败/超时计数。
        if (observations.all { it.toolName in NON_WORK_TOOLS }) {
            nonWorkRounds += 1
            return GuardDecision.Continue
        }
        val effectiveRound = (round - nonWorkRounds).coerceAtLeast(1)

        val anySucceeded = observations.any { it.ok }
        val allFailed = observations.all { !it.ok }
        val anyTimedOut = observations.any { it.timedOut }

        var triggeredRepeatObs: ToolObservation? = null
        // 同一轮内多个重复调用只计 1 次，避免单次瞬态抖动误判为跨轮死循环。
        val failedKeysThisRound = linkedSetOf<String>()
        observations.forEach { obs ->
            val signatureKey = "${obs.toolName}|${obs.argsSignature}"
            if (obs.ok) {
                repeatedFailureCounts.remove(signatureKey)
            } else if (failedKeysThisRound.add(signatureKey)) {
                val count = (repeatedFailureCounts[signatureKey] ?: 0) + 1
                repeatedFailureCounts[signatureKey] = count
                if (count >= config.hardRepeatedFailureSignature && triggeredRepeatObs == null) {
                    triggeredRepeatObs = obs
                }
            }
        }

        if (allFailed) {
            consecutiveFailedRounds += 1
        } else if (anySucceeded) {
            consecutiveFailedRounds = 0
            softFailureRemindedForStreak = false
        }

        if (anyTimedOut) {
            consecutiveTimeoutRounds += 1
        } else if (anySucceeded) {
            consecutiveTimeoutRounds = 0
        }

        val lastFailure = observations.lastOrNull { !it.ok }

        // 硬熔断优先级高于软提醒。
        if (consecutiveTimeoutRounds >= config.hardConsecutiveTimeouts) {
            return hardStop(
                reasonCode = REASON_CONSECUTIVE_TIMEOUTS,
                round = round,
                headline = "工具已连续 $consecutiveTimeoutRounds 轮超时",
                lastFailure = lastFailure,
            )
        }
        if (consecutiveFailedRounds >= config.hardConsecutiveFailures) {
            return hardStop(
                reasonCode = REASON_CONSECUTIVE_FAILURES,
                round = round,
                headline = "工具已连续失败 $consecutiveFailedRounds 轮",
                lastFailure = lastFailure,
            )
        }
        triggeredRepeatObs?.let { repeated ->
            return hardStop(
                reasonCode = REASON_REPEATED_FAILURE,
                round = round,
                headline = "同一失败调用已重复 ${config.hardRepeatedFailureSignature} 次（${repeated.toolName}）",
                lastFailure = repeated,
            )
        }
        if (effectiveRound >= config.hardStopRound) {
            return hardStop(
                reasonCode = REASON_MAX_ROUNDS,
                round = effectiveRound,
                headline = "已连续执行 $effectiveRound 轮工具调用，达到单轮安全上限",
                lastFailure = lastFailure,
            )
        }

        // 软刹车：同一连续失败阶段或指定轮次仅提醒一次。
        if (consecutiveFailedRounds == config.softConsecutiveFailures && !softFailureRemindedForStreak) {
            softFailureRemindedForStreak = true
            return GuardDecision.SoftRemind(
                reasonCode = REASON_SOFT_CONSECUTIVE_FAILURES,
                reminderText = "\n\n[Runtime 提醒] 工具已连续失败 $consecutiveFailedRounds 轮。请先停下来反思根因，换用不同方法或调用 ask_user_question 向用户确认路径/前提，不要重复失败操作。",
            )
        }
        if (effectiveRound == config.softReminderRound && !softRoundReminded) {
            softRoundReminded = true
            return GuardDecision.SoftRemind(
                reasonCode = REASON_SOFT_MAX_ROUNDS,
                reminderText = "\n\n[Runtime 提醒] 本次任务已连续执行 $effectiveRound 轮工具调用。请评估是否已有足够信息可以收敛作答，或先用 1 句人话同步进展。",
            )
        }

        return GuardDecision.Continue
    }

    private fun hardStop(
        reasonCode: String,
        round: Int,
        headline: String,
        lastFailure: ToolObservation?,
    ): GuardDecision {
        val detail = lastFailure?.let { obs ->
            val parts = buildList {
                add("最近失败工具：` ${obs.toolName} `".replace("` ", "`").replace(" `", "`"))
                obs.errorCode?.takeIf { it.isNotBlank() }?.let { add("错误码 `$it`") }
                obs.errorSummary?.takeIf { it.isNotBlank() }?.let { add(it) }
            }
            "\n- " + parts.joinToString(" · ")
        }.orEmpty()
        val summary = "已自动暂停（第 $round 轮）：$headline。$detail\n\n请在下方选择下一步，或在「其他」中直接补充准确路径或纠偏说明。"
        val spec = UserQuestionPromptSpec(
            promptId = promptIdFactory(),
            title = "执行已暂停，请确认下一步",
            questions = listOf(
                UserQuestionItem(
                    id = "loop_guard_next_step",
                    question = "$headline，希望我怎么处理？",
                    multiSelect = false,
                    options = listOf(
                        UserQuestionOption(
                            label = "继续执行（新一轮最多 ${config.hardStopRound} 轮）",
                            description = "沿用当前进度与上下文继续排查处理",
                            recommended = true,
                        ),
                        UserQuestionOption(
                            label = "仅汇总目前已发现的信息",
                            description = "不再调用工具，直接整理现有结论",
                        ),
                        UserQuestionOption(
                            label = "停止当前任务",
                            description = "结束本次操作，保留当前现场",
                        ),
                    ),
                ),
            ),
        )
        return GuardDecision.HardStop(
            reasonCode = reasonCode,
            userSummary = summary,
            questionSpec = spec,
        )
    }

    companion object {
        const val REASON_CONSECUTIVE_TIMEOUTS = "CONSECUTIVE_TIMEOUTS"
        const val REASON_CONSECUTIVE_FAILURES = "CONSECUTIVE_FAILURES"
        const val REASON_REPEATED_FAILURE = "REPEATED_FAILURE"
        const val REASON_MAX_ROUNDS = "MAX_ROUNDS"
        const val REASON_SOFT_CONSECUTIVE_FAILURES = "SOFT_CONSECUTIVE_FAILURES"
        const val REASON_SOFT_MAX_ROUNDS = "SOFT_MAX_ROUNDS"

        private val NON_WORK_TOOLS = setOf("update_task_list")
        private val WHITESPACE_REGEX = Regex("\\s+")
        private const val MAX_SIGNATURE_CHARS = 256
        private const val MAX_ERROR_SUMMARY_CHARS = 120

        fun observeToolOutcome(
            call: AgentModelClient.ToolCall,
            result: AgentModelClient.ToolResult,
        ): ToolObservation {
            val json = runCatching { JSONObject(result.content) }.getOrNull()
            val ok = json?.optBoolean("ok", true) ?: true
            val code = json?.optString("code")?.trim()?.takeIf { it.isNotEmpty() }
            val exitCode = if (json != null && json.has("exit_code") && !json.isNull("exit_code")) {
                json.optInt("exit_code", 0)
            } else {
                null
            }
            val timedOut = json?.optBoolean("timed_out", false) == true ||
                code == "FILE_TIMEOUT" ||
                exitCode == -2
            val rawMessage = json?.optString("message")?.trim().orEmpty()
                .ifBlank { json?.optString("stderr")?.trim().orEmpty() }
                .ifBlank { if (exitCode != null && exitCode != 0) "exit_code=$exitCode" else "" }
            val summary = rawMessage
                .replace(WHITESPACE_REGEX, " ")
                .trim()
                .take(MAX_ERROR_SUMMARY_CHARS)
                .takeIf { it.isNotEmpty() }
            return ToolObservation(
                toolName = call.name,
                argsSignature = normalizeArgsSignature(call.argumentsJson),
                ok = ok,
                timedOut = timedOut,
                errorCode = code,
                errorSummary = summary,
            )
        }

        internal fun normalizeArgsSignature(argumentsJson: String): String {
            val trimmed = argumentsJson.trim()
            if (trimmed.isEmpty()) return "{}"
            val parsed = runCatching { JSONObject(trimmed) }.getOrNull()
            val canonical = if (parsed != null) {
                parsed.remove("description")
                val keys = parsed.keys().asSequence().toList().sorted()
                buildString {
                    append('{')
                    keys.forEachIndexed { index, key ->
                        if (index > 0) append(',')
                        append(JSONObject.quote(key)).append(':').append(parsed.opt(key)?.toString().orEmpty())
                    }
                    append('}')
                }
            } else {
                trimmed
            }
            return canonical.replace(WHITESPACE_REGEX, " ").take(MAX_SIGNATURE_CHARS)
        }
    }
}
