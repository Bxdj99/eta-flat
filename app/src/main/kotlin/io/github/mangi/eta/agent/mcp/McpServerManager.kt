package io.github.mangi.eta.agent.mcp

import io.github.mangi.eta.R
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.AppStrings
import io.github.mangi.eta.data.model.McpServerSetting
import io.github.mangi.eta.data.repository.McpServerRepository

internal object McpServerManager {
    private const val MIN_CACHE_TTL_MS = 60_000L

    fun discover(
        server: McpServerSetting,
        bearerToken: String?,
        enableAllDiscovered: Boolean = false,
        onUnauthorizedRefresh: ((rejectedToken: String) -> String?)? = null,
    ): McpServerSetting = McpHttpClient(server, bearerToken, onUnauthorizedRefresh).use { client ->
        val discovery = client.discoverTools()
        discovery.truncation?.let { reason ->
            AndroidAgentLogger.warn(
                "MCP tool discovery truncated: serverId=${server.id}, " +
                    "imported=${discovery.tools.size}, reason=${reason.wireValue}",
            )
        }
        val availableNames = discovery.tools.mapTo(linkedSetOf()) { it.name }
        val refreshedAt = System.currentTimeMillis()
        val effectiveTtlMs = discovery.cacheTtlMs?.coerceAtLeast(MIN_CACHE_TTL_MS)
        val enabledTools = if (enableAllDiscovered) {
            availableNames
        } else {
            server.enabledToolNames.intersect(availableNames)
        }
        server.copy(
            tools = discovery.tools,
            enabledToolNames = enabledTools,
            lastRefreshedAt = refreshedAt,
            lastProtocolVersion = discovery.protocolVersion,
            toolsExpireAt = effectiveTtlMs?.let { ttl ->
                if (ttl > Long.MAX_VALUE - refreshedAt) Long.MAX_VALUE else refreshedAt + ttl
            },
            toolsTruncationReason = discovery.truncation,
        )
    }

    suspend fun refresh(serverId: String): McpServerSetting {
        val server = requireNotNull(McpServerRepository.serverById(serverId)) {
            AppStrings.get(R.string.mcp_err_server_not_found, "MCP 服务器不存在")
        }
        val accessToken = McpOAuthManager.resolveAccessToken(server)
        val refreshed = discover(
            server = server,
            bearerToken = accessToken,
            onUnauthorizedRefresh = { rejected -> McpOAuthManager.refreshOnUnauthorized(server, rejected) },
        )
        McpServerRepository.update(refreshed)
        return refreshed
    }
}
