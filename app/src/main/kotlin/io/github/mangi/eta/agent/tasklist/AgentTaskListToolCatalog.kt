package io.github.mangi.eta.agent.tasklist

import io.github.mangi.eta.agent.model.catalog.AgentToolSchema
import org.json.JSONArray
import org.json.JSONObject

/**
 * 实时任务清单工具 Schema：供 Agent 在执行多步骤复杂任务时声明并实时更新步骤进度。
 */
internal object AgentTaskListToolCatalog {
    const val TOOL_NAME = "update_task_list"

    fun appendTo(target: JSONArray) {
        val itemProps = JSONObject()
            .put("id", JSONObject().put("type", "string").put("description", "步骤唯一标识，例如 step_1"))
            .put("title", JSONObject().put("type", "string").put("description", "简短步骤名称"))
            .put(
                "status",
                JSONObject()
                    .put("type", "string")
                    .put("enum", JSONArray(listOf("pending", "in_progress", "completed", "failed")))
                    .put("description", "步骤状态：pending / in_progress / completed / failed"),
            )
            .put("detail", JSONObject().put("type", "string").put("description", "可选的简短结果或进度说明"))

        val properties = JSONObject()
            .put("title", JSONObject().put("type", "string").put("description", "任务总标题（可选）"))
            .put(
                "items",
                JSONObject()
                    .put("type", "array")
                    .put(
                        "items",
                        JSONObject()
                            .put("type", "object")
                            .put("properties", itemProps)
                            .put("required", JSONArray(listOf("title", "status"))),
                    )
                    .put("description", "完整任务步骤列表（每次传入最新完整列表）。"),
            )

        target.put(
            AgentToolSchema.function(
                name = TOOL_NAME,
                description = "创建或更新当前多步骤任务的实时进度清单。" +
                    "当需要执行 3 步及以上连续工具操作时，先调用本工具建立待办步骤，" +
                    "每推进关键阶段或结束时更新各步骤状态，客户端会在底部固定进度条展示并在结束后自动归档。",
                parameters = JSONObject()
                    .put("type", "object")
                    .put("properties", properties)
                    .put("required", JSONArray(listOf("items"))),
            ),
        )
    }
}
