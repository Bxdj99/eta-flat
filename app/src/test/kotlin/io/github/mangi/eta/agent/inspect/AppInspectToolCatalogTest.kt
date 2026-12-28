package io.github.mangi.eta.agent.inspect

import io.github.mangi.eta.agent.model.catalog.AgentToolCatalog
import io.github.mangi.eta.agent.tool.AgentToolCapabilities
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppInspectToolCatalogTest {
    @Test
    fun standardAndAdvancedTiersExposeExpectedActionsAndRequireRoot() {
        val stdTools = AgentToolCatalog.build(
            terminalTools = false,
            browserTools = false,
            appInspectTools = true,
            appInspectAdvanced = false,
            capabilities = AgentToolCapabilities(rootAvailable = true),
        )
        val stdInspect = stdTools.findFunction(AppInspectToolCatalog.TOOL_NAME)
        val stdActions = stdInspect.getJSONObject("parameters")
            .getJSONObject("properties")
            .getJSONObject("action")
            .getJSONArray("enum")
            .toStringList()
        assertEquals(listOf("view_tree", "extract_list"), stdActions)
        assertFalse(
            stdInspect.getJSONObject("parameters").getJSONObject("properties").has("class_query"),
        )

        val advTools = AgentToolCatalog.build(
            terminalTools = false,
            browserTools = false,
            appInspectTools = true,
            appInspectAdvanced = true,
            capabilities = AgentToolCapabilities(rootAvailable = true),
        )
        val advInspect = advTools.findFunction(AppInspectToolCatalog.TOOL_NAME)
        val advActions = advInspect.getJSONObject("parameters")
            .getJSONObject("properties")
            .getJSONObject("action")
            .getJSONArray("enum")
            .toStringList()
        assertEquals(listOf("view_tree", "extract_list", "inspect_object", "find_instances"), advActions)
        assertTrue(
            advInspect.getJSONObject("parameters").getJSONObject("properties").has("class_query"),
        )

        val rootlessTools = AgentToolCatalog.build(
            terminalTools = false,
            browserTools = false,
            appInspectTools = true,
            appInspectAdvanced = true,
            capabilities = AgentToolCapabilities(rootAvailable = false),
        )
        assertTrue(rootlessTools.toolNames().none { it == AppInspectToolCatalog.TOOL_NAME })
    }

    private fun JSONArray.findFunction(name: String) =
        (0 until length())
            .map { getJSONObject(it).getJSONObject("function") }
            .single { it.getString("name") == name }

    private fun JSONArray.toolNames(): Set<String> =
        (0 until length()).mapTo(linkedSetOf()) { getJSONObject(it).getJSONObject("function").getString("name") }

    private fun JSONArray.toStringList(): List<String> =
        (0 until length()).map { getString(it) }
}
