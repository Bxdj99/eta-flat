package io.github.mangi.eta.agent.subagent

import io.github.mangi.eta.R
import io.github.mangi.eta.agent.runtime.AgentTokenUsage
import io.github.mangi.eta.agent.runtime.ipc.AgentEvent
import io.github.mangi.eta.agent.terminal.files.FileActivityPayload
import io.github.mangi.eta.core.AppStrings

/**
 * 追踪 Subagent 或双阶段编排 Executor 内部执行步骤、文本输出与 token 消耗，
 * 并生成可跨进程传输和持久化的 [SubagentActivitySnapshot]。
 */
internal class SubagentStepTracker(
    private val subagentId: String,
    private val subagentType: String,
    private val description: String,
    private val prompt: String,
    private val model: String,
    private val resumed: Boolean,
) {
    private val lock = Any()
    private val steps = mutableListOf<SubagentStepSnapshot>()
    private var totalToolSteps = 0
    private var status = SubagentActivitySnapshot.STATUS_RUNNING
    private var currentAction = AppStrings.get(R.string.subagent_i18n_action_thinking, "正在思考…")
    private val roundTexts = linkedMapOf<Int, StringBuilder>()
    private var finalOutput = ""
    private var errorText: String? = null
    private var latestTurnUsage: AgentTokenUsage? = null
    private var pendingStepUsage: AgentTokenUsage? = null
    private var compactionInputTokens = 0
    private var compactionCachedTokens = 0
    private var compactionCacheWriteTokens = 0
    private var compactionOutputTokens = 0
    private var compactionReasoningTokens = 0
    private var compactionLlmMs = 0L

    fun onChildEvent(event: AgentEvent): Boolean = synchronized(lock) {
        when (event) {
            is AgentEvent.RoundStarted -> {
                pendingStepUsage = null
                currentAction = if (event.round <= 1) {
                    AppStrings.get(R.string.subagent_i18n_action_thinking, "正在思考…")
                } else {
                    AppStrings.get(R.string.subagent_i18n_action_thinking_round, "第 %1\$d 轮思考…", event.round)
                }
                true
            }

            is AgentEvent.AssistantBlockDelta -> when (event.kind) {
                AgentEvent.AssistantBlockKind.THINKING -> {
                    val stepId = "thinking-${event.round}-${event.index}"
                    val existingIndex = steps.indexOfFirst { it.id == stepId }
                    if (existingIndex >= 0) {
                        val current = steps[existingIndex]
                        steps[existingIndex] = current.copy(
                            detail = (current.detail + event.delta).takeLastUtf16Safe(MAX_STEP_DETAIL_CHARS),
                            status = SubagentStepSnapshot.STATUS_RUNNING,
                        )
                    } else {
                        steps += SubagentStepSnapshot(
                            id = stepId,
                            kind = SubagentStepSnapshot.KIND_THINKING,
                            title = AppStrings.get(R.string.subagent_i18n_step_thinking, "思考"),
                            detail = event.delta.takeLastUtf16Safe(MAX_STEP_DETAIL_CHARS),
                            status = SubagentStepSnapshot.STATUS_RUNNING,
                        )
                    }
                    currentAction = AppStrings.get(R.string.subagent_i18n_action_thinking, "正在思考…")
                    false
                }

                AgentEvent.AssistantBlockKind.TEXT -> {
                    roundTexts.getOrPut(event.round) { StringBuilder() }.append(event.delta)
                    currentAction = AppStrings.get(R.string.subagent_i18n_action_summarizing, "正在整理汇报…")
                    false
                }

                AgentEvent.AssistantBlockKind.TOOL_CALL -> false
            }

            is AgentEvent.AssistantBlockEnd -> when (event.kind) {
                AgentEvent.AssistantBlockKind.THINKING -> {
                    val stepId = "thinking-${event.round}-${event.index}"
                    val existingIndex = steps.indexOfFirst { it.id == stepId }
                    if (existingIndex >= 0) {
                        val current = steps[existingIndex]
                        steps[existingIndex] = current.copy(
                            detail = (event.replacementContent ?: current.detail)
                                .trim()
                                .takeLastUtf16Safe(MAX_STEP_DETAIL_CHARS),
                            status = SubagentStepSnapshot.STATUS_SUCCESS,
                        )
                    }
                    true
                }

                AgentEvent.AssistantBlockKind.TEXT -> {
                    if (event.replacementContent != null) {
                        roundTexts[event.round] = StringBuilder(event.replacementContent)
                    }
                    true
                }

                AgentEvent.AssistantBlockKind.TOOL_CALL -> false
            }

            is AgentEvent.ToolStarted -> {
                finishRunningThinkingSteps()
                val stepId = "tool-${event.round}-${event.toolCallId}"
                val title = event.argsPreview.ifBlank { event.name }
                val readableCommand = FileActivityPayload.decode(event.command)?.oneLineSummary()
                    ?: event.command?.trim().orEmpty()
                val detail = readableCommand.takeUtf16Safe(MAX_STEP_DETAIL_CHARS)
                if (steps.none { it.id == stepId }) {
                    totalToolSteps += 1
                    steps += SubagentStepSnapshot(
                        id = stepId,
                        kind = SubagentStepSnapshot.KIND_TOOL,
                        title = title,
                        detail = detail,
                        status = SubagentStepSnapshot.STATUS_RUNNING,
                        toolName = event.name,
                    )
                }
                currentAction = title
                true
            }

            is AgentEvent.ToolFinished -> {
                val stepId = "tool-${event.round}-${event.toolCallId}"
                val existingIndex = steps.indexOfLast { it.id == stepId }
                val stepStatus = if (event.success == false) {
                    SubagentStepSnapshot.STATUS_FAILED
                } else {
                    SubagentStepSnapshot.STATUS_SUCCESS
                }
                if (existingIndex >= 0) {
                    val current = steps[existingIndex]
                    val headDetail = FileActivityPayload.decode(event.command)?.oneLineSummary()
                        ?.takeIf { it.isNotBlank() }
                        ?: current.detail.takeIf { it.isNotBlank() }
                    val combinedDetail = listOfNotNull(
                        headDetail,
                        event.resultSummary.trim().takeIf { it.isNotBlank() },
                    ).joinToString("\n").takeUtf16Safe(MAX_STEP_DETAIL_CHARS)
                    steps[existingIndex] = current.copy(
                        status = stepStatus,
                        detail = combinedDetail,
                    )
                }
                currentAction = AppStrings.get(R.string.subagent_i18n_action_analyzing, "正在分析结果…")
                true
            }

            is AgentEvent.UsageReceived -> {
                if (event.usage.stepCount != null) {
                    latestTurnUsage = event.usage
                    pendingStepUsage = null
                } else {
                    pendingStepUsage = event.usage
                }
                false
            }

            is AgentEvent.ContextCompaction -> {
                if (event.phase == AgentEvent.ContextCompaction.PHASE_COMPLETED) {
                    event.usage?.let { usage ->
                        compactionInputTokens += usage.inputTokens ?: 0
                        compactionCachedTokens += usage.cachedTokens ?: 0
                        compactionCacheWriteTokens += usage.cacheWriteTokens ?: 0
                        compactionOutputTokens += usage.outputTokens ?: 0
                        compactionReasoningTokens += usage.reasoningTokens ?: 0
                        compactionLlmMs += usage.llmMs ?: 0L
                    }
                }
                false
            }

            is AgentEvent.ModelRetryScheduled -> {
                val delaySeconds = (event.delayMs / 1_000).coerceAtLeast(1)
                currentAction = AppStrings.get(
                    R.string.subagent_i18n_action_retrying,
                    "模型暂时不可用，%1\$d 秒后重试（%2\$d/%3\$d）…",
                    delaySeconds,
                    event.attempt,
                    event.maxAttempts,
                )
                true
            }

            else -> false
        }
    }

    fun markCompleted(content: String) = synchronized(lock) {
        finishRunningThinkingSteps()
        status = SubagentActivitySnapshot.STATUS_COMPLETED
        finalOutput = content.trim().takeUtf16Safe(MAX_OUTPUT_CHARS)
        val tools = toolCount()
        currentAction = if (tools > 0) {
            AppStrings.get(R.string.subagent_completed_with_tools, "完成 · %1\$d 次工具调用", tools)
        } else {
            AppStrings.get(R.string.subagent_status_completed, "完成")
        }
    }

    fun markFailed(error: String, partial: String) = synchronized(lock) {
        finishAllRunningSteps(SubagentStepSnapshot.STATUS_FAILED)
        status = SubagentActivitySnapshot.STATUS_FAILED
        errorText = error.takeUtf16Safe(1_000)
        if (partial.isNotBlank()) finalOutput = partial.takeUtf16Safe(MAX_OUTPUT_CHARS)
        currentAction = error.lineSequence().firstOrNull()?.takeUtf16Safe(80)
            ?: AppStrings.get(R.string.subagent_i18n_action_failed, "执行失败")
    }

    fun markCancelled(partial: String) = synchronized(lock) {
        finishAllRunningSteps(SubagentStepSnapshot.STATUS_FAILED)
        status = SubagentActivitySnapshot.STATUS_CANCELLED
        val stopped = AppStrings.get(R.string.subagent_status_stopped, "已停止")
        errorText = stopped
        if (partial.isNotBlank()) finalOutput = partial.takeUtf16Safe(MAX_OUTPUT_CHARS)
        currentAction = stopped
    }

    fun partialOutput(): String = synchronized(lock) {
        if (finalOutput.isNotBlank()) return finalOutput
        roundTexts.values
            .map { it.toString().trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n\n")
            .takeLastUtf16Safe(MAX_OUTPUT_CHARS)
    }

    fun toolCount(): Int = synchronized(lock) {
        totalToolSteps
    }

    /**
     * 汇总最近的工具执行轨迹，供双阶段编排暂停/撞上限回交时作为规划层断点续接依据。
     */
    fun buildProgressDigest(maxToolEntries: Int = 12): String = synchronized(lock) {
        val toolSteps = steps
            .filter {
                it.kind == SubagentStepSnapshot.KIND_TOOL &&
                    it.toolName != "update_task_list" &&
                    it.toolName != "report_to_planner"
            }
            .takeLast(maxToolEntries.coerceAtLeast(1))
        if (toolSteps.isEmpty()) return ""
        buildString {
            toolSteps.forEach { step ->
                val mark = when (step.status) {
                    SubagentStepSnapshot.STATUS_SUCCESS -> "✅"
                    SubagentStepSnapshot.STATUS_FAILED -> "❌"
                    else -> "⏳"
                }
                val summaryDetail = step.detail
                    .lineSequence()
                    .map(String::trim)
                    .firstOrNull { it.isNotEmpty() }
                    ?.take(80)
                append("- ")
                append(mark)
                append(' ')
                append(step.title.ifBlank { step.toolName })
                if (!summaryDetail.isNullOrBlank() && summaryDetail != step.title) {
                    append("（")
                    append(summaryDetail)
                    append("）")
                }
                appendLine()
            }
        }.trim()
    }

    /**
     * 提取已成功执行的文件修改类步骤线索，辅助填充断点战报的 changedFiles。
     */
    fun modifiedFileHints(maxEntries: Int = 10): List<String> = synchronized(lock) {
        val fileTools = setOf("write_file", "edit_file", "delete_file", "apply_patch")
        val seen = linkedSetOf<String>()
        for (step in steps) {
            if (step.kind != SubagentStepSnapshot.KIND_TOOL ||
                step.status != SubagentStepSnapshot.STATUS_SUCCESS ||
                step.toolName !in fileTools
            ) continue
            val candidate = step.detail
                .lineSequence()
                .map(String::trim)
                .firstOrNull { it.isNotEmpty() }
                ?.take(120)
                ?: step.title.trim().take(120)
            if (candidate.isNotEmpty()) {
                seen += candidate
                if (seen.size >= maxEntries) break
            }
        }
        seen.toList()
    }

    fun snapshot(): SubagentActivitySnapshot = synchronized(lock) {
        val liveOutput = if (finalOutput.isNotBlank()) {
            finalOutput
        } else {
            roundTexts.values.lastOrNull()?.toString()?.trim().orEmpty().takeLastUtf16Safe(MAX_OUTPUT_CHARS)
        }
        val settled = latestTurnUsage
        val pending = pendingStepUsage
        val totalInput = (settled?.inputTokens ?: 0) + (pending?.inputTokens ?: 0) + compactionInputTokens
        val totalCached = (settled?.cachedTokens ?: 0) + (pending?.cachedTokens ?: 0) + compactionCachedTokens
        val totalCacheWrite = (settled?.cacheWriteTokens ?: 0) + (pending?.cacheWriteTokens ?: 0) + compactionCacheWriteTokens
        val totalOutput = (settled?.outputTokens ?: 0) + (pending?.outputTokens ?: 0) + compactionOutputTokens
        val totalReasoning = (settled?.reasoningTokens ?: 0) + (pending?.reasoningTokens ?: 0) + compactionReasoningTokens
        val totalLlmMs = (settled?.llmMs ?: 0L) + (pending?.llmMs ?: 0L) + compactionLlmMs
        val usageSnapshot = if (
            totalInput > 0 || totalCached > 0 || totalCacheWrite > 0 || totalOutput > 0 || totalLlmMs > 0L
        ) {
            SubagentUsageSnapshot(
                inputTokens = totalInput,
                cachedTokens = totalCached,
                cacheWriteTokens = totalCacheWrite,
                outputTokens = totalOutput,
                reasoningTokens = totalReasoning,
                llmMs = totalLlmMs,
            )
        } else null
        val retainedSteps = steps.takeLast(MAX_STEPS)
        SubagentActivitySnapshot(
            subagentId = subagentId,
            subagentType = subagentType,
            description = description,
            prompt = prompt,
            model = model,
            resumed = resumed,
            status = status,
            currentAction = currentAction,
            steps = retainedSteps,
            output = liveOutput,
            error = errorText,
            usage = usageSnapshot,
            totalToolSteps = totalToolSteps,
            omittedSteps = (steps.size - retainedSteps.size).coerceAtLeast(0),
        )
    }

    private fun finishRunningThinkingSteps() {
        for (index in steps.indices) {
            val step = steps[index]
            if (step.kind == SubagentStepSnapshot.KIND_THINKING &&
                step.status == SubagentStepSnapshot.STATUS_RUNNING
            ) {
                steps[index] = step.copy(status = SubagentStepSnapshot.STATUS_SUCCESS)
            }
        }
    }

    private fun finishAllRunningSteps(terminalStatus: String) {
        for (index in steps.indices) {
            val step = steps[index]
            if (step.status == SubagentStepSnapshot.STATUS_RUNNING) {
                steps[index] = step.copy(status = terminalStatus)
            }
        }
    }

    companion object {
        private const val MAX_STEP_DETAIL_CHARS = 2_000
        private const val MAX_OUTPUT_CHARS = 12_000
        private const val MAX_STEPS = 48
    }
}
