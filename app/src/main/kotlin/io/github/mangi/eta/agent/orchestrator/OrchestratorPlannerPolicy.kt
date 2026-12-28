package io.github.mangi.eta.agent.orchestrator

import io.github.mangi.eta.agent.model.AgentToolProfile
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.question.AgentUserQuestionToolCatalog
import io.github.mangi.eta.agent.subagent.AgentSubagentToolCatalog
import org.json.JSONArray
import org.json.JSONObject

/**
 * 双阶段编排器的工具投影与只读锁策略。
 *
 * - Planner 阶段物理锁定只读工具 + [AgentOrchestratorToolCatalog.HANDOFF_TOOL_NAME]（子代理仅允许 `explore`）；
 * - Executor 阶段移除 `handoff_to_executor`、`ask_user_question`、`subagent`、`subagent_profile`，避免套娃与越权打断用户。
 */
internal object OrchestratorPlannerPolicy {
    const val MAX_ORCHESTRATION_CYCLES = 6

    private val EXECUTOR_FORBIDDEN_TOOLS: Set<String> = setOf(
        AgentOrchestratorToolCatalog.HANDOFF_TOOL_NAME,
        AgentUserQuestionToolCatalog.TOOL_NAME,
        AgentSubagentToolCatalog.TOOL_NAME,
        AgentSubagentToolCatalog.PROFILE_TOOL_NAME,
    )

    sealed interface PlannerToolDecision {
        data class Allow(val effectiveCall: AgentModelClient.ToolCall) : PlannerToolDecision
        data class Reject(val code: String, val message: String) : PlannerToolDecision
    }

    fun buildPlannerSystemGuidance(maxCycles: Int = MAX_ORCHESTRATION_CYCLES): String = buildString {
        appendLine("<orchestrator_planner_mode>")
        appendLine("当前会话已开启「双阶段编排」：你担任规划层（Planner），负责只读摸底、方案决策、结果复审与最终汇报。")
        appendLine("- 只读物理锁：当前阶段仅开放只读工具（查文件、搜代码、查状态、只读 explore 子代理）与 ${AgentOrchestratorToolCatalog.HANDOFF_TOOL_NAME}。禁止直接写文件、运行写命令或操作手机界面。")
        appendLine("- 终端与深度排查分工：规划期 subagent 仅允许只读 explore（无 terminal 权限）；凡是需要执行终端命令（如 df/du/dumpsys/日志审计/脚本）的深度只读排查或修改任务，不要尝试创建自定义 subagent，直接调用 ${AgentOrchestratorToolCatalog.HANDOFF_TOOL_NAME} 交由执行层批量完成。")
        appendLine("- 不杀鸡用牛刀：纯闲聊、概念问答、翻译或只需规划期只读工具就能答完的轻量查询，直接回答用户，不要调用 ${AgentOrchestratorToolCatalog.HANDOFF_TOOL_NAME}。")
        appendLine("- 复杂改动/执行任务：先用只读工具摸清精确路径与现状，再调用 ${AgentOrchestratorToolCatalog.HANDOFF_TOOL_NAME}，把完整冻结方案（goal / plan / steps / verification / replan_conditions）交给高速执行层落地；执行层看不到规划期完整历史，必须写清细节。")
        appendLine("- 按阶段切片派发：涉及“环境/工具安装 + 改代码 + 写脚本 + 编译验错”的重型工程任务，优先按阶段拆成聚焦的多次交接（如先改代码、再构建验证），不要把所有重活全塞进单次派发。")
        appendLine("- 断点续接不返工：若执行层因轮次上限或插话暂停回交，先核对回交战报中的已完成步骤与工具轨迹，下一次 ${AgentOrchestratorToolCatalog.HANDOFF_TOOL_NAME} 只派发尚未完成的增量步骤，绝不从头重复已完成工作。")
        appendLine("- 复审闭环：收到执行层回交后，若已达标则用精炼人话向用户总结交付；若被卡住、触及循环守卫或用户中途补充了指令，则基于真实事实修正方案后再派（单轮最多 $maxCycles 次派发），或调用 ask_user_question 交由用户拍板。")
        appendLine("</orchestrator_planner_mode>")
    }.trim()

    fun filterPlannerTools(sourceTools: JSONArray): JSONArray = JSONArray().also { filtered ->
        for (index in 0 until sourceTools.length()) {
            val item = sourceTools.optJSONObject(index) ?: continue
            val name = item.optJSONObject("function")?.optString("name").orEmpty()
            if (name in AgentToolProfile.READ_ONLY_PLAN_TOOLS ||
                name == AgentOrchestratorToolCatalog.HANDOFF_TOOL_NAME
            ) {
                filtered.put(item)
            }
        }
    }

    fun filterExecutorTools(sourceTools: JSONArray): JSONArray = JSONArray().also { filtered ->
        for (index in 0 until sourceTools.length()) {
            val item = sourceTools.optJSONObject(index) ?: continue
            val name = item.optJSONObject("function")?.optString("name").orEmpty()
            if (name.isNotBlank() && name !in EXECUTOR_FORBIDDEN_TOOLS) {
                filtered.put(item)
            }
        }
    }

    fun validatePlannerToolCall(
        call: AgentModelClient.ToolCall,
        isExploreSession: (String) -> Boolean,
    ): PlannerToolDecision {
        if (call.name == AgentOrchestratorToolCatalog.HANDOFF_TOOL_NAME) {
            return PlannerToolDecision.Allow(call)
        }
        if (call.name == AgentSubagentToolCatalog.TOOL_NAME) {
            val args = runCatching { JSONObject(call.argumentsJson.ifBlank { "{}" }) }.getOrNull()
                ?: return PlannerToolDecision.Reject(
                    code = "PLAN_MODE_READ_ONLY",
                    message = "规划阶段 subagent 参数必须是合法 JSON，且仅允许只读 explore 类型。",
                )
            val resumeId = args.optString("resume").trim()
            if (resumeId.isNotEmpty()) {
                return if (isExploreSession(resumeId)) {
                    PlannerToolDecision.Allow(call)
                } else {
                    PlannerToolDecision.Reject(
                        code = "PLAN_MODE_READ_ONLY",
                        message = "当前处于规划只读阶段，仅允许续接只读 explore 子代理；如需执行修改，请调用 ${AgentOrchestratorToolCatalog.HANDOFF_TOOL_NAME}。",
                    )
                }
            }
            val subagentType = args.optString("subagent_type").trim().lowercase()
            return when {
                subagentType.isEmpty() -> {
                    args.put("subagent_type", "explore")
                    PlannerToolDecision.Allow(call.copy(argumentsJson = args.toString()))
                }
                subagentType == "explore" -> PlannerToolDecision.Allow(call)
                else -> PlannerToolDecision.Reject(
                    code = "PLAN_MODE_READ_ONLY",
                    message = "当前处于规划只读阶段，子代理仅允许使用只读 explore 类型；如需修改文件或执行命令，请调用 ${AgentOrchestratorToolCatalog.HANDOFF_TOOL_NAME} 交接给执行层。",
                )
            }
        }
        if (call.name !in AgentToolProfile.READ_ONLY_PLAN_TOOLS) {
            return PlannerToolDecision.Reject(
                code = "PLAN_MODE_READ_ONLY",
                message = "当前处于规划只读阶段，禁止直接调用 ${call.name}；请完成只读排查后调用 ${AgentOrchestratorToolCatalog.HANDOFF_TOOL_NAME} 交接给执行层。",
            )
        }
        return PlannerToolDecision.Allow(call)
    }
}
