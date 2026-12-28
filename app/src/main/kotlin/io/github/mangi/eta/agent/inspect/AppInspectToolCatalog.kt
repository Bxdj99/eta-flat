package io.github.mangi.eta.agent.inspect

import io.github.mangi.eta.agent.model.catalog.AgentToolSchema
import org.json.JSONArray
import org.json.JSONObject

internal object AppInspectToolCatalog {
    const val TOOL_NAME = "app_inspect"

    fun appendTo(tools: JSONArray, advanced: Boolean) {
        val actions = if (advanced) {
            listOf("view_tree", "extract_list", "content_snapshot", "content_find", "page_state", "content_collect", "form_snapshot", "form_fill", "webview_dom", "ocr_snapshot", "adapter_data", "live_snapshot", "inspect_object", "find_instances", "roots", "compose_walk", "strsearch", "whorefs")
        } else {
            listOf("view_tree", "extract_list", "content_snapshot", "content_find", "page_state", "content_collect", "form_snapshot", "form_fill", "webview_dom", "ocr_snapshot", "adapter_data", "live_snapshot")
        }
        val actionDescription = if (advanced) {
            "透视动作：view_tree 读取目标应用原生 View 树与列表容器；" +
                "extract_list 从 RecyclerView/ListView 底层 Adapter 批量提取已加载列表数据与图片/链接 URL；" +
                "inspect_object 按 target_ref 下钻查看运行时对象字段或集合；" +
                "find_instances 按类名片段检索活跃内存实例。"
        } else {
            "透视动作：view_tree 读取目标应用原生 View 树与列表容器（绕过反无障碍）；" +
                "extract_list 从 RecyclerView/ListView 底层 Adapter 批量提取已加载列表数据与图片/链接 URL。"
        }
        val description = if (advanced) {
            "需 Root。零注入只读目标应用 ART 内存与原生 View 树，用于反无障碍页面观察、不翻页批量提取列表及运行时对象深度透视。"
        } else {
            "需 Root。零注入只读目标应用 ART 内存与原生 View 树，用于反无障碍页面观察及不翻页批量提取已加载列表。"
        }

        val properties = JSONObject()
            .put(
                "action",
                JSONObject()
                    .put("type", "string")
                    .put("enum", JSONArray(actions))
                    .put("description", actionDescription),
            )
            .put(
                "package_name",
                JSONObject()
                    .put("type", "string")
                    .put("maxLength", 255)
                    .put("description", "可选，目标应用精确包名；省略时自动检测当前活跃显示屏的前台应用"),
            )
            .put(
                "display_id",
                JSONObject()
                    .put("type", "integer")
                    .put("minimum", 0)
                    .put("maximum", Int.MAX_VALUE)
                    .put("description", "可选，Android 显示屏 ID；省略时自动跟随当前活跃画布（主屏或后台虚拟屏）"),
            )
            .put(
                "target_ref",
                JSONObject()
                    .put("type", "string")
                    .put("maxLength", 32)
                    .put(
                        "description",
                        if (advanced) {
                            "可选，十六进制对象引用（如 0x12c04800），用于 extract_list 指定列表/Adapter 或 inspect_object 指定对象"
                        } else {
                            "可选，十六进制对象引用（如 0x12c04800），用于 extract_list 指定列表/Adapter"
                        },
                    ),
            )
            .put(
                "query",
                JSONObject()
                    .put("type", "string")
                    .put("maxLength", 128)
                    .put("description", "action=view_tree 时的可选文本/类名过滤词"),
            )
            .put(
                "include_gone",
                JSONObject()
                    .put("type", "boolean")
                    .put("default", false)
                    .put("description", "action=view_tree 时是否包含 GONE 不可见节点，默认 false"),
            )
            .put(
                "offset",
                JSONObject()
                    .put("type", "integer")
                    .put("minimum", 0)
                    .put("maximum", 10_000)
                    .put("default", 0)
                    .put(
                        "description",
                        if (advanced) {
                            "extract_list / inspect_object 集合分页起始索引，默认 0"
                        } else {
                            "action=extract_list 集合分页起始索引，默认 0"
                        },
                    ),
            )
            .put(
                "limit",
                JSONObject()
                    .put("type", "integer")
                    .put("minimum", 1)
                    .put("maximum", 50)
                    .put("default", 20)
                    .put(
                        "description",
                        if (advanced) {
                            "extract_list / inspect_object / find_instances 最多返回条数，默认 20，上限 50"
                        } else {
                            "action=extract_list 最多返回条数，默认 20，上限 50"
                        },
                    ),
            )
            .put(
                "max_depth",
                JSONObject()
                    .put("type", "integer")
                    .put("minimum", 1)
                    .put("maximum", 4)
                    .put("default", 2)
                    .put(
                        "description",
                        if (advanced) {
                            "extract_list / inspect_object 嵌套对象展开深度，默认 2，上限 4"
                        } else {
                            "action=extract_list 嵌套对象展开深度，默认 2，上限 4"
                        },
                    ),
            )
            .put(
                "max_nodes",
                JSONObject()
                    .put("type", "integer")
                    .put("minimum", 1)
                    .put("maximum", 300)
                    .put("default", 120)
                    .put("description", "action=view_tree 时最多返回节点数，默认 120，上限 300"),
            )

        if (advanced) {
            properties.put(
                "class_query",
                JSONObject()
                    .put("type", "string")
                    .put("maxLength", 192)
                    .put("description", "action=find_instances 时必填，要检索的类名片段（不区分大小写）"),
            )
        }

        tools.put(
            AgentToolSchema.function(
                name = TOOL_NAME,
                description = description,
                parameters = JSONObject()
                    .put("type", "object")
                    .put("properties", properties)
                    .put("required", JSONArray().put("action"))
                    .put("additionalProperties", false),
            ),
        )
    }
}
