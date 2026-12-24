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
import io.github.mangi.eta.agent.orchestrator.AgentOrchestratorToolCatalog
import io.github.mangi.eta.agent.question.AgentUserQuestionToolCatalog
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.runtime.ipc.AgentEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentLoopOrchestratorHooksTest {
    @Test
    fun earlyStopToolEndsLoopWithoutExtraProviderRound() {
        var providerCalls = 0
        val provider = object : AgentProviderClient {
            override val id = "fake"
            override val capabilities = ProviderCapabilities(EndpointKind.CHAT_COMPLETIONS, toolResultImages = false)
            override fun complete(
                request: ProviderRequest,
                runController: AgentRunController,
                onEvent: (ProviderEvent) -> Unit,
            ): ProviderResponse {
                providerCalls += 1
                return ProviderResponse(
                    AgentMessage.assistant(
                        content = "汇报完成",
                        toolCalls = listOf(
                            AgentModelClient.ToolCall(
                                "tc-1",
                                AgentOrchestratorToolCatalog.REPORT_TOOL_NAME,
                                """{"status":"completed","summary":"ok"}""",
                            ),
                        ),
                        stopReason = AssistantStopReason.TOOL_USE,
                        rawStopReason = "tool_calls",
                    ),
                )
            }
        }
        val loop = AgentLoop(
            config = testConfig(),
            messages = mutableListOf(AgentMessage.userText("执行")),
            tools = listOf(AgentToolDefinition(AgentOrchestratorToolCatalog.REPORT_TOOL_NAME, "report", "{}")),
            provider = provider,
            toolExecutor = AgentModelClient.ToolExecutor {
                AgentModelClient.ToolResult("""{"ok":true,"status":"completed"}""", command = """{"status":"completed","summary":"ok"}""")
            },
            runController = AgentRunController(),
            traceFormatter = AgentTraceFormatter(),
            onEvent = {},
            earlyStopToolName = AgentOrchestratorToolCatalog.REPORT_TOOL_NAME,
        )
        val result = loop.run()
        assertEquals(1, providerCalls)
        assertEquals(AgentLoop.StopKind.EARLY_TOOL_STOP, result.stopMeta.stopKind)
        assertEquals("""{"status":"completed","summary":"ok"}""", result.stopMeta.earlyStopToolResult?.command)
    }

    @Test
    fun externalSteeringInterruptsWithoutSealingParentController() {
        val parentController = AgentRunController()
        var providerCalls = 0
        val provider = object : AgentProviderClient {
            override val id = "fake"
            override val capabilities = ProviderCapabilities(EndpointKind.CHAT_COMPLETIONS, toolResultImages = false)
            override fun complete(
                request: ProviderRequest,
                runController: AgentRunController,
                onEvent: (ProviderEvent) -> Unit,
            ): ProviderResponse {
                providerCalls += 1
                parentController.steer("改方案")
                return ProviderResponse(
                    AgentMessage.assistant(content = "阶段输出", stopReason = AssistantStopReason.END_TURN, rawStopReason = "stop"),
                )
            }
        }
        val loop = AgentLoop(
            config = testConfig(),
            messages = mutableListOf(AgentMessage.userText("执行")),
            tools = emptyList(),
            provider = provider,
            toolExecutor = AgentModelClient.ToolExecutor { AgentModelClient.ToolResult("""{"ok":true}""") },
            runController = AgentRunController(),
            traceFormatter = AgentTraceFormatter(),
            onEvent = {},
            externalSteeringPending = { parentController.hasPendingSteering },
        )
        val result = loop.run()
        assertEquals(1, providerCalls)
        assertEquals(AgentLoop.StopKind.STEERING_INTERRUPTED, result.stopMeta.stopKind)
        assertEquals("阶段输出", result.content)
        assertEquals("改方案", parentController.pollSteeringMessage())
    }

    @Test
    fun loopGuardWithoutUserPromptReturnsStopMetaWithoutSyntheticQuestionEvent() {
        val events = mutableListOf<AgentEvent>()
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
                    AgentMessage.assistant(
                        toolCalls = listOf(AgentModelClient.ToolCall("tc-$round", "terminal", """{"command":"bad-$round"}""")),
                        stopReason = AssistantStopReason.TOOL_USE,
                        rawStopReason = "tool_calls",
                    ),
                )
            }
        }
        val loop = AgentLoop(
            config = testConfig(),
            messages = mutableListOf(AgentMessage.userText("修")),
            tools = listOf(AgentToolDefinition("terminal", "terminal", "{}")),
            provider = provider,
            toolExecutor = AgentModelClient.ToolExecutor { AgentModelClient.ToolResult("""{"ok":false,"exit_code":1}""") },
            runController = AgentRunController(),
            traceFormatter = AgentTraceFormatter(),
            onEvent = events::add,
            loopGuard = AgentLoopGuard(AgentLoopGuard.Config(hardConsecutiveFailures = 2, hardRepeatedFailureSignature = 10)),
            emitLoopGuardHardStopToUser = false,
        )
        val result = loop.run()
        assertEquals(AgentLoop.StopKind.LOOP_GUARD, result.stopMeta.stopKind)
        assertEquals(AgentLoopGuard.REASON_CONSECUTIVE_FAILURES, result.stopMeta.guardReasonCode)
        assertFalse(events.any { it is AgentEvent.ToolFinished && it.name == AgentUserQuestionToolCatalog.TOOL_NAME })
        assertTrue(events.any { it is AgentEvent.RunFinished })
    }

    private fun testConfig() = AgentModelClient.ModelConfig(
        baseUrl = "https://example.invalid/v1",
        apiKey = "k",
        model = "m",
        systemPrompt = "",
    )
}
