package io.github.mangi.eta.agent.question

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import org.json.JSONObject

/**
 * 执行 `ask_user_question`：校验参数、生成唯一 promptId 并编码到 `ToolResult.command`，
 * 由 `AgentLoop` 干净结束本轮等待用户弹窗选择后继续下一轮。
 */
internal object UserQuestionToolExecutor {
    fun execute(args: JSONObject): AgentModelClient.ToolResult {
        val spec = UserQuestionPromptSpec.fromArgumentsJson(args.toString())
            ?: return AgentModelClient.ToolResult(
                content = JSONObject()
                    .put("ok", false)
                    .put("code", "INVALID_ARGUMENT")
                    .put("message", "questions 不能为空，且每题至少包含 2 个有效预设选项")
                    .toString(),
            )
        val payload = JSONObject()
            .put("ok", true)
            .put("status", "awaiting_user_selection")
            .put("prompt_id", spec.promptId)
            .put("question_count", spec.questions.size)
            .put("instruction", "已向用户展示方案选择弹窗，请等待用户选择后再继续。")
        return AgentModelClient.ToolResult(
            content = payload.toString(),
            command = spec.encode(),
        )
    }

    fun awaitingSelectionFallbackText(encodedCommand: String): String {
        val spec = UserQuestionPromptSpec.decode(encodedCommand)
        val header = spec?.title?.takeIf { it.isNotBlank() }
            ?: spec?.questions?.firstOrNull()?.question
        return if (!header.isNullOrBlank()) {
            "等待你在下方选择方案：**$header**"
        } else {
            "等待你在下方选择方案…"
        }
    }
}
