package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.model.format.AgentTraceFormatter
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.AgentProviderClient
import io.github.mangi.eta.agent.model.provider.AssistantStopReason
import io.github.mangi.eta.agent.model.provider.EndpointKind
import io.github.mangi.eta.agent.model.provider.ProviderCapabilities
import io.github.mangi.eta.agent.model.provider.ProviderEvent
import io.github.mangi.eta.agent.model.provider.ProviderRequest
import io.github.mangi.eta.agent.model.provider.ProviderResponse
import io.github.mangi.eta.agent.question.AgentUserQuestionToolCatalog
import io.github.mangi.eta.agent.question.UserQuestionPromptSpec
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.runtime.ipc.AgentEvent
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentLoopGuardTest {
    @Test
    fun softReminderTriggersOnceAtRoundThresholdAndFailureStreak() {
        val guard = AgentLoopGuard(
            AgentLoopGuard.Config(
                softReminderRound = 8,
                hardStopRound = 18,
                softConsecutiveFailures = 2,
                hardConsecutiveFailures = 3,
                hardConsecutiveTimeouts = 2,
                hardRepeatedFailureSignature = 5,
            ),
        )
        assertTrue(guard.onToolBatchCompleted(1, listOf(obs("read_file", "{\"path\":\"a\"}", true))) is AgentLoopGuard.GuardDecision.Continue)
        assertTrue(guard.onToolBatchCompleted(2, listOf(obs("terminal", "{\"cmd\":\"1\"}", false))) is AgentLoopGuard.GuardDecision.Continue)
        val failSoft = guard.onToolBatchCompleted(3, listOf(obs("terminal", "{\"cmd\":\"2\"}", false)))
        assertTrue(failSoft is AgentLoopGuard.GuardDecision.SoftRemind)
        assertEquals(AgentLoopGuard.REASON_SOFT_CONSECUTIVE_FAILURES, (failSoft as AgentLoopGuard.GuardDecision.SoftRemind).reasonCode)

        // 中间成功清零连续失败计数
        assertTrue(guard.onToolBatchCompleted(4, listOf(obs("read_file", "{\"path\":\"b\"}", true))) is AgentLoopGuard.GuardDecision.Continue)

        val roundSoft = guard.onToolBatchCompleted(8, listOf(obs("read_file", "{\"path\":\"c\"}", true)))
        assertTrue(roundSoft is AgentLoopGuard.GuardDecision.SoftRemind)
        assertEquals(AgentLoopGuard.REASON_SOFT_MAX_ROUNDS, (roundSoft as AgentLoopGuard.GuardDecision.SoftRemind).reasonCode)
    }

    @Test
    fun hardStopTriggersForFailuresTimeoutsRepeatedSignatureAndMaxRounds() {
        // 连续失败 3 次
        val failGuard = AgentLoopGuard(AgentLoopGuard.Config(hardRepeatedFailureSignature = 10))
        failGuard.onToolBatchCompleted(1, listOf(obs("terminal", "{\"command\":\"a\"}", false)))
        failGuard.onToolBatchCompleted(2, listOf(obs("terminal", "{\"command\":\"b\"}", false)))
        val failStop = failGuard.onToolBatchCompleted(3, listOf(obs("terminal", "{\"command\":\"c\"}", false))) as AgentLoopGuard.GuardDecision.HardStop
        assertEquals(AgentLoopGuard.REASON_CONSECUTIVE_FAILURES, failStop.reasonCode)
        val decoded = UserQuestionPromptSpec.decode(failStop.questionSpec.encode())
        assertNotNull(decoded)
        assertEquals(3, decoded!!.questions.single().options.size)

        // 连续超时 2 次
        val timeoutGuard = AgentLoopGuard(AgentLoopGuard.Config(hardRepeatedFailureSignature = 10))
        timeoutGuard.onToolBatchCompleted(1, listOf(obs("read_file", "{\"path\":\"a\"}", false, timedOut = true)))
        val timeoutStop = timeoutGuard.onToolBatchCompleted(2, listOf(obs("read_file", "{\"path\":\"b\"}", false, timedOut = true))) as AgentLoopGuard.GuardDecision.HardStop
        assertEquals(AgentLoopGuard.REASON_CONSECUTIVE_TIMEOUTS, timeoutStop.reasonCode)

        // 同一失败签名重复 2 次（忽略 description 差异）
        val repeatGuard = AgentLoopGuard()
        val sig1 = AgentLoopGuard.observeToolOutcome(
            AgentModelClient.ToolCall("1", "terminal", """{"command":"ls /bad","description":"尝试1"}"""),
            AgentModelClient.ToolResult("""{"ok":false,"exit_code":2}"""),
        )
        val sig2 = AgentLoopGuard.observeToolOutcome(
            AgentModelClient.ToolCall("2", "terminal", """{"command":"ls /bad","description":"尝试2"}"""),
            AgentModelClient.ToolResult("""{"ok":false,"exit_code":2}"""),
        )
        repeatGuard.onToolBatchCompleted(1, listOf(sig1))
        val repeatStop = repeatGuard.onToolBatchCompleted(2, listOf(sig2)) as AgentLoopGuard.GuardDecision.HardStop
        assertEquals(AgentLoopGuard.REASON_REPEATED_FAILURE, repeatStop.reasonCode)

        // 达到轮次上限
        val roundGuard = AgentLoopGuard(AgentLoopGuard.Config(hardStopRound = 18))
        val roundStop = roundGuard.onToolBatchCompleted(18, listOf(obs("read_file", "{\"path\":\"ok\"}", true))) as AgentLoopGuard.GuardDecision.HardStop
        assertEquals(AgentLoopGuard.REASON_MAX_ROUNDS, roundStop.reasonCode)

        // 纯 update_task_list 轮次不消耗有效轮次计数
        val taskGuard = AgentLoopGuard(AgentLoopGuard.Config(softReminderRound = 3, hardStopRound = 5))
        assertTrue(taskGuard.onToolBatchCompleted(1, listOf(obs("update_task_list", "{\"v\":1}", true))) is AgentLoopGuard.GuardDecision.Continue)
        assertTrue(taskGuard.onToolBatchCompleted(2, listOf(obs("terminal", "{\"cmd\":\"1\"}", true))) is AgentLoopGuard.GuardDecision.Continue)
        assertTrue(taskGuard.onToolBatchCompleted(3, listOf(obs("update_task_list", "{\"v\":2}", true))) is AgentLoopGuard.GuardDecision.Continue)
        assertTrue(taskGuard.onToolBatchCompleted(4, listOf(obs("terminal", "{\"cmd\":\"2\"}", true))) is AgentLoopGuard.GuardDecision.Continue)
        val softAfterSkip = taskGuard.onToolBatchCompleted(5, listOf(obs("terminal", "{\"cmd\":\"3\"}", true))) as AgentLoopGuard.GuardDecision.SoftRemind
        assertEquals(AgentLoopGuard.REASON_SOFT_MAX_ROUNDS, softAfterSkip.reasonCode)
        assertTrue(taskGuard.onToolBatchCompleted(6, listOf(obs("terminal", "{\"cmd\":\"4\"}", true))) is AgentLoopGuard.GuardDecision.Continue)
        val hardAfterSkip = taskGuard.onToolBatchCompleted(7, listOf(obs("terminal", "{\"cmd\":\"5\"}", true))) as AgentLoopGuard.GuardDecision.HardStop
        assertEquals(AgentLoopGuard.REASON_MAX_ROUNDS, hardAfterSkip.reasonCode)
    }

    @Test
    fun agentLoopHardStopEmitsSyntheticQuestionWithoutForgingToolCallInTranscript() {
        val events = mutableListOf<AgentEvent>()
        val transcript = mutableListOf<AgentMessage>()
        val messages = mutableListOf<AgentMessage>(AgentMessage.userText("修一下"))
        var round = 0
        val provider = object : AgentProviderClient {
            override val id = "fake"
            override val capabilities = ProviderCapabilities(EndpointKind.CHAT_COMPLETIONS, toolResultImages = false)
            override fun complete(
                request: ProviderRequest,
                runController: AgentRunController,
                onEvent: (ProviderEvent) -> Unit,
            ): ProviderResponse {
                round += 1
                return ProviderResponse(
                    assistantMessage = AgentMessage.assistant(
                        toolCalls = listOf(
                            AgentModelClient.ToolCall("tc-$round", "terminal", """{"command":"bad"}"""),
                        ),
                        stopReason = AssistantStopReason.TOOL_USE,
                        rawStopReason = "tool_calls",
                    ),
                )
            }
        }
        val loop = AgentLoop(
            config = AgentModelClient.ModelConfig(
                baseUrl = "https://example.invalid/v1",
                apiKey = "k",
                model = "m",
                systemPrompt = "",
            ),
            messages = messages,
            tools = listOf(AgentToolDefinition("terminal", "t", """{"type":"object"}""")),
            provider = provider,
            toolExecutor = AgentModelClient.ToolExecutor {
                AgentModelClient.ToolResult("""{"ok":false,"exit_code":2,"stderr":"missing"}""")
            },
            runController = AgentRunController(),
            traceFormatter = AgentTraceFormatter(),
            onEvent = events::add,
            transcript = transcript,
            loopGuard = AgentLoopGuard(AgentLoopGuard.Config(hardRepeatedFailureSignature = 2)),
        )
        val result = loop.run()
        assertEquals(2, round)
        assertTrue(result.content.contains("已自动暂停"))
        // transcript 中最后一个 assistant 绝不能伪造 ask_user_question tool_call
        val lastAssistant = transcript.filterIsInstance<AgentMessage.Assistant>().last()
        assertTrue(lastAssistant.toolCalls.isEmpty())
        val syntheticFinish = events.filterIsInstance<AgentEvent.ToolFinished>()
            .firstOrNull { it.name == AgentUserQuestionToolCatalog.TOOL_NAME }
        assertNotNull(syntheticFinish)
        assertNotNull(UserQuestionPromptSpec.decode(syntheticFinish!!.command))
    }

    @Test
    fun readOnlyToolBatchRunsConcurrentlyWithLimitAndPreservesOrder() {
        val active = AtomicInteger(0)
        val maxActive = AtomicInteger(0)
        val messages = mutableListOf<AgentMessage>(AgentMessage.userText("读 5 个文件"))
        var step = 0
        val provider = object : AgentProviderClient {
            override val id = "fake"
            override val capabilities = ProviderCapabilities(EndpointKind.CHAT_COMPLETIONS, toolResultImages = false)
            override fun complete(
                request: ProviderRequest,
                runController: AgentRunController,
                onEvent: (ProviderEvent) -> Unit,
            ): ProviderResponse {
                step += 1
                return if (step == 1) {
                    ProviderResponse(
                        assistantMessage = AgentMessage.assistant(
                            toolCalls = (1..5).map { i ->
                                AgentModelClient.ToolCall("r-$i", "read_file", """{"path":"/w/$i"}""")
                            },
                            stopReason = AssistantStopReason.TOOL_USE,
                            rawStopReason = "tool_calls",
                        ),
                    )
                } else {
                    ProviderResponse(
                        assistantMessage = AgentMessage.assistant(
                            content = "完成",
                            stopReason = AssistantStopReason.END_TURN,
                            rawStopReason = "stop",
                        ),
                    )
                }
            }
        }
        val loop = AgentLoop(
            config = AgentModelClient.ModelConfig(
                baseUrl = "https://example.invalid/v1",
                apiKey = "k",
                model = "m",
                systemPrompt = "",
            ),
            messages = messages,
            tools = listOf(AgentToolDefinition("read_file", "r", """{"type":"object"}""")),
            provider = provider,
            toolExecutor = AgentModelClient.ToolExecutor { call ->
                val cur = active.incrementAndGet()
                maxActive.updateAndGet { prev -> max(prev, cur) }
                try {
                    Thread.sleep(60)
                    AgentModelClient.ToolResult("""{"ok":true,"id":"${call.id}"}""")
                } finally {
                    active.decrementAndGet()
                }
            },
            runController = AgentRunController(),
            traceFormatter = AgentTraceFormatter(),
            onEvent = {},
        )
        loop.run()
        assertTrue("并发度应大于 1，实际=${maxActive.get()}", maxActive.get() > 1)
        assertTrue(
            "并发度不得超过 ${AgentLoop.READ_ONLY_CONCURRENCY_LIMIT}，实际=${maxActive.get()}",
            maxActive.get() <= AgentLoop.READ_ONLY_CONCURRENCY_LIMIT,
        )
        val resultIds = messages.filterIsInstance<AgentMessage.ToolResult>().map { it.toolCallId }
        assertEquals(listOf("r-1", "r-2", "r-3", "r-4", "r-5"), resultIds)
    }

    private fun obs(
        toolName: String,
        args: String,
        ok: Boolean,
        timedOut: Boolean = false,
    ) = AgentLoopGuard.ToolObservation(
        toolName = toolName,
        argsSignature = AgentLoopGuard.normalizeArgsSignature(args),
        ok = ok,
        timedOut = timedOut,
        errorCode = if (timedOut) "FILE_TIMEOUT" else if (!ok) "ERR" else null,
    )
}
