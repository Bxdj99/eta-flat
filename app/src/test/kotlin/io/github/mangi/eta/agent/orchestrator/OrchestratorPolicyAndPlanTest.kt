package io.github.mangi.eta.agent.orchestrator

import io.github.mangi.eta.agent.model.catalog.AgentToolSchema
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.tasklist.TaskListItemStatus
import io.github.mangi.eta.data.model.ModelReasoningCapabilities
import io.github.mangi.eta.data.model.ReasoningEffort
import io.github.mangi.eta.data.repository.RuntimeConfigRepository
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OrchestratorPolicyAndPlanTest {
    @Test
    fun filterPlannerToolsKeepsOnlyReadOnlyAndHandoff() {
        val allTools = JSONArray()
            .put(tool("read_file"))
            .put(tool("grep_files"))
            .put(tool("write_file"))
            .put(tool("edit_file"))
            .put(tool("terminal"))
            .put(tool("tap"))
            .put(tool("subagent"))
            .put(tool("ask_user_question"))
            .put(tool(AgentOrchestratorToolCatalog.HANDOFF_TOOL_NAME))
            .put(tool(AgentOrchestratorToolCatalog.REPORT_TOOL_NAME))

        val filtered = toolNames(OrchestratorPlannerPolicy.filterPlannerTools(allTools))
        assertTrue("read_file" in filtered)
        assertTrue("grep_files" in filtered)
        assertTrue("subagent" in filtered)
        assertTrue("ask_user_question" in filtered)
        assertTrue(AgentOrchestratorToolCatalog.HANDOFF_TOOL_NAME in filtered)
        assertFalse("write_file" in filtered)
        assertFalse("edit_file" in filtered)
        assertFalse("terminal" in filtered)
        assertFalse("tap" in filtered)
        assertFalse(AgentOrchestratorToolCatalog.REPORT_TOOL_NAME in filtered)
    }

    @Test
    fun validatePlannerToolCallEnforcesReadOnlyAndExploreSubagent() {
        val writeDecision = OrchestratorPlannerPolicy.validatePlannerToolCall(
            AgentModelClient.ToolCall("1", "write_file", """{"path":"/tmp/a"}"""),
        ) { false }
        assertTrue(writeDecision is OrchestratorPlannerPolicy.PlannerToolDecision.Reject)
        assertEquals("PLAN_MODE_READ_ONLY", (writeDecision as OrchestratorPlannerPolicy.PlannerToolDecision.Reject).code)

        val terminalDecision = OrchestratorPlannerPolicy.validatePlannerToolCall(
            AgentModelClient.ToolCall("2", "terminal", """{"command":"ls"}"""),
        ) { false }
        assertTrue(terminalDecision is OrchestratorPlannerPolicy.PlannerToolDecision.Reject)

        val generalSubagentDecision = OrchestratorPlannerPolicy.validatePlannerToolCall(
            AgentModelClient.ToolCall("3", "subagent", """{"subagent_type":"general","prompt":"x","description":"y"}"""),
        ) { false }
        assertTrue(generalSubagentDecision is OrchestratorPlannerPolicy.PlannerToolDecision.Reject)

        val blankSubagentDecision = OrchestratorPlannerPolicy.validatePlannerToolCall(
            AgentModelClient.ToolCall("4", "subagent", """{"prompt":"找文件","description":"探查"}"""),
        ) { false }
        assertTrue(blankSubagentDecision is OrchestratorPlannerPolicy.PlannerToolDecision.Allow)
        val patchedArgs = JSONObject((blankSubagentDecision as OrchestratorPlannerPolicy.PlannerToolDecision.Allow).effectiveCall.argumentsJson)
        assertEquals("explore", patchedArgs.optString("subagent_type"))

        val resumeExplore = OrchestratorPlannerPolicy.validatePlannerToolCall(
            AgentModelClient.ToolCall("5", "subagent", """{"resume":"sub_1","prompt":"继续"}"""),
        ) { it == "sub_1" }
        assertTrue(resumeExplore is OrchestratorPlannerPolicy.PlannerToolDecision.Allow)

        val resumeCoder = OrchestratorPlannerPolicy.validatePlannerToolCall(
            AgentModelClient.ToolCall("6", "subagent", """{"resume":"sub_2","prompt":"继续"}"""),
        ) { false }
        assertTrue(resumeCoder is OrchestratorPlannerPolicy.PlannerToolDecision.Reject)
    }

    @Test
    fun filterExecutorToolsRemovesForbiddenToolsAndKeepsWriteAndReport() {
        val allTools = JSONArray()
            .put(tool("read_file"))
            .put(tool("write_file"))
            .put(tool("terminal"))
            .put(tool("update_task_list"))
            .put(tool("subagent"))
            .put(tool("subagent_profile"))
            .put(tool("ask_user_question"))
            .put(tool(AgentOrchestratorToolCatalog.HANDOFF_TOOL_NAME))
            .put(tool(AgentOrchestratorToolCatalog.REPORT_TOOL_NAME))

        val filtered = toolNames(OrchestratorPlannerPolicy.filterExecutorTools(allTools))
        assertTrue("read_file" in filtered)
        assertTrue("write_file" in filtered)
        assertTrue("terminal" in filtered)
        assertTrue("update_task_list" in filtered)
        assertTrue(AgentOrchestratorToolCatalog.REPORT_TOOL_NAME in filtered)
        assertFalse("subagent" in filtered)
        assertFalse("subagent_profile" in filtered)
        assertFalse("ask_user_question" in filtered)
        assertFalse(AgentOrchestratorToolCatalog.HANDOFF_TOOL_NAME in filtered)
    }

    @Test
    fun planSpecFallbackStepsSnapshotsAndFrozenPrompt() {
        val fallbackSpec = OrchestratorPlanSpec.fromArgumentsJson(
            """{"goal":"修复解析器","plan":"改 Parser.kt 第 42 行","verification":"运行单测"}""",
        )
        assertNotNull(fallbackSpec)
        assertEquals(2, fallbackSpec!!.steps.size)
        val initSnap = fallbackSpec.toInitialTaskListSnapshot(cycleIndex = 1)
        assertEquals("编排 · 修复解析器", initSnap.title)
        assertEquals(TaskListItemStatus.IN_PROGRESS, initSnap.items[0].status)
        assertEquals(TaskListItemStatus.PENDING, initSnap.items[1].status)

        val okSnap = fallbackSpec.toTerminalTaskListSnapshot(
            cycleIndex = 1,
            succeeded = true,
            latestSnapshot = initSnap,
            failureDetail = null,
        )
        assertEquals(TaskListItemStatus.COMPLETED, okSnap.items[0].status)

        val failSnap = fallbackSpec.toTerminalTaskListSnapshot(
            cycleIndex = 2,
            succeeded = false,
            latestSnapshot = initSnap,
            failureDetail = "文件不存在",
        )
        assertEquals(TaskListItemStatus.FAILED, failSnap.items[0].status)
        assertEquals("文件不存在", failSnap.items[0].detail)

        val frozen = fallbackSpec.toFrozenSystemPrompt(cycleIndex = 1, maxCycles = 3)
        assertTrue(frozen.contains("<frozen_execution_plan cycle=\"1/3\">"))
        assertTrue(frozen.contains("改 Parser.kt 第 42 行"))
        assertNull(OrchestratorPlanSpec.fromArgumentsJson("""{"goal":"","plan":"x"}"""))
    }

    @Test
    fun resolveExecutorConfigDownshiftsPrimaryModelOnlyWhenNoSecondaryOrExplicitEffort() {
        val caps = ModelReasoningCapabilities(
            supportedEfforts = listOf(ReasoningEffort.LOW, ReasoningEffort.MEDIUM, ReasoningEffort.HIGH),
            canDisable = true,
        )
        val primary = AgentModelClient.ModelConfig(
            baseUrl = "https://example.invalid/v1",
            apiKey = "k",
            model = "flagship",
            systemPrompt = "",
            reasoningCapabilities = caps,
            reasoningEffort = ReasoningEffort.HIGH,
            thinkingEnabled = true,
            orchestratorEnabled = true,
            subagentTools = true,
        )
        val autoDownshifted = RuntimeConfigRepository.resolveExecutorConfig(
            primaryConfig = primary,
            resolvedBase = primary,
            hasExplicitSecondaryModel = false,
            explicitEffort = null,
        )
        assertEquals(ReasoningEffort.LOW, autoDownshifted.effectiveReasoningEffort)
        assertFalse(autoDownshifted.orchestratorEnabled)
        assertFalse(autoDownshifted.subagentTools)

        val secondaryBase = primary.copy(model = "fast-flash", reasoningEffort = ReasoningEffort.MEDIUM)
        val withSecondary = RuntimeConfigRepository.resolveExecutorConfig(
            primaryConfig = primary,
            resolvedBase = secondaryBase,
            hasExplicitSecondaryModel = true,
            explicitEffort = null,
        )
        assertEquals("fast-flash", withSecondary.model)
        assertEquals(ReasoningEffort.MEDIUM, withSecondary.effectiveReasoningEffort)

        val withExplicit = RuntimeConfigRepository.resolveExecutorConfig(
            primaryConfig = primary,
            resolvedBase = primary,
            hasExplicitSecondaryModel = false,
            explicitEffort = ReasoningEffort.HIGH,
        )
        assertEquals(ReasoningEffort.HIGH, withExplicit.effectiveReasoningEffort)
    }

    private fun tool(name: String): JSONObject = AgentToolSchema.function(
        name = name,
        description = name,
        parameters = JSONObject().put("type", "object").put("properties", JSONObject()),
    )

    private fun toolNames(array: JSONArray): Set<String> = buildSet {
        for (i in 0 until array.length()) {
            val name = array.optJSONObject(i)?.optJSONObject("function")?.optString("name").orEmpty()
            if (name.isNotBlank()) add(name)
        }
    }
}
