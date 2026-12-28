package io.github.mangi.eta.agent.question

import io.github.mangi.eta.agent.model.catalog.AgentToolSchema
import org.json.JSONArray
import org.json.JSONObject

/**
 * 交互式方案询问工具 Schema：在存在明显方案分歧或需澄清关键偏好时，
 * 弹出原生选择框（自动编号 A/B/C… 并在末尾自动附带「其他（自定义填写）」）由用户确认后再继续执行。
 */
internal object AgentUserQuestionToolCatalog {
    const val TOOL_NAME = "ask_user_question"

    fun appendTo(target: JSONArray) {
        val optionProps = JSONObject()
            .put("label", JSONObject().put("type", "string").put("description", "选项简短标题（无需手写 A/B/C 前缀）"))
            .put("description", JSONObject().put("type", "string").put("description", "可选的简短说明或适用场景"))
            .put("recommended", JSONObject().put("type", "boolean").put("description", "是否为首推方案"))

        val questionProps = JSONObject()
            .put("id", JSONObject().put("type", "string").put("description", "题目唯一标识，如 q_1"))
            .put("question", JSONObject().put("type", "string").put("description", "需要用户拍板的问题"))
            .put("multi_select", JSONObject().put("type", "boolean").put("description", "是否允许用户多选，默认 false"))
            .put(
                "options",
                JSONObject()
                    .put("type", "array")
                    .put(
                        "items",
                        JSONObject()
                            .put("type", "object")
                            .put("properties", optionProps)
                            .put("required", JSONArray(listOf("label"))),
                    )
                    .put("description", "2 到 6 个明确预设选项；客户端会自动在末尾追加「其他（自定义填写）」，不要自己写「其他」项。"),
            )

        val properties = JSONObject()
            .put("title", JSONObject().put("type", "string").put("description", "弹窗标题（可选）"))
            .put(
                "questions",
                JSONObject()
                    .put("type", "array")
                    .put(
                        "items",
                        JSONObject()
                            .put("type", "object")
                            .put("properties", questionProps)
                            .put("required", JSONArray(listOf("question", "options"))),
                    )
                    .put("description", "1 到 4 个问题。"),
            )

        target.put(
            AgentToolSchema.function(
                name = TOOL_NAME,
                description = "当遇到多个可选实现方案、风格或配置偏好且需要用户明确拍板时调用，向用户弹出带 A/B/C 选项及「其他（自定义填写）」的原生决策弹窗。调用后本轮将暂停并等待用户提交选择。",
                parameters = JSONObject()
                    .put("type", "object")
                    .put("properties", properties)
                    .put("required", JSONArray(listOf("questions"))),
            ),
        )
    }
}
