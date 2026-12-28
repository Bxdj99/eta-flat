package io.github.mangi.eta.agent.orchestrator

import io.github.mangi.eta.agent.memory.AgentMemoryContext
import io.github.mangi.eta.agent.model.AgentLoop
import io.github.mangi.eta.agent.model.AgentLoopGuard
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.runtime.ipc.AgentEvent
import io.github.mangi.eta.agent.skill.SkillContext
import io.github.mangi.eta.agent.subagent.SubagentActivitySnapshot
import io.github.mangi.eta.agent.tasklist.AgentTaskListToolCatalog
import io.github.mangi.eta.agent.tasklist.TaskListItemStatus
import io.github.mangi.eta.agent.tasklist.TaskListSnapshot
import io.github.mangi.eta.agent.tool.AgentToolCapabilities
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OrchestratorExecutorRunnerTest {
    @Test
    fun completedReportSyncsTaskProgressBarAndSubagentSnapshot() {
        val parentEvents = mutableListOf<AgentEvent>()
        val parentController = AgentRunController()
        val runner = createRunner(
            parentController = parentController,
            parentEvents = parentEvents,
        ) { args ->
            assertTrue(args.extraSystemContext.contains("<frozen_execution_plan cycle=\"1/6\">"))
            val midTask = TaskListSnapshot(
                title = "编排 · 修 Bug",
                items = listOf(
                    io.github.mangi.eta.agent.tasklist.TaskListItemSnapshot("s1", "改代码", TaskListItemStatus.COMPLETED),
                    io.github.mangi.eta.agent.tasklist.TaskListItemSnapshot("s2", "跑测试", TaskListItemStatus.IN_PROGRESS),
                ),
            ).encode()
            args.onEvent(
                AgentEvent.ToolFinished(
                    round = 1,
                    toolCallId = "t-task",
                    name = AgentTaskListToolCatalog.TOOL_NAME,
                    resultSummary = "1/2",
                    imageCount = 0,
                    imageBytes = 0,
                    success = true,
                    command = midTask,
                ),
            )
            val reportArgs = JSONObject()
                .put("status", "completed")
                .put("summary", "已修复并验证通过")
                .put("changed_files", JSONArray().put("Foo.kt"))
                .put("verification_result", "PASS")
                .toString()
            val reportRes = args.toolExecutor.execute(
                AgentModelClient.ToolCall("r1", AgentOrchestratorToolCatalog.REPORT_TOOL_NAME, reportArgs),
            )
            args.onLoopStopMeta(
                AgentLoop.StopMeta(
                    stopKind = AgentLoop.StopKind.EARLY_TOOL_STOP,
                    earlyStopToolResult = reportRes,
                    sensitiveToolCallIds = emptySet(),
                ),
            )
            AgentModelClient.ModelResponse.Text(content = "done")
        }

        val result = runner.execute(1, handoffCall("h1"))
        val payload = JSONObject(result.content)
        assertTrue(payload.getBoolean("ok"))
        assertEquals("completed", payload.getString("status"))
        assertEquals("1/6", payload.getString("cycle"))
        assertFalse(result.sensitive)

        val snap = SubagentActivitySnapshot.decode(result.command)
        assertNotNull(snap)
        assertEquals(OrchestratorExecutorRunner.EXECUTOR_TYPE_LABEL, snap!!.subagentType)
        assertEquals(SubagentActivitySnapshot.STATUS_COMPLETED, snap.status)

        val taskEvents = parentEvents
            .filterIsInstance<AgentEvent.ToolFinished>()
            .filter { it.name == AgentTaskListToolCatalog.TOOL_NAME }
        assertTrue(taskEvents.size >= 3)
        val finalTask = TaskListSnapshot.decode(taskEvents.last().command)
        assertNotNull(finalTask)
        assertTrue(finalTask!!.allCompleted)
        assertTrue(parentEvents.any { it is AgentEvent.SubagentProgress })
    }

    @Test
    fun loopGuardSteeringSensitiveAndCycleLimitPropagateCleanly() {
        assertEquals(6, OrchestratorPlannerPolicy.MAX_ORCHESTRATION_CYCLES)
        assertEquals(18, OrchestratorExecutorRunner.DEFAULT_EXECUTOR_GUARD_CONFIG.softReminderRound)
        assertEquals(28, OrchestratorExecutorRunner.DEFAULT_EXECUTOR_GUARD_CONFIG.hardStopRound)
        val parentEvents = mutableListOf<AgentEvent>()
        val parentController = AgentRunController()
        var mode = "guard"
        val runner = createRunner(
            parentController = parentController,
            parentEvents = parentEvents,
            maxCycles = 3,
        ) { args ->
            when (mode) {
                "guard" -> {
                    args.onEvent(
                        AgentEvent.ToolStarted(
                            round = 1,
                            toolCallId = "tc-w1",
                            name = "write_file",
                            argsPreview = "写入构建脚本",
                            command = "/workspace/build-android.sh",
                        ),
                    )
                    args.onEvent(
                        AgentEvent.ToolFinished(
                            round = 1,
                            toolCallId = "tc-w1",
                            name = "write_file",
                            resultSummary = "已写入 3809 字符",
                            imageCount = 0,
                            imageBytes = 0,
                            success = true,
                            command = "/workspace/build-android.sh",
                        ),
                    )
                    args.onEvent(
                        AgentEvent.ToolFinished(
                            round = 2,
                            toolCallId = "tc-task",
                            name = AgentTaskListToolCatalog.TOOL_NAME,
                            resultSummary = "1/2",
                            imageCount = 0,
                            imageBytes = 0,
                            success = true,
                            command = TaskListSnapshot(
                                title = "编排 · 修 Bug",
                                items = listOf(
                                    io.github.mangi.eta.agent.tasklist.TaskListItemSnapshot("s1", "写构建脚本", TaskListItemStatus.COMPLETED),
                                    io.github.mangi.eta.agent.tasklist.TaskListItemSnapshot("s2", "执行构建", TaskListItemStatus.PENDING),
                                ),
                            ).encode(),
                        ),
                    )
                    args.onLoopStopMeta(
                        AgentLoop.StopMeta(
                            stopKind = AgentLoop.StopKind.LOOP_GUARD,
                            guardReasonCode = AgentLoopGuard.REASON_CONSECUTIVE_FAILURES,
                            sensitiveToolCallIds = setOf("sens-1"),
                        ),
                    )
                    AgentModelClient.ModelResponse.Text(
                        content = "已自动暂停（第 28 轮）：连续失败 3 轮。\n\n请在下方选择下一步，或在「其他」中直接补充准确路径或纠偏说明。",
                    )
                }
                "steer" -> {
                    parentController.steer("先别改，只查原因")
                    assertTrue(args.externalSteeringPending())
                    args.onLoopStopMeta(AgentLoop.StopMeta(stopKind = AgentLoop.StopKind.STEERING_INTERRUPTED))
                    AgentModelClient.ModelResponse.Text(content = "已暂停")
                }
                else -> {
                    args.onLoopStopMeta(AgentLoop.StopMeta(stopKind = AgentLoop.StopKind.COMPLETED))
                    AgentModelClient.ModelResponse.Text(content = "ok")
                }
            }
        }

        val guardRes = runner.execute(1, handoffCall("h1"))
        val guardJson = JSONObject(guardRes.content)
        assertFalse(guardJson.getBoolean("ok"))
        assertEquals("guard_triggered", guardJson.getString("status"))
        assertEquals(AgentLoopGuard.REASON_CONSECUTIVE_FAILURES, guardJson.getString("guard_reason_code"))
        assertTrue(guardRes.sensitive)
        val guardSummary = guardJson.getString("summary")
        assertFalse(guardSummary.contains("请在下方选择下一步"))
        assertTrue(guardSummary.contains("写构建脚本"))
        assertTrue(guardSummary.contains("写入构建脚本"))
        val guardSnap = SubagentActivitySnapshot.decode(guardRes.command)
        assertNotNull(guardSnap)
        assertFalse(guardSnap!!.output.contains("请在下方选择下一步"))

        mode = "steer"
        val steerRes = runner.execute(2, handoffCall("h2"))
        assertEquals("steering_interrupted", JSONObject(steerRes.content).getString("status"))
        assertTrue(parentController.hasPendingSteering)
        assertEquals("先别改，只查原因", parentController.pollSteeringMessage())

        mode = "done"
        assertTrue(JSONObject(runner.execute(3, handoffCall("h3")).content).getBoolean("ok"))

        val limitRes = runner.execute(4, handoffCall("h4"))
        assertFalse(JSONObject(limitRes.content).getBoolean("ok"))
        assertEquals("ORCHESTRATION_CYCLE_LIMIT", JSONObject(limitRes.content).getString("code"))
    }

    private fun createRunner(
        parentController: AgentRunController,
        parentEvents: MutableList<AgentEvent>,
        maxCycles: Int = OrchestratorPlannerPolicy.MAX_ORCHESTRATION_CYCLES,
        completeRunner: (OrchestratorExecutorRunner.ExecutorCompleteArgs) -> AgentModelClient.ModelResponse.Text,
    ): OrchestratorExecutorRunner = OrchestratorExecutorRunner(
        conversationKey = "conv-1",
        parentController = parentController,
        executorConfigProvider = {
            AgentModelClient.ModelConfig(
                baseUrl = "https://example.invalid/v1",
                apiKey = "k",
                model = "fast-model",
                systemPrompt = "",
            )
        },
        capabilitiesProvider = { AgentToolCapabilities(rootAvailable = false) },
        baseToolExecutor = AgentModelClient.ToolExecutor { AgentModelClient.ToolResult("""{"ok":true}""") },
        skillContext = SkillContext.EMPTY,
        memoryContext = AgentMemoryContext.DISABLED,
        executorAdditionalTools = JSONArray(),
        executionContext = null,
        onParentEvent = parentEvents::add,
        maxCycles = maxCycles,
        completeRunner = completeRunner,
    )

    private fun handoffCall(id: String): AgentModelClient.ToolCall = AgentModelClient.ToolCall(
        id = id,
        name = AgentOrchestratorToolCatalog.HANDOFF_TOOL_NAME,
        argumentsJson = JSONObject()
            .put("goal", "修 Bug")
            .put("plan", "修改 Foo.kt 并运行测试")
            .put("steps", JSONArray().put("改代码").put("跑测试"))
            .toString(),
    )
}
