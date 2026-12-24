package io.github.mangi.eta.agent.orchestrator

import io.github.mangi.eta.agent.model.catalog.AgentToolSchema
import org.json.JSONArray
import org.json.JSONObject

/**
 * 双阶段编排器（规划 ↔ 执行）专用交接工具目录。
 *
 * 仅在会话开启「双阶段编排」且非纯聊/非角色/非定时任务时按阶段动态挂载：
 * - Planner 只读规划态可见 [HANDOFF_TOOL_NAME]；
 * - Executor 执行态可见 [REPORT_TOOL_NAME]。
 */
internal object AgentOrchestratorToolCatalog {
    const val HANDOFF_TOOL_NAME = "handoff_to_executor"
    const val REPORT_TOOL_NAME = "report_to_planner"

    val names: Set<String> = setOf(HANDOFF_TOOL_NAME, REPORT_TOOL_NAME)

    fun handoffSchema(): JSONObject {
        val properties = JSONObject()
            .put(
                "goal",
                JSONObject()
                    .put("type", "string")
                    .put("description", "本次交接执行的一句话核心目标（清晰简短，会展示在底部进度条标题）。"),
            )
            .put(
                "plan",
                JSONObject()
                    .put("type", "string")
                    .put(
                        "description",
                        "冻结后的完整可执行方案。执行层看不到规划期完整历史，必须写清精确文件路径、关键符号、具体改法、命令与避坑约束，不要让执行层自己猜。",
                    ),
            )
            .put(
                "steps",
                JSONObject()
                    .put("type", "array")
                    .put("items", JSONObject().put("type", "string"))
                    .put("description", "2–8 条有序且可核验的执行步骤；将同步展示到客户端底部实时进度条。"),
            )
            .put(
                "verification",
                JSONObject()
                    .put("type", "string")
                    .put("description", "可选的验收命令或验证标准，例如定向单测、构建命令或结果检查方法。"),
            )
            .put(
                "replan_conditions",
                JSONObject()
                    .put("type", "array")
                    .put("items", JSONObject().put("type", "string"))
                    .put("description", "可选的回交规划层条件，例如文件缺失、假设不成立、需要改设计或连续失败。"),
            )

        return AgentToolSchema.function(
            name = HANDOFF_TOOL_NAME,
            description = "将已摸底冻结的执行方案交接给高速执行层（Executor）落地。" +
                "凡是任务需要写文件、改代码、跑终端命令（含需要终端取证的深度只读排查）或执行手机操作时，请直接调用本工具（不要尝试用自定义 subagent 跑终端）；" +
                "纯闲聊、概念问答或仅靠规划期只读工具就能答完的轻量查询直接回复用户，不要调用。" +
                "执行层不共享规划期历史，务必在 plan 中写明精确路径、改动点和验收标准。",
            parameters = JSONObject()
                .put("type", "object")
                .put("properties", properties)
                .put("required", JSONArray(listOf("goal", "plan", "steps"))),
        )
    }

    fun reportSchema(): JSONObject {
        val properties = JSONObject()
            .put(
                "status",
                JSONObject()
                    .put("type", "string")
                    .put("enum", JSONArray(listOf("completed", "needs_decision", "blocked")))
                    .put("description", "回交状态：completed（已按计划完成并通过验收）、needs_decision（遇设计分歧需规划层拍板）、blocked（前提缺失/卡死无法继续）。"),
            )
            .put(
                "summary",
                JSONObject()
                    .put("type", "string")
                    .put("description", "精炼说明实际完成了什么、当前卡点或观察到的关键事实（只报事实，不灌原始长日志）。"),
            )
            .put(
                "changed_files",
                JSONObject()
                    .put("type", "array")
                    .put("items", JSONObject().put("type", "string"))
                    .put("description", "可选：本次实际修改或新增的文件路径列表。"),
            )
            .put(
                "verification_result",
                JSONObject()
                    .put("type", "string")
                    .put("description", "可选：验收命令与实际结果摘要。"),
            )
            .put(
                "blocker",
                JSONObject()
                    .put("type", "string")
                    .put("description", "可选：阻塞原因、报错摘要或需要规划层决定的选项。"),
            )

        return AgentToolSchema.function(
            name = REPORT_TOOL_NAME,
            description = "结束本轮执行阶段并向规划层（Planner）提交结构化战报。" +
                "当完成全部计划步骤与验收、遇到计划外异常、触及回交条件或需要规划层重新决策时立即调用；调用后本轮执行即刻结束并交还控制权。",
            parameters = JSONObject()
                .put("type", "object")
                .put("properties", properties)
                .put("required", JSONArray(listOf("status", "summary"))),
        )
    }
}
