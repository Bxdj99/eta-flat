package io.github.mangi.eta.agent.orchestrator

import io.github.mangi.eta.agent.device.AgentDeviceProfile
import io.github.mangi.eta.agent.memory.AgentMemoryContext
import io.github.mangi.eta.agent.model.AgentLoop
import io.github.mangi.eta.agent.model.AgentLoopGuard
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.AgentModelExecutionException
import io.github.mangi.eta.agent.runtime.AgentRunCancelledException
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.runtime.ipc.AgentEvent
import io.github.mangi.eta.agent.skill.SkillContext
import io.github.mangi.eta.agent.subagent.SubagentStepTracker
import io.github.mangi.eta.agent.tasklist.AgentTaskListToolCatalog
import io.github.mangi.eta.agent.tasklist.TaskListItemStatus
import io.github.mangi.eta.agent.tasklist.TaskListSnapshot
import io.github.mangi.eta.agent.terminal.TerminalExecutionContext
import io.github.mangi.eta.agent.tool.AgentToolCapabilities
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONArray
import org.json.JSONObject

/**
 * 双阶段编排器的执行层（Executor）运行器。
 *
 * 在独立空历史上下文中按冻结计划高速执行，并通过：
 * 1. `SubagentProgress` 复用现有实时活动卡片与详情抽屉；
 * 2. 合成 `update_task_list` 事件实时驱动底部 `LiveTaskProgressBar`；
 * 3. `earlyStopToolName = report_to_planner`、`externalSteeringPending` 与 `emitLoopGuardHardStopToUser = false`
 *    实现异常、插话或验收完成时精准交回 Planner 复审。
 */
internal class OrchestratorExecutorRunner(
    private val conversationKey: String,
    private val parentController: AgentRunController,
    private val executorConfigProvider: () -> AgentModelClient.ModelConfig,
    private val capabilitiesProvider: () -> AgentToolCapabilities,
    private val baseToolExecutor: AgentModelClient.ToolExecutor,
    private val skillContext: SkillContext,
    private val memoryContext: AgentMemoryContext,
    private val executorAdditionalTools: JSONArray,
    private val executionContext: TerminalExecutionContext?,
    private val baseExtraSystemContext: String = "",
    private val deviceProfile: AgentDeviceProfile? = null,
    private val onParentEvent: (AgentEvent) -> Unit,
    private val maxCycles: Int = OrchestratorPlannerPolicy.MAX_ORCHESTRATION_CYCLES,
    private val executorGuardConfig: AgentLoopGuard.Config = DEFAULT_EXECUTOR_GUARD_CONFIG,
    private val nanoTime: () -> Long = System::nanoTime,
    private val completeRunner: (ExecutorCompleteArgs) -> AgentModelClient.ModelResponse.Text =
        ::defaultCompleteRunner,
) {
    internal data class ExecutorCompleteArgs(
        val config: AgentModelClient.ModelConfig,
        val prompt: String,
        val toolExecutor: AgentModelClient.ToolExecutor,
        val runController: AgentRunController,
        val skillContext: SkillContext,
        val memoryContext: AgentMemoryContext,
        val additionalTools: JSONArray,
        val executionContext: TerminalExecutionContext?,
        val capabilitiesProvider: () -> AgentToolCapabilities,
        val sessionId: String,
        val operationId: String,
        val extraSystemContext: String,
        val deviceProfile: AgentDeviceProfile?,
        val toolFilter: (JSONArray) -> JSONArray,
        val loopGuardConfig: AgentLoopGuard.Config,
        val emitLoopGuardHardStopToUser: Boolean,
        val externalSteeringPending: () -> Boolean,
        val earlyStopToolName: String,
        val onLoopStopMeta: (AgentLoop.StopMeta) -> Unit,
        val onEvent: (AgentEvent) -> Unit,
    )

    private val cycleCounter = AtomicInteger(0)

    fun execute(
        parentRound: Int,
        toolCall: AgentModelClient.ToolCall,
    ): AgentModelClient.ToolResult {
        parentController.throwIfCancelled()
        val spec = OrchestratorPlanSpec.fromArgumentsJson(toolCall.argumentsJson)
            ?: return errorResult(
                code = "INVALID_ARGUMENTS",
                message = "handoff_to_executor 需要提供非空的 goal、plan（以及建议 2–8 条 steps）。",
            )
        val cycleIndex = cycleCounter.incrementAndGet()
        if (cycleIndex > maxCycles) {
            return errorResult(
                code = "ORCHESTRATION_CYCLE_LIMIT",
                message = "已达本轮最大编排次数（$maxCycles 次），不再派发新执行。请直接汇总已有发现或调用 ask_user_question 请用户拍板。",
            )
        }

        val executorConfig = runCatching { executorConfigProvider() }.getOrElse { throwable ->
            return errorResult(
                code = "EXECUTOR_CONFIG_ERROR",
                message = throwable.message ?: "无法加载执行层模型配置",
            )
        }
        val executorId = "exec_$cycleIndex"
        val modelLabel = executorConfig.modelDisplayName.ifBlank { executorConfig.model }
        val tracker = SubagentStepTracker(
            subagentId = executorId,
            subagentType = EXECUTOR_TYPE_LABEL,
            description = spec.goal,
            prompt = spec.toInspectorPromptSummary(),
            model = modelLabel,
            resumed = false,
        )

        var lastEmitNanos = 0L
        var lastEmittedJson: String? = null
        fun publishSnapshot(force: Boolean): String {
            val now = nanoTime()
            if (!force && lastEmittedJson != null && now - lastEmitNanos < PROGRESS_THROTTLE_NANOS) {
                return lastEmittedJson.orEmpty()
            }
            val encoded = tracker.snapshot().encodeForWire()
            if (!force && encoded == lastEmittedJson) {
                return encoded
            }
            lastEmitNanos = now
            lastEmittedJson = encoded
            onParentEvent(
                AgentEvent.SubagentProgress(
                    round = parentRound,
                    toolCallId = toolCall.id,
                    subagentId = executorId,
                    subagentType = EXECUTOR_TYPE_LABEL,
                    snapshotJson = encoded,
                ),
            )
            return encoded
        }

        val taskSeq = AtomicInteger(0)
        val latestTaskSnapshot = AtomicReference<TaskListSnapshot?>(null)
        fun emitTaskListSnapshot(snapshot: TaskListSnapshot, tag: String) {
            latestTaskSnapshot.set(snapshot)
            val synthId = "orch-task-${toolCall.id}-$tag"
            val encoded = snapshot.encode()
            onParentEvent(
                AgentEvent.ToolStarted(
                    round = parentRound,
                    toolCallId = synthId,
                    name = AgentTaskListToolCatalog.TOOL_NAME,
                    argsPreview = snapshot.title ?: spec.goal,
                    command = encoded,
                ),
            )
            onParentEvent(
                AgentEvent.ToolFinished(
                    round = parentRound,
                    toolCallId = synthId,
                    name = AgentTaskListToolCatalog.TOOL_NAME,
                    resultSummary = "${snapshot.completedCount}/${snapshot.totalCount}",
                    imageCount = 0,
                    imageBytes = 0,
                    success = snapshot.failedCount == 0,
                    command = encoded,
                ),
            )
        }

        publishSnapshot(force = true)
        emitTaskListSnapshot(spec.toInitialTaskListSnapshot(cycleIndex), "init")

        val childController = AgentRunController()
        val controllerBinding = parentController.register(childController::cancel)
        var stopMeta: AgentLoop.StopMeta? = null

        val executorToolExecutor = AgentModelClient.ToolExecutor { subCall ->
            parentController.throwIfCancelled()
            childController.throwIfCancelled()
            when (subCall.name) {
                AgentOrchestratorToolCatalog.REPORT_TOOL_NAME -> {
                    val report = OrchestratorExecutorReport.parseReportToolArguments(subCall.argumentsJson)
                        ?: return@ToolExecutor errorResult(
                            code = "INVALID_ARGUMENTS",
                            message = "report_to_planner 需要提供有效的 status 与非空 summary。",
                        )
                    AgentModelClient.ToolResult(
                        content = JSONObject()
                            .put("ok", true)
                            .put("status", report.status.wireValue)
                            .toString(),
                        command = subCall.argumentsJson,
                    )
                }
                AgentOrchestratorToolCatalog.HANDOFF_TOOL_NAME,
                "ask_user_question",
                "subagent",
                "subagent_profile",
                -> errorResult(
                    code = "EXECUTOR_TOOL_FORBIDDEN",
                    message = "执行层禁止直接调用 ${subCall.name}；如需重新规划或询问用户，请调用 ${AgentOrchestratorToolCatalog.REPORT_TOOL_NAME} 交回规划层。",
                )
                else -> baseToolExecutor.execute(subCall)
            }
        }

        val combinedExtraSystem = listOf(
            baseExtraSystemContext.trim(),
            spec.toFrozenSystemPrompt(cycleIndex, maxCycles),
        ).filter { it.isNotBlank() }.joinToString("\n\n")

        val promptText = "请严格按照系统提示中的 <frozen_execution_plan> 执行任务「${spec.goal}」。" +
            "推进关键阶段时调用 update_task_list 同步步骤进度，完成验收或遇到卡点/回交条件时立即调用 " +
            "${AgentOrchestratorToolCatalog.REPORT_TOOL_NAME} 交回规划层。"

        return try {
            val response = completeRunner(
                ExecutorCompleteArgs(
                    config = executorConfig,
                    prompt = promptText,
                    toolExecutor = executorToolExecutor,
                    runController = childController,
                    skillContext = skillContext,
                    memoryContext = memoryContext,
                    additionalTools = executorAdditionalTools,
                    executionContext = executionContext,
                    capabilitiesProvider = capabilitiesProvider,
                    sessionId = "$conversationKey-$executorId",
                    operationId = "${toolCall.id}-$executorId",
                    extraSystemContext = combinedExtraSystem,
                    deviceProfile = deviceProfile,
                    toolFilter = OrchestratorPlannerPolicy::filterExecutorTools,
                    loopGuardConfig = executorGuardConfig,
                    emitLoopGuardHardStopToUser = false,
                    externalSteeringPending = { parentController.hasPendingSteering },
                    earlyStopToolName = AgentOrchestratorToolCatalog.REPORT_TOOL_NAME,
                    onLoopStopMeta = { meta -> stopMeta = meta },
                    onEvent = { childEvent ->
                        val force = tracker.onChildEvent(childEvent)
                        publishSnapshot(force = force)
                        if (childEvent is AgentEvent.ToolFinished &&
                            childEvent.name == AgentTaskListToolCatalog.TOOL_NAME &&
                            !childEvent.command.isNullOrBlank()
                        ) {
                            TaskListSnapshot.decode(childEvent.command)?.let { snap ->
                                emitTaskListSnapshot(snap, "u${taskSeq.incrementAndGet()}")
                            }
                        }
                    },
                ),
            )
            val meta = stopMeta
            val toolCallsCount = tracker.toolCount()
            val report = when (meta?.stopKind) {
                AgentLoop.StopKind.EARLY_TOOL_STOP -> {
                    val rawArgs = meta.earlyStopToolResult?.command.orEmpty()
                    OrchestratorExecutorReport.parseReportToolArguments(rawArgs)?.copy(
                        toolCalls = toolCallsCount,
                        model = modelLabel,
                    ) ?: OrchestratorExecutorReport(
                        status = OrchestratorExecutorReport.Status.COMPLETED,
                        summary = response.content.ifBlank { "执行层已交回控制权。" },
                        toolCalls = toolCallsCount,
                        model = modelLabel,
                    )
                }
                AgentLoop.StopKind.STEERING_INTERRUPTED -> {
                    val headline = response.content
                        .ifBlank { "检测到用户中途补充指令，执行层已暂停并交回规划层。" }
                    val checkpointSummary = buildCheckpointSummary(
                        headline = headline,
                        latestSnapshot = latestTaskSnapshot.get(),
                        tracker = tracker,
                    )
                    OrchestratorExecutorReport(
                        status = OrchestratorExecutorReport.Status.STEERING_INTERRUPTED,
                        summary = checkpointSummary,
                        changedFiles = tracker.modifiedFileHints(),
                        toolCalls = toolCallsCount,
                        model = modelLabel,
                    )
                }
                AgentLoop.StopKind.LOOP_GUARD -> {
                    val headline = response.content
                        .replace(
                            "请在下方选择下一步，或在「其他」中直接补充准确路径或纠偏说明。",
                            "已自动交回规划层，请基于下方断点进度仅派发未完成部分或直接汇总交付。",
                        )
                        .ifBlank { "执行层触发循环守卫，已交回规划层复审。" }
                    val checkpointSummary = buildCheckpointSummary(
                        headline = headline,
                        latestSnapshot = latestTaskSnapshot.get(),
                        tracker = tracker,
                    )
                    OrchestratorExecutorReport(
                        status = OrchestratorExecutorReport.Status.GUARD_TRIGGERED,
                        summary = checkpointSummary,
                        changedFiles = tracker.modifiedFileHints(),
                        blocker = headline.take(400).takeIf { it.isNotBlank() },
                        toolCalls = toolCallsCount,
                        guardReasonCode = meta.guardReasonCode,
                        model = modelLabel,
                    )
                }
                else -> OrchestratorExecutorReport(
                    status = OrchestratorExecutorReport.Status.COMPLETED,
                    summary = response.content.ifBlank { "执行已完成。" },
                    toolCalls = toolCallsCount,
                    model = modelLabel,
                )
            }

            if (report.status.isOk) {
                tracker.markCompleted(report.summary)
                emitTaskListSnapshot(
                    spec.toTerminalTaskListSnapshot(cycleIndex, succeeded = true, latestTaskSnapshot.get(), null),
                    "done",
                )
            } else {
                tracker.markFailed(report.blocker ?: report.summary, report.summary)
                emitTaskListSnapshot(
                    spec.toTerminalTaskListSnapshot(
                        cycleIndex = cycleIndex,
                        succeeded = false,
                        latestSnapshot = latestTaskSnapshot.get(),
                        failureDetail = report.blocker ?: report.summary,
                    ),
                    "done",
                )
            }
            val terminalSnapshot = publishSnapshot(force = true)
            val isSensitive = meta?.sensitiveToolCallIds?.isNotEmpty() == true
            AgentModelClient.ToolResult(
                content = report.toPlannerToolResultJson(cycleIndex, maxCycles).toString(),
                sensitive = isSensitive,
                command = terminalSnapshot,
            )
        } catch (throwable: Throwable) {
            val cancelled = parentController.isCancelled ||
                childController.isCancelled ||
                throwable is AgentRunCancelledException
            val partial = tracker.partialOutput()
            val errorMsg = if (cancelled) "已停止" else (throwable.message ?: throwable.javaClass.simpleName)
            val sensitive = (throwable as? AgentModelExecutionException)?.let { false } ?: false
            if (cancelled) {
                tracker.markCancelled(partial)
            } else {
                tracker.markFailed(errorMsg, partial)
            }
            emitTaskListSnapshot(
                spec.toTerminalTaskListSnapshot(cycleIndex, succeeded = false, latestTaskSnapshot.get(), errorMsg),
                "done",
            )
            val terminalSnapshot = publishSnapshot(force = true)
            if (parentController.isCancelled) {
                throw AgentRunCancelledException()
            }
            val report = OrchestratorExecutorReport(
                status = if (cancelled) {
                    OrchestratorExecutorReport.Status.CANCELLED
                } else {
                    OrchestratorExecutorReport.Status.FAILED
                },
                summary = if (partial.isNotBlank()) "$errorMsg\n已产出：$partial" else errorMsg,
                blocker = errorMsg,
                toolCalls = tracker.toolCount(),
                model = modelLabel,
            )
            AgentModelClient.ToolResult(
                content = report.toPlannerToolResultJson(cycleIndex, maxCycles).toString(),
                sensitive = sensitive,
                command = terminalSnapshot,
            )
        } finally {
            controllerBinding.close()
        }
    }

    private fun buildCheckpointSummary(
        headline: String,
        latestSnapshot: TaskListSnapshot?,
        tracker: SubagentStepTracker,
    ): String = buildString {
        appendLine(headline.trim())
        if (latestSnapshot != null && latestSnapshot.items.isNotEmpty()) {
            appendLine()
            appendLine("【任务清单断点】")
            latestSnapshot.items.forEach { item ->
                val stateLabel = when (item.status) {
                    TaskListItemStatus.COMPLETED -> "已完成"
                    TaskListItemStatus.IN_PROGRESS -> "进行中"
                    TaskListItemStatus.FAILED -> "已暂停"
                    TaskListItemStatus.PENDING -> "待办"
                }
                append("- [")
                append(stateLabel)
                append("] ")
                append(item.title)
                val detail = item.detail?.trim()
                if (!detail.isNullOrBlank()) {
                    append("：")
                    append(detail.take(120))
                }
                appendLine()
            }
        }
        val digest = tracker.buildProgressDigest()
        if (digest.isNotBlank()) {
            appendLine()
            appendLine("【最近执行轨迹】")
            appendLine(digest)
        }
    }.trim()

    private fun errorResult(code: String, message: String): AgentModelClient.ToolResult =
        AgentModelClient.ToolResult(
            content = JSONObject()
                .put("ok", false)
                .put("code", code)
                .put("message", message)
                .toString(),
        )

    companion object {
        const val EXECUTOR_TYPE_LABEL = "executor"
        private const val PROGRESS_THROTTLE_NANOS = 200_000_000L

        val DEFAULT_EXECUTOR_GUARD_CONFIG = AgentLoopGuard.Config(
            softReminderRound = 18,
            hardStopRound = 28,
            softConsecutiveFailures = 2,
            hardConsecutiveFailures = 3,
            hardConsecutiveTimeouts = 2,
            hardRepeatedFailureSignature = 2,
        )

        private fun defaultCompleteRunner(args: ExecutorCompleteArgs): AgentModelClient.ModelResponse.Text =
            AgentModelClient.complete(
                config = args.config,
                prompt = args.prompt,
                toolExecutor = args.toolExecutor,
                history = emptyList(),
                runController = args.runController,
                skillContext = args.skillContext,
                memoryContext = args.memoryContext,
                additionalTools = args.additionalTools,
                executionContext = args.executionContext,
                capabilitiesProvider = args.capabilitiesProvider,
                sessionId = args.sessionId,
                operationId = args.operationId,
                extraSystemContext = args.extraSystemContext,
                deviceProfile = args.deviceProfile,
                toolFilter = args.toolFilter,
                onEvent = args.onEvent,
                loopGuardConfig = args.loopGuardConfig,
                emitLoopGuardHardStopToUser = args.emitLoopGuardHardStopToUser,
                externalSteeringPending = args.externalSteeringPending,
                earlyStopToolName = args.earlyStopToolName,
                onLoopStopMeta = args.onLoopStopMeta,
            )
    }
}
