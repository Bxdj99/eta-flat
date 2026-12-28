package io.github.mangi.eta.agent.tasklist

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

@Immutable
@Serializable
internal enum class TaskListItemStatus {
    PENDING,
    IN_PROGRESS,
    COMPLETED,
    FAILED,
}

@Immutable
@Serializable
internal data class TaskListItemSnapshot(
    val id: String,
    val title: String,
    val status: TaskListItemStatus,
    val detail: String? = null,
)

/**
 * 实时任务清单快照：通过既有的 `ToolResult.command` / `ToolActivityMessageUi.command` 通道传递，
 * 零 IPC 改动、零数据库迁移，同时支持实时底部悬浮进度条与「工作过程」时间线归档。
 */
@Immutable
@Serializable
internal data class TaskListSnapshot(
    val version: Int = VERSION,
    val title: String? = null,
    val items: List<TaskListItemSnapshot> = emptyList(),
) {
    val totalCount: Int get() = items.size
    val completedCount: Int get() = items.count { it.status == TaskListItemStatus.COMPLETED }
    val failedCount: Int get() = items.count { it.status == TaskListItemStatus.FAILED }
    val currentRunningItem: TaskListItemSnapshot?
        get() = items.firstOrNull { it.status == TaskListItemStatus.IN_PROGRESS }
    val allCompleted: Boolean
        get() = items.isNotEmpty() && items.all { it.status == TaskListItemStatus.COMPLETED }

    fun encode(): String = json.encodeToString(this)

    companion object {
        const val VERSION = 1
        private const val MAX_ITEMS = 24

        private val json = Json {
            ignoreUnknownKeys = true
            isLenient = true
            encodeDefaults = true
            coerceInputValues = true
        }

        fun decode(raw: String?): TaskListSnapshot? {
            val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val decoded = runCatching { json.decodeFromString<TaskListSnapshot>(trimmed) }.getOrNull()
            if (decoded != null && decoded.items.isNotEmpty()) {
                return decoded
            }
            return fromArgumentsJson(trimmed)
        }

        fun fromArgumentsJson(rawArgs: String?): TaskListSnapshot? {
            val trimmed = rawArgs?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val root = runCatching { json.parseToJsonElement(trimmed) }.getOrNull() ?: return null
            val title: String?
            val array: JsonArray
            when (root) {
                is JsonArray -> {
                    title = null
                    array = root
                }
                is JsonObject -> {
                    title = root.str("title", "name", "goal")
                    array = listOf("items", "steps", "tasks", "todos", "subtasks")
                        .firstNotNullOfOrNull { key -> root[key] as? JsonArray }
                        ?: (root.values.firstOrNull { it is JsonArray } as? JsonArray)
                        ?: return null
                }
                else -> return null
            }

            val parsedItems = array.mapIndexedNotNull { index, elem ->
                val obj = elem as? JsonObject ?: return@mapIndexedNotNull null
                val itemTitle = obj.str("title", "name", "label", "content", "step")
                    ?: return@mapIndexedNotNull null
                val itemId = obj.str("id") ?: "step_${index + 1}"
                val status = parseStatus(obj.str("status", "state"))
                val detail = obj.str("detail", "description", "note", "summary")
                TaskListItemSnapshot(
                    id = itemId,
                    title = itemTitle,
                    status = status,
                    detail = detail,
                )
            }.take(MAX_ITEMS)

            if (parsedItems.isEmpty()) return null
            return TaskListSnapshot(
                version = VERSION,
                title = title,
                items = parsedItems,
            )
        }

        private fun parseStatus(raw: String?): TaskListItemStatus = when (raw?.trim()?.lowercase()) {
            "in_progress", "running", "active", "working", "doing" -> TaskListItemStatus.IN_PROGRESS
            "completed", "done", "success", "succeeded", "finished" -> TaskListItemStatus.COMPLETED
            "failed", "error", "cancelled", "canceled" -> TaskListItemStatus.FAILED
            else -> TaskListItemStatus.PENDING
        }

        private fun JsonObject.str(vararg keys: String): String? =
            keys.firstNotNullOfOrNull { key ->
                (this[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            }
    }
}
