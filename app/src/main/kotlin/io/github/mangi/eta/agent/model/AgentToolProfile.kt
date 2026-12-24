package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.inspect.AppInspectToolCatalog
import io.github.mangi.eta.agent.mcp.McpCatalogTools
import io.github.mangi.eta.agent.model.catalog.AgentConversationToolCatalog
import io.github.mangi.eta.agent.model.catalog.AgentFileToolCatalog
import io.github.mangi.eta.agent.model.catalog.AgentTerminalToolCatalog
import io.github.mangi.eta.agent.orchestrator.AgentOrchestratorToolCatalog
import io.github.mangi.eta.agent.plugin.tool.AgentPluginToolCatalog
import io.github.mangi.eta.agent.question.AgentUserQuestionToolCatalog
import io.github.mangi.eta.agent.subagent.AgentSubagentToolCatalog
import io.github.mangi.eta.agent.tasklist.AgentTaskListToolCatalog
import org.json.JSONArray

/**
 * 会话级工具场景档位。
 *
 * 在一次会话内稳定投影工具目录与系统提示前缀，避免逐轮动态增删工具击穿 KV Cache，
 * 同时让开发排错场景隔离无关手机控制、网页与公网工具噪声。
 */
internal enum class AgentToolProfile(val wireValue: String) {
    /** 全能助手：允许所有已开启工具（GitHub Skill 工具另受独立开关控制）。 */
    ALL("all"),

    /** 专注开发：仅暴露文件、终端、子代理、任务清单、提问、记忆、本地技能、插件、透视与 MCP 工具。 */
    FOCUS_DEV("focus_dev"),

    /** 纯对话：不暴露任何本地、MCP 或托管联网工具，用于极速纯问答。 */
    PURE_CHAT("pure_chat"),
    ;

    fun isToolAllowed(name: String): Boolean = when (this) {
        ALL -> true
        PURE_CHAT -> false
        FOCUS_DEV -> name in FOCUS_DEV_ALLOWED_TOOLS || isMcpToolName(name)
    }

    fun filterTools(tools: JSONArray): JSONArray = when (this) {
        ALL -> tools
        PURE_CHAT -> JSONArray()
        FOCUS_DEV -> JSONArray().also { filtered ->
            for (index in 0 until tools.length()) {
                val item = tools.optJSONObject(index) ?: continue
                val name = item.optJSONObject("function")?.optString("name").orEmpty()
                if (name.isNotBlank() && isToolAllowed(name)) {
                    filtered.put(item)
                }
            }
        }
    }

    companion object {
        val FOCUS_DEV_ALLOWED_TOOLS: Set<String> = buildSet {
            addAll(AgentFileToolCatalog.names)
            addAll(AgentTerminalToolCatalog.names)
            add("read_image")
            add(AgentSubagentToolCatalog.TOOL_NAME)
            add(AgentTaskListToolCatalog.TOOL_NAME)
            add(AgentUserQuestionToolCatalog.TOOL_NAME)
            add("memory_get")
            add("memory_write")
            add("skills_list")
            add("skills_read")
            add("skills_read_resource")
            add(AgentConversationToolCatalog.READ_HISTORY)
            add(AppInspectToolCatalog.TOOL_NAME)
            add(AgentPluginToolCatalog.TOOL_LIST)
            add(AgentPluginToolCatalog.TOOL_VALIDATE)
            add(AgentPluginToolCatalog.TOOL_STAGE_INSTALL)
            add(AgentOrchestratorToolCatalog.HANDOFF_TOOL_NAME)
            add(AgentOrchestratorToolCatalog.REPORT_TOOL_NAME)
        }

        /** 预留给后续 Phase 2 编排器规划态复用的只读工具集合。 */
        val READ_ONLY_PLAN_TOOLS: Set<String> = setOf(
            "read_file",
            "stat_file",
            "list_directory",
            "glob_files",
            "grep_files",
            "read_image",
            "memory_get",
            "skills_list",
            "skills_read",
            "skills_read_resource",
            AgentConversationToolCatalog.READ_HISTORY,
            "get_current_context",
            "device_info",
            "personal_search",
            "personal_activity",
            AppInspectToolCatalog.TOOL_NAME,
            "web_search",
            "fetch_url",
            AgentSubagentToolCatalog.TOOL_NAME,
            AgentUserQuestionToolCatalog.TOOL_NAME,
        )

        fun fromWireValue(raw: String?): AgentToolProfile =
            entries.firstOrNull { it.wireValue == raw?.trim()?.lowercase() } ?: ALL

        fun defaultForProjectHasWorkingDir(hasWorkingDir: Boolean): AgentToolProfile =
            if (hasWorkingDir) FOCUS_DEV else ALL

        private fun isMcpToolName(name: String): Boolean =
            name.startsWith("mcp_") ||
                name == McpCatalogTools.SEARCH_TOOL ||
                name == McpCatalogTools.CALL_TOOL
    }
}
