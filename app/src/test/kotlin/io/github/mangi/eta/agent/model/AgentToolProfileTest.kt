package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.model.catalog.AgentToolCatalog
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentToolProfileTest {
    @Test
    fun fromWireValueFallsBackToAllAndDefaultsFollowProjectWorkingDir() {
        assertEquals(AgentToolProfile.ALL, AgentToolProfile.fromWireValue(null))
        assertEquals(AgentToolProfile.ALL, AgentToolProfile.fromWireValue(""))
        assertEquals(AgentToolProfile.ALL, AgentToolProfile.fromWireValue("unknown"))
        assertEquals(AgentToolProfile.FOCUS_DEV, AgentToolProfile.fromWireValue("focus_dev"))
        assertEquals(AgentToolProfile.PURE_CHAT, AgentToolProfile.fromWireValue("PURE_CHAT"))
        assertEquals(AgentToolProfile.FOCUS_DEV, AgentToolProfile.defaultForProjectHasWorkingDir(true))
        assertEquals(AgentToolProfile.ALL, AgentToolProfile.defaultForProjectHasWorkingDir(false))
    }

    @Test
    fun focusDevKeepsCoreDevToolsAndStripsGuiDeviceWebAndGitHubTools() {
        val full = AgentToolCatalog.build(
            terminalTools = true,
            browserTools = true,
            deviceDirectTools = true,
            deviceSensitiveReadTools = true,
            deviceSensitiveActionTools = true,
            appInspectTools = true,
            skillGitHubDiscovery = true,
            skillGitHubInstall = true,
            memoryTools = true,
        ).apply {
            put(toolJson("subagent"))
            put(toolJson("subagent_profile"))
            put(toolJson("mcp_demo_tool"))
            put(toolJson("mcp_search_tools"))
            put(toolJson("mcp_call_tool"))
        }

        val focusedNames = AgentToolProfile.FOCUS_DEV.filterTools(full).toolNames()
        assertTrue(focusedNames.containsAll(setOf(
            "read_file", "write_file", "edit_file", "stat_file", "list_directory", "glob_files", "grep_files",
            "read_image", "terminal", "terminal_job", "terminal_daemon",
            "subagent", "update_task_list", "ask_user_question",
            "memory_get", "memory_write", "skills_list", "skills_read", "skills_read_resource",
            "app_inspect", "plugin_list", "plugin_validate", "plugin_stage_install",
            "mcp_demo_tool", "mcp_search_tools", "mcp_call_tool",
        )))
        for (excluded in listOf(
            "observe_screen", "launch_app", "tap_element", "swipe", "type_text", "press_key",
            "device_info", "device_control", "calendar", "alarm", "note", "personal_search",
            "web_search", "image_search", "fetch_url", "browser_use",
            "skills_list_curated", "skills_inspect_github", "skills_install_from_github",
            "subagent_profile",
        )) {
            assertFalse("FOCUS_DEV 不应包含 $excluded", excluded in focusedNames)
        }
    }

    @Test
    fun pureChatReturnsEmptyAndAllPreservesInput() {
        val full = AgentToolCatalog.build(
            terminalTools = true,
            browserTools = true,
            skillGitHubDiscovery = false,
            skillGitHubInstall = false,
        )
        assertEquals(0, AgentToolProfile.PURE_CHAT.filterTools(full).length())
        assertEquals(full.toolNames(), AgentToolProfile.ALL.filterTools(full).toolNames())
        assertFalse("skills_inspect_github" in full.toolNames())
        assertFalse("skills_install_from_github" in full.toolNames())
    }

    private fun toolJson(name: String): JSONObject =
        JSONObject()
            .put("type", "function")
            .put("function", JSONObject().put("name", name))

    private fun JSONArray.toolNames(): Set<String> =
        (0 until length()).mapTo(mutableSetOf()) { index ->
            getJSONObject(index).getJSONObject("function").getString("name")
        }
}
