package io.github.mangi.eta.agent.orchestrator

import io.github.mangi.eta.agent.tasklist.TaskListItemSnapshot
import io.github.mangi.eta.agent.tasklist.TaskListItemStatus
import io.github.mangi.eta.agent.tasklist.TaskListSnapshot
import org.json.JSONArray
import org.json.JSONObject

/**
 * 规划层冻结并下发给执行层的结构化计划契约。
 */
internal data class OrchestratorPlanSpec(
    val goal: String,
    val plan: String,
    val steps: List<String>,
    val verification: String? = null,
    val replanConditions: List<String> = emptyList(),
) {
    fun toInitialTaskListSnapshot(cycleIndex: Int): TaskListSnapshot = TaskListSnapshot(
        version = TaskListSnapshot.VERSION,
        title = taskBarTitle(cycleIndex),
        items = steps.mapIndexed { index, stepTitle ->
            TaskListItemSnapshot(
                id = "step_${index + 1}",
                title = stepTitle,
                status = if (index == 0) TaskListItemStatus.IN_PROGRESS else TaskListItemStatus.PENDING,
            )
        },
    )

    fun toTerminalTaskListSnapshot(
        cycleIndex: Int,
        succeeded: Boolean,
        latestSnapshot: TaskListSnapshot?,
        failureDetail: String?,
    ): TaskListSnapshot {
        val base = latestSnapshot?.takeIf { it.items.isNotEmpty() } ?: toInitialTaskListSnapshot(cycleIndex)
        val trimmedDetail = failureDetail?.trim()?.take(MAX_DETAIL_CHARS)?.takeIf { it.isNotEmpty() }
        val updatedItems = if (succeeded) {
            base.items.map { item ->
                if (item.status == TaskListItemStatus.IN_PROGRESS) {
                    item.copy(status = TaskListItemStatus.COMPLETED)
                } else {
                    item
                }
            }
        } else {
            val activeIndex = base.items.indexOfFirst { it.status == TaskListItemStatus.IN_PROGRESS }
                .takeIf { it >= 0 }
                ?: base.items.indexOfFirst { it.status == TaskListItemStatus.PENDING }
            base.items.mapIndexed { index, item ->
                when {
                    index == activeIndex -> item.copy(
                        status = TaskListItemStatus.FAILED,
                        detail = trimmedDetail ?: item.detail,
                    )
                    item.status == TaskListItemStatus.IN_PROGRESS -> item.copy(
                        status = TaskListItemStatus.FAILED,
                        detail = trimmedDetail ?: item.detail,
                    )
                    else -> item
                }
            }
        }
        return base.copy(
            title = base.title?.takeIf { it.isNotBlank() } ?: taskBarTitle(cycleIndex),
            items = updatedItems,
        )
    }

    /**
     * 拼装进入 Executor 系统提示词头部（`0 until systemCount`）的冻结计划，
     * 使其天然免疫长任务自动历史压缩折叠。
     */
    fun toFrozenSystemPrompt(cycleIndex: Int, maxCycles: Int): String = buildString {
        appendLine("<frozen_execution_plan cycle=\"$cycleIndex/$maxCycles\">")
        appendLine("核心目标：$goal")
        appendLine()
        appendLine("有序步骤：")
        steps.forEachIndexed { index, step ->
            appendLine("${index + 1}. $step")
        }
        appendLine()
        appendLine("冻结方案：")
        appendLine(plan)
        verification?.takeIf { it.isNotBlank() }?.let {
            appendLine()
            appendLine("验收标准：$it")
        }
        if (replanConditions.isNotEmpty()) {
            appendLine()
            appendLine("回交规划层条件：")
            replanConditions.forEach { condition ->
                appendLine("- $condition")
            }
        }
        appendLine()
        appendLine("执行铁律：")
        appendLine("- 严格按上述冻结方案执行，不要自行改设计或发散扩展范围。")
        appendLine("- 推进关键步骤时调用 update_task_list 更新真实进度。")
        appendLine("- 完成并验收后，立即调用 ${AgentOrchestratorToolCatalog.REPORT_TOOL_NAME}(status=\"completed\", ...) 交回规划层。")
        appendLine("- 若发现前提不成立、文件缺失、出现需要决策的分歧或触及回交条件，立即调用 ${AgentOrchestratorToolCatalog.REPORT_TOOL_NAME}(status=\"needs_decision\" 或 \"blocked\", ...) 交回规划层，不要盲试。")
        appendLine("</frozen_execution_plan>")
    }.trim()

    fun toInspectorPromptSummary(): String = buildString {
        appendLine("目标：$goal")
        appendLine()
        appendLine("步骤：")
        steps.forEachIndexed { index, step ->
            appendLine("${index + 1}. $step")
        }
        appendLine()
        appendLine("方案：")
        appendLine(plan)
        verification?.takeIf { it.isNotBlank() }?.let {
            appendLine()
            appendLine("验收：$it")
        }
        if (replanConditions.isNotEmpty()) {
            appendLine()
            appendLine("回交条件：")
            replanConditions.forEach { appendLine("- $it") }
        }
    }.trim()

    private fun taskBarTitle(cycleIndex: Int): String {
        val prefix = if (cycleIndex <= 1) "编排" else "编排 #$cycleIndex"
        return "$prefix · $goal".take(MAX_TITLE_CHARS)
    }

    companion object {
        private const val MAX_STEPS = 12
        private const val MAX_GOAL_CHARS = 120
        private const val MAX_TITLE_CHARS = 64
        private const val MAX_DETAIL_CHARS = 120

        fun fromArgumentsJson(argumentsJson: String): OrchestratorPlanSpec? {
            val obj = runCatching { JSONObject(argumentsJson) }.getOrNull() ?: return null
            val goal = obj.optString("goal").trim().take(MAX_GOAL_CHARS)
            val plan = obj.optString("plan").trim()
            if (goal.isEmpty() || plan.isEmpty()) return null
            val verification = obj.optString("verification").trim().takeIf { it.isNotEmpty() }
            val rawSteps = obj.optJSONArray("steps").toCleanStringList().take(MAX_STEPS)
            val steps = if (rawSteps.isNotEmpty()) {
                rawSteps
            } else {
                buildList {
                    add(goal)
                    add(verification?.let { "验收：$it" } ?: "核对执行结果并汇报")
                }
            }
            val replanConditions = obj.optJSONArray("replan_conditions").toCleanStringList().take(8)
            return OrchestratorPlanSpec(
                goal = goal,
                plan = plan,
                steps = steps,
                verification = verification,
                replanConditions = replanConditions,
            )
        }

        internal fun JSONArray?.toCleanStringList(): List<String> {
            if (this == null) return emptyList()
            return (0 until length())
                .mapNotNull { optString(it)?.trim()?.takeIf(String::isNotEmpty) }
        }
    }
}

/**
 * 执行层回交给规划层的结构化战报。
 */
internal data class OrchestratorExecutorReport(
    val status: Status,
    val summary: String,
    val changedFiles: List<String> = emptyList(),
    val verificationResult: String? = null,
    val blocker: String? = null,
    val toolCalls: Int = 0,
    val guardReasonCode: String? = null,
    val model: String = "",
) {
    enum class Status(val wireValue: String) {
        COMPLETED("completed"),
        NEEDS_DECISION("needs_decision"),
        BLOCKED("blocked"),
        GUARD_TRIGGERED("guard_triggered"),
        STEERING_INTERRUPTED("steering_interrupted"),
        FAILED("failed"),
        CANCELLED("cancelled"),
        ;

        val isOk: Boolean get() = this == COMPLETED

        companion object {
            fun fromReportWire(raw: String?): Status = when (raw?.trim()?.lowercase()) {
                "completed", "done", "success" -> COMPLETED
                "needs_decision", "decision", "replan" -> NEEDS_DECISION
                "blocked", "stuck" -> BLOCKED
                else -> COMPLETED
            }
        }
    }

    fun toPlannerToolResultJson(cycleIndex: Int, maxCycles: Int): JSONObject {
        val nextAction = when (status) {
            Status.COMPLETED -> "核对结果与验收信息是否满足用户需求；若已满足，直接用清晰人话向用户总结交付。仅当仍有遗漏或明确待办时才发起下一次交接。"
            Status.STEERING_INTERRUPTED -> "用户在执行过程中发来了补充指令。下一轮你将收到最新用户补充指令，请结合当前进度重新规划并决定是否继续交接或直接回应。"
            Status.NEEDS_DECISION,
            Status.BLOCKED,
            Status.GUARD_TRIGGERED,
            Status.FAILED,
            -> if (cycleIndex >= maxCycles) {
                "已达本轮最大编排次数（$cycleIndex/$maxCycles）。不要继续派发执行，请基于已有发现直接总结现状，或调用 ask_user_question 请用户拍板。"
            } else {
                "执行层已回交（第 $cycleIndex/$maxCycles 次）。请基于真实报错/卡点重新评估：若可修正剩余方案则再调 handoff_to_executor；若前提缺失或需用户选择则调 ask_user_question 或直接汇报。"
            }
            Status.CANCELLED -> "执行已被取消，请停止并简洁说明当前状态。"
        }
        return JSONObject()
            .put("ok", status.isOk)
            .put("status", status.wireValue)
            .put("cycle", "$cycleIndex/$maxCycles")
            .put("tool_calls", toolCalls)
            .put("summary", summary)
            .apply {
                if (model.isNotBlank()) put("executor_model", model)
                if (changedFiles.isNotEmpty()) put("changed_files", JSONArray(changedFiles))
                verificationResult?.takeIf { it.isNotBlank() }?.let { put("verification_result", it) }
                blocker?.takeIf { it.isNotBlank() }?.let { put("blocker", it) }
                guardReasonCode?.takeIf { it.isNotBlank() }?.let { put("guard_reason_code", it) }
                put("planner_next_action", nextAction)
            }
    }

    companion object {
        fun parseReportToolArguments(argumentsJson: String): OrchestratorExecutorReport? {
            val obj = runCatching { JSONObject(argumentsJson) }.getOrNull() ?: return null
            val status = Status.fromReportWire(obj.optString("status"))
            val summary = obj.optString("summary").trim()
                .ifBlank { obj.optString("blocker").trim() }
            if (summary.isEmpty()) return null
            val changedFiles = with(OrchestratorPlanSpec) { obj.optJSONArray("changed_files").toCleanStringList() }
            val verificationResult = obj.optString("verification_result").trim().takeIf { it.isNotEmpty() }
            val blocker = obj.optString("blocker").trim().takeIf { it.isNotEmpty() }
            return OrchestratorExecutorReport(
                status = status,
                summary = summary,
                changedFiles = changedFiles,
                verificationResult = verificationResult,
                blocker = blocker,
            )
        }
    }
}
