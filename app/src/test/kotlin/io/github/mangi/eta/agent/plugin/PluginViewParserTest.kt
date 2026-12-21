package io.github.mangi.eta.agent.plugin.model

import io.github.mangi.eta.ui.markdown.rich.ChartKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginViewParserTest {
    @Test
    fun parsesDshAliasesChartsAndSteps() {
        val raw = """
            {
              "type": "stack",
              "title": "天气概览",
              "children": [
                { "type": "metric", "label": "温度", "value": "23°C", "tone": "success" },
                { "type": "chart", "kind": "line", "categories": ["周一", "周二"], "series": [{ "name": "温度", "values": [20, 23] }] },
                { "type": "steps", "title": "同步", "items": [{ "label": "获取数据", "status": "done" }] },
                { "type": "unknown_widget" }
              ]
            }
        """.trimIndent()

        val doc = PluginViewParser.parse(raw)
        assertEquals("天气概览", doc.title)
        val col = doc.root as PluginViewNode.Column
        assertEquals(4, col.children.size)

        val metric = col.children[0] as PluginViewNode.Metric
        assertEquals(PluginTone.GOOD, metric.tone)

        val chart = col.children[1] as PluginViewNode.Chart
        assertEquals(ChartKind.Line, chart.spec.kind)

        assertTrue(col.children[2] is PluginViewNode.Steps)
        assertTrue(col.children[3] is PluginViewNode.Fallback)
    }

    @Test
    fun enforcesMaxNodesBudgetAndRejectsUnsafeImagePath() {
        val children = (1..150).joinToString(",") { """{"type":"text","text":"item $it"}""" }
        val raw = """{"type":"column","children":[$children]}"""
        val doc = PluginViewParser.parse(raw)
        assertTrue(doc.truncated)

        val badImgDoc = PluginViewParser.parse("""{"type":"image","src":"../../secret.png"}""")
        assertTrue(badImgDoc.root is PluginViewNode.Fallback)
    }
}
