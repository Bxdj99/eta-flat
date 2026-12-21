package io.github.mangi.eta.agent.tasklist

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import org.json.JSONObject

/**
 * 执行 `update_task_list` 工具：解析模型提交的步骤清单并编码到 `ToolResult.command`，
 * 供前端底部实时进度条与「工作过程」时间线同步展示与归档。
 */
internal object TaskListToolExecutor {
    fun execute(args: JSONObject): AgentModelClient.ToolResult {
        val snapshot = TaskListSnapshot.fromArgumentsJson(args.toString())
            ?: return AgentModelClient.ToolResult(
                content = JSONObject()
                    .put("ok", false)
                    .put("code", "INVALID_ARGUMENT")
                    .put("message", "items 不能为空且每项需包含 title")
                    .toString(),
            )
        val payload = JSONObject()
            .put("ok", true)
            .put("completed", snapshot.completedCount)
            .put("total", snapshot.totalCount)
            .apply {
                snapshot.currentRunningItem?.let { put("current", it.title) }
            }
        return AgentModelClient.ToolResult(
            content = payload.toString(),
            command = snapshot.encode(),
        )
    }
}
