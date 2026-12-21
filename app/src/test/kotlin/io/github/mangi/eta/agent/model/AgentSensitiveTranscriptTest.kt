package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentSensitiveTranscriptTest {
    @Test
    fun memoryToolArgumentsAndResultsAreAlwaysSensitive() {
        assertTrue(AgentSensitiveToolPolicy.isSensitive("memory_get"))
        assertTrue(AgentSensitiveToolPolicy.isSensitive("memory_write"))
        assertTrue(AgentSensitiveToolPolicy.isSensitive("search_coloros_memories"))
        assertTrue(AgentSensitiveToolPolicy.isSensitive("search_notification_history"))
        assertTrue(AgentSensitiveToolPolicy.isSensitive("recent_app_activity"))
        assertTrue(AgentSensitiveToolPolicy.isSensitive("get_health_summary"))
        assertTrue(AgentSensitiveToolPolicy.isSensitive("search_personal_orders"))
        assertTrue(AgentSensitiveToolPolicy.isSensitive("search_bills"))
        assertTrue(AgentSensitiveToolPolicy.isSensitive("mcp_server_search_deadbeef"))
        assertTrue(AgentSensitiveToolPolicy.isSensitive("app_inspect"))
    }

    @Test
    fun sensitiveToolArgumentsAndResultAreRemovedTogether() {
        val callId = "call_sensitive"
        val messages = listOf(
            AgentMessage.assistant(
                toolCalls = listOf(
                    AgentModelClient.ToolCall(
                        id = callId,
                        name = "set_setting",
                        argumentsJson = """{"namespace":"global","key":"demo","value":"敏感值"}""",
                    ),
                ),
            ),
            AgentMessage.ToolResult(
                toolCallId = callId,
                content = """{"ok":true,"password":"secret-value"}""",
            ),
        )

        val encoded = AgentConversationCodec.transcript(
            messages = messages,
            startIndex = 0,
            sensitiveToolCallIds = setOf(callId),
        ).joinToString { it.content + it.toolCallsJson }

        assertFalse(encoded.contains("敏感值"))
        assertFalse(encoded.contains("secret-value"))
        assertTrue(encoded.contains("redacted"))
        assertTrue(encoded.contains("未写入持久会话"))
    }

    @Test
    fun consolidatedToolsApplySensitivityPerActionAndRedactInTranscript() {
        assertTrue(AgentSensitiveToolPolicy.isSensitive("read_credentials", """{"kind":"sms_code"}"""))
        assertTrue(AgentSensitiveToolPolicy.isSensitive("read_credentials", """{}"""))
        assertTrue(AgentSensitiveToolPolicy.isSensitive("personal_search", """{"source":"messages","query":"账单"}"""))
        assertTrue(AgentSensitiveToolPolicy.isSensitive("device_info", """{"target":"setting","namespace":"secure","key":"k"}"""))
        assertTrue(AgentSensitiveToolPolicy.isSensitive("device_info", """{}"""))
        assertFalse(AgentSensitiveToolPolicy.isSensitive("device_info", """{"target":"status"}"""))

        val messages = listOf(
            AgentMessage.assistant(
                toolCalls = listOf(
                    AgentModelClient.ToolCall(
                        id = "c_cred",
                        name = "read_credentials",
                        argumentsJson = """{"kind":"wifi"}""",
                    ),
                    AgentModelClient.ToolCall(
                        id = "c_setting",
                        name = "device_info",
                        argumentsJson = """{"target":"setting","namespace":"global","key":"token_key"}""",
                    ),
                    AgentModelClient.ToolCall(
                        id = "c_status",
                        name = "device_info",
                        argumentsJson = """{"target":"status"}""",
                    ),
                ),
            ),
            AgentMessage.ToolResult(
                toolCallId = "c_cred",
                content = """{"ok":true,"psk":"wifi-super-secret"}""",
            ),
            AgentMessage.ToolResult(
                toolCallId = "c_setting",
                content = """{"ok":true,"value":"setting-secret-value"}""",
            ),
            AgentMessage.ToolResult(
                toolCallId = "c_status",
                content = """{"ok":true,"battery":88}""",
            ),
        )

        val encoded = AgentConversationCodec.transcript(
            messages = messages,
            startIndex = 0,
        ).joinToString("\n") { it.content + it.toolCallsJson }

        assertFalse(encoded.contains("wifi-super-secret"))
        assertFalse(encoded.contains("setting-secret-value"))
        assertFalse(encoded.contains("token_key"))
        assertTrue(encoded.contains("battery"))
        assertTrue(encoded.contains("88"))
    }
}
