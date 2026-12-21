package io.github.mangi.eta.agent.model.format

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.ui.components.chat.resolveTerminalDisplayTitle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalCommandSemanticFormatterTest {
    @Test
    fun describeMapsCommonCommandsWithoutLeakingArguments() {
        assertEquals("检查仓库状态", TerminalCommandSemanticFormatter.describe("cd /workspace/app && git status -sb"))
        assertEquals("查看代码改动", TerminalCommandSemanticFormatter.describe("FOO=bar git diff --stat"))
        assertEquals("搜索文件内容", TerminalCommandSemanticFormatter.describe("# comment\nrg secret-token /workspace/src"))
        assertEquals("构建或运行测试", TerminalCommandSemanticFormatter.describe("./gradlew :app:testDebugUnitTest"))
        assertEquals("清理文件", TerminalCommandSemanticFormatter.describe("rm -rf /workspace/tmp-secret"))
        assertEquals("查询数据库", TerminalCommandSemanticFormatter.describe("sqlite3 eta.db 'select * from users'"))
        assertEquals("检查或操作 Android 系统", TerminalCommandSemanticFormatter.describe("dumpsys activity activities"))
        assertNull(TerminalCommandSemanticFormatter.describe("custom_unknown_bin --secret abc"))
        assertFalse(TerminalCommandSemanticFormatter.describe("rm -rf /workspace/secret")!!.contains("secret"))
    }

    @Test
    fun traceFormatterAndDisplayTitlePreferDescriptionThenSemanticFallback() {
        val formatter = AgentTraceFormatter()
        val withDesc = AgentModelClient.ToolCall(
            id = "t1",
            name = "terminal",
            argumentsJson = """{"command":"rm -rf build","description":"清理旧编译缓存","environment":"linux"}""",
        )
        val descSummary = formatter.summarizeArguments(withDesc)
        assertEquals("终端 · 清理旧编译缓存 · Linux", descSummary)
        assertEquals(
            "清理旧编译缓存 (Linux)",
            resolveTerminalDisplayTitle(descSummary, "rm -rf build", "终端"),
        )

        val withoutDesc = AgentModelClient.ToolCall(
            id = "t2",
            name = "terminal",
            argumentsJson = """{"command":"rm -rf /tmp/secret","environment":"linux"}""",
        )
        val rawSummary = formatter.summarizeArguments(withoutDesc)
        assertTrue(rawSummary.contains("终端"))
        assertEquals(
            "清理文件 (Linux)",
            resolveTerminalDisplayTitle(rawSummary, "rm -rf /tmp/secret", "终端"),
        )
    }
}
