package io.github.mangi.eta.agent.plugin.tool

import android.content.Context
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.plugin.model.PluginToolDeclaration
import io.github.mangi.eta.agent.plugin.runtime.PluginManager
import io.github.mangi.eta.agent.plugin.runtime.PluginValidator
import io.github.mangi.eta.agent.terminal.TerminalRuntime
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

internal data class PluginRunTool(
    val modelName: String,
    val pluginId: String,
    val pluginName: String,
    val declaration: PluginToolDeclaration,
)

/**
 * 一次 run 冻结的已启用插件工具快照。
 */
internal class PluginRunSnapshot(
    val tools: List<PluginRunTool>,
) {
    private val byModelName = tools.associateBy(PluginRunTool::modelName)

    fun resolve(modelName: String): PluginRunTool? = byModelName[modelName]

    fun appendModelTools(destination: JSONArray) {
        tools.forEach { tool ->
            val desc = "插件「${tool.pluginName}」提供的工具。${tool.declaration.description}"
            val params = runCatching { JSONObject(tool.declaration.parametersJson) }
                .getOrElse { JSONObject().put("type", "object").put("properties", JSONObject()) }
            destination.put(
                JSONObject()
                    .put("type", "function")
                    .put(
                        "function",
                        JSONObject()
                            .put("name", tool.modelName)
                            .put("description", desc)
                            .put("parameters", params),
                    ),
            )
        }
    }

    companion object {
        val EMPTY = PluginRunSnapshot(emptyList())
        private const val MAX_PLUGIN_TOOLS = 32

        fun load(context: Context): PluginRunSnapshot {
            val projected = mutableListOf<PluginRunTool>()
            val manager = PluginManager.get(context)
            manager.listPlugins()
                .filter { it.enabled && !it.circuitBroken }
                .forEach { rec ->
                    rec.registeredTools.forEach { decl ->
                        if (projected.size >= MAX_PLUGIN_TOOLS) return@forEach
                        projected += PluginRunTool(
                            modelName = modelToolName(rec.manifest.id, decl.name),
                            pluginId = rec.manifest.id,
                            pluginName = rec.manifest.name,
                            declaration = decl,
                        )
                    }
                }
            return PluginRunSnapshot(projected)
        }

        private fun modelToolName(pluginId: String, toolName: String): String {
            val norm = toolName.replace(Regex("[^A-Za-z0-9_-]"), "_").trim('_').take(28).ifBlank { "tool" }
            val digest = MessageDigest.getInstance("SHA-256")
                .digest("$pluginId\u0000$toolName".toByteArray())
                .take(4)
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
            return "plugin_${norm}_$digest"
        }
    }
}

internal class PluginToolExecutor(
    context: Context,
    private val snapshot: PluginRunSnapshot,
    private val userWorkspacePath: String = TerminalRuntime.userWorkspacePath,
) : AgentModelClient.ToolExecutor, AutoCloseable {
    private val appContext = context.applicationContext
    private val manager = PluginManager.get(appContext)
    private val validator = PluginValidator()
    private var closed = false

    fun contains(toolName: String): Boolean =
        toolName in AgentPluginToolCatalog.names || snapshot.resolve(toolName) != null

    override fun execute(toolCall: AgentModelClient.ToolCall): AgentModelClient.ToolResult {
        if (closed) {
            return failure("PLUGIN_EXECUTOR_CLOSED", "插件执行器已关闭")
        }
        val args = runCatching { JSONObject(toolCall.argumentsJson.ifBlank { "{}" }) }
            .getOrElse { return failure("INVALID_ARGUMENT", "工具参数不是合法 JSON 对象") }

        return when (toolCall.name) {
            AgentPluginToolCatalog.TOOL_LIST -> executeList()
            AgentPluginToolCatalog.TOOL_VALIDATE -> executeValidate(args)
            AgentPluginToolCatalog.TOOL_STAGE_INSTALL -> executeStageInstall(args)
            else -> executeRegisteredTool(toolCall.name, args)
        }
    }

    private fun executeList(): AgentModelClient.ToolResult {
        val plugins = manager.listPlugins()
        val arr = JSONArray()
        plugins.forEach { rec ->
            arr.put(
                JSONObject()
                    .put("id", rec.manifest.id)
                    .put("name", rec.manifest.name)
                    .put("version", rec.manifest.version)
                    .put("enabled", rec.enabled)
                    .put("circuit_broken", rec.circuitBroken)
                    .put("last_error", rec.lastError ?: JSONObject.NULL)
                    .put("permissions", JSONArray(rec.manifest.permissions.map { it.key }))
                    .put("tools", JSONArray(rec.registeredTools.map { it.name }))
                    .put("panels", JSONArray(rec.manifest.contributes.panels.map { it.id })),
            )
        }
        return AgentModelClient.ToolResult(
            JSONObject()
                .put("ok", true)
                .put("count", plugins.size)
                .put("plugins", arr)
                .toString(),
        )
    }

    private fun executeValidate(args: JSONObject): AgentModelClient.ToolResult {
        val rawPath = args.optString("dir_path", "").trim()
        if (rawPath.isEmpty()) {
            return failure("INVALID_ARGUMENT", "缺少 dir_path 参数")
        }
        val dir = resolveDir(rawPath)
        val res = validator.validateDirectory(dir)
        val payload = JSONObject()
            .put("ok", res.ok)
            .put("dir_path", dir.absolutePath)
            .put("errors", JSONArray(res.errors))
            .put("warnings", JSONArray(res.warnings))
        res.manifest?.let { m ->
            payload.put(
                "manifest",
                JSONObject()
                    .put("id", m.id)
                    .put("name", m.name)
                    .put("version", m.version)
                    .put("permissions", JSONArray(m.permissions.map { it.key })),
            )
        }
        return AgentModelClient.ToolResult(payload.toString())
    }

    private fun executeStageInstall(args: JSONObject): AgentModelClient.ToolResult {
        val rawPath = args.optString("dir_path", "").trim()
        if (rawPath.isEmpty()) {
            return failure("INVALID_ARGUMENT", "缺少 dir_path 参数")
        }
        val sourceLabel = args.optString("source_label", "").trim().ifEmpty { "AI 构建" }.take(40)
        val dir = resolveDir(rawPath)
        val res = validator.validateDirectory(dir)
        if (!res.ok) {
            return AgentModelClient.ToolResult(
                JSONObject()
                    .put("ok", false)
                    .put("code", "PLUGIN_VALIDATION_FAILED")
                    .put("message", "插件未通过校验，请先修复以下错误再提交安装")
                    .put("errors", JSONArray(res.errors))
                    .put("warnings", JSONArray(res.warnings))
                    .toString(),
            )
        }
        return runCatching {
            val pending = manager.stageForUserConfirmation(dir, sourceLabel)
            AgentModelClient.ToolResult(
                JSONObject()
                    .put("ok", true)
                    .put("staging_id", pending.stagingId)
                    .put("plugin_id", pending.manifest.id)
                    .put("plugin_name", pending.manifest.name)
                    .put("version", pending.manifest.version)
                    .put("permissions", JSONArray(pending.manifest.permissions.map { it.key }))
                    .put("tools", JSONArray(pending.registeredTools.map { it.name }))
                    .put("message", "已校验打包并生成「安装确认卡」，请提示用户在界面点击「确认安装」完成安装。")
                    .toString(),
            )
        }.getOrElse { err ->
            failure("PLUGIN_STAGE_FAILED", err.message ?: "打包暂存失败")
        }
    }

    private fun executeRegisteredTool(modelToolName: String, args: JSONObject): AgentModelClient.ToolResult {
        val tool = snapshot.resolve(modelToolName)
            ?: return failure("UNKNOWN_PLUGIN_TOOL", "插件工具未在本次运行中启用")
        val res = manager.executeRegisteredTool(tool.pluginId, tool.declaration.name, args.toString())
        return res.fold(
            onSuccess = { jsonStr ->
                AgentModelClient.ToolResult(content = jsonStr)
            },
            onFailure = { err ->
                failure("PLUGIN_TOOL_FAILED", err.message ?: "插件工具执行失败")
            },
        )
    }

    private fun resolveDir(rawPath: String): File {
        val clean = rawPath.trim()
        val workspaceDir = File(userWorkspacePath)
        val mapped = when {
            clean == "/workspace" -> workspaceDir
            clean.startsWith("/workspace/") -> File(workspaceDir, clean.removePrefix("/workspace/"))
            File(clean).isAbsolute -> File(clean)
            else -> File(workspaceDir, clean)
        }
        return mapped.canonicalFile
    }

    private fun failure(code: String, message: String): AgentModelClient.ToolResult =
        AgentModelClient.ToolResult(
            JSONObject()
                .put("ok", false)
                .put("code", code)
                .put("message", message)
                .toString(),
        )

    override fun close() {
        closed = true
    }
}
