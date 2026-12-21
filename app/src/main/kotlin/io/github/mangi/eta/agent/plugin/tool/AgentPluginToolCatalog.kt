package io.github.mangi.eta.agent.plugin.tool

import io.github.mangi.eta.agent.model.catalog.AgentToolSchema
import org.json.JSONArray
import org.json.JSONObject

/**
 * 声明供模型调用的插件管理与校验工具。
 */
internal object AgentPluginToolCatalog {
    const val TOOL_LIST = "plugin_list"
    const val TOOL_VALIDATE = "plugin_validate"
    const val TOOL_STAGE_INSTALL = "plugin_stage_install"

    val names = setOf(TOOL_LIST, TOOL_VALIDATE, TOOL_STAGE_INSTALL)

    fun appendTo(target: JSONArray) {
        target.put(
            AgentToolSchema.function(
                name = TOOL_LIST,
                description = "列出当前 Eta 已安装的插件及其启用状态、权限、注册工具与错误/熔断状态。",
                parameters = JSONObject()
                    .put("type", "object")
                    .put("properties", JSONObject()),
            ),
        )
        target.put(
            AgentToolSchema.function(
                name = TOOL_VALIDATE,
                description = "校验插件目录的 manifest.json 规范、权限声明、JS 同步模型兼容性与 QuickJS 语法。",
                parameters = JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject().put(
                            "dir_path",
                            JSONObject()
                                .put("type", "string")
                                .put("description", "插件目录路径（支持工作区相对路径或 /workspace/... 路径）"),
                        ),
                    )
                    .put("required", JSONArray(listOf("dir_path"))),
            ),
        )
        target.put(
            AgentToolSchema.function(
                name = TOOL_STAGE_INSTALL,
                description = "先执行完整校验，通过后将插件打包暂存并向用户弹出「安装确认卡」（必须等待用户手动点击确认安装）。",
                parameters = JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put(
                                "dir_path",
                                JSONObject()
                                    .put("type", "string")
                                    .put("description", "已通过校验的插件目录路径"),
                            )
                            .put(
                                "source_label",
                                JSONObject()
                                    .put("type", "string")
                                    .put("description", "可选来源说明，例如 \"AI 创建\" 或 \"移植自 DSH/Operit\""),
                            ),
                    )
                    .put("required", JSONArray(listOf("dir_path"))),
            ),
        )
    }
}
