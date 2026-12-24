package io.github.mangi.eta.agent.tasklist

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 任务清单快照的契约测试。
 *
 * 重点是两条链路都稳定：
 * 1. `encode` / `decode` —— 内部结构化通道；
 * 2. `fromArgumentsJson` —— 外部模型给的参数 JSON，字段名与状态词无法约束，
 * 必须靠别名兼容 + 丢弃坏项活下来，绝不能抛异常。
 */
class TaskListSnapshotTest {

    private fun snapshot(): TaskListSnapshot = TaskListSnapshot(
        title = "Ship 3B",
        items = listOf(
            TaskListItemSnapshot(id = "a", title = "Parse", status = TaskListItemStatus.COMPLETED),
            TaskListItemSnapshot(
                id = "b",
                title = "Render",
                status = TaskListItemStatus.IN_PROGRESS,
                detail = "progress bar",
            ),
            TaskListItemSnapshot(id = "c", title = "Archive", status = TaskListItemStatus.PENDING),
        ),
    )

    @Test
    fun encodeDecodeRoundTrips() {
        val original = snapshot()
        val encoded = original.encode()
        assertTrue(encoded.isNotBlank())

        val decoded = TaskListSnapshot.decode(encoded)
        assertNotNull(decoded)
        assertEquals(original.title, decoded!!.title)
        assertEquals(original.items.size, decoded.items.size)
        assertEquals(original.items.map { it.id }, decoded.items.map { it.id })
        assertEquals(original.items.map { it.title }, decoded.items.map { it.title })
        assertEquals(original.items.map { it.status }, decoded.items.map { it.status })
        assertEquals(original.items.map { it.detail }, decoded.items.map { it.detail })
        assertEquals(original, decoded)
        assertEquals(TaskListSnapshot.VERSION, decoded.version)
    }

    @Test
    fun fromArgumentsJsonAcceptsItemsStepsAndTasks() {
        val fromItems = TaskListSnapshot.fromArgumentsJson(
            """{"title":"T","items":[{"title":"one","status":"done"}]}""",
        )
        assertEquals("T", fromItems!!.title)
        assertEquals(1, fromItems.items.size)
        assertEquals(TaskListItemStatus.COMPLETED, fromItems.items[0].status)

        val fromSteps = TaskListSnapshot.fromArgumentsJson(
            """{"goal":"G","steps":[{"name":"alpha","state":"running"}]}""",
        )
        assertEquals("G", fromSteps!!.title)
        assertEquals("alpha", fromSteps.items[0].title)
        assertEquals(TaskListItemStatus.IN_PROGRESS, fromSteps.items[0].status)

        val fromTasks = TaskListSnapshot.fromArgumentsJson(
            """{"tasks":[{"content":"beta","status":"error"}]}""",
        )
        assertEquals("beta", fromTasks!!.items[0].title)
        assertEquals(TaskListItemStatus.FAILED, fromTasks.items[0].status)
    }

    @Test
    fun fromArgumentsJsonAcceptsTopLevelArray() {
        val parsed = TaskListSnapshot.fromArgumentsJson(
            """[{"title":"first"},{"title":"second","status":"done"}]""",
        )
        assertNotNull(parsed)
        assertEquals(null, parsed!!.title)
        assertEquals(2, parsed.items.size)
        assertEquals("first", parsed.items[0].title)
        assertEquals(TaskListItemStatus.PENDING, parsed.items[0].status)
        assertEquals(TaskListItemStatus.COMPLETED, parsed.items[1].status)
        // 缺省 id 按序号补齐
        assertEquals("step_1", parsed.items[0].id)
        assertEquals("step_2", parsed.items[1].id)
    }

    @Test
    fun fromArgumentsJsonMapsStatusAliases() {
        fun statusOf(raw: String): TaskListItemStatus? =
            TaskListSnapshot.fromArgumentsJson("""[{"title":"x","status":"$raw"}]""")
                ?.items
                ?.firstOrNull()
                ?.status

        assertEquals(TaskListItemStatus.COMPLETED, statusOf("done"))
        assertEquals(TaskListItemStatus.COMPLETED, statusOf("success"))
        assertEquals(TaskListItemStatus.COMPLETED, statusOf("finished"))
        assertEquals(TaskListItemStatus.IN_PROGRESS, statusOf("running"))
        assertEquals(TaskListItemStatus.IN_PROGRESS, statusOf("active"))
        assertEquals(TaskListItemStatus.IN_PROGRESS, statusOf("doing"))
        assertEquals(TaskListItemStatus.FAILED, statusOf("error"))
        assertEquals(TaskListItemStatus.FAILED, statusOf("cancelled"))
        assertEquals(TaskListItemStatus.PENDING, statusOf("queued"))
        assertEquals(TaskListItemStatus.PENDING, statusOf("whatever"))
        // 大小写与空白都要能吃下
        assertEquals(TaskListItemStatus.IN_PROGRESS, statusOf("  In_Progress  "))
        assertEquals(TaskListItemStatus.COMPLETED, statusOf("DONE"))
    }

    @Test
    fun fromArgumentsJsonReadsAlternateFieldNames() {
        val parsed = TaskListSnapshot.fromArgumentsJson(
            """
            {
              "name": "Alt names",
              "todos": [
                {"id": "x1", "label": "from label", "description": "desc here"},
                {"step": "from step", "note": "note here", "state": "done"}
              ]
            }
            """.trimIndent(),
        )
        assertNotNull(parsed)
        assertEquals("Alt names", parsed!!.title)
        assertEquals(2, parsed.items.size)
        assertEquals("from label", parsed.items[0].title)
        assertEquals("desc here", parsed.items[0].detail)
        assertEquals("x1", parsed.items[0].id)
        assertEquals("from step", parsed.items[1].title)
        assertEquals("note here", parsed.items[1].detail)
        assertEquals(TaskListItemStatus.COMPLETED, parsed.items[1].status)
    }

    @Test
    fun fromArgumentsJsonDropsItemsWithoutTitleAndCapsLength() {
        val parsed = TaskListSnapshot.fromArgumentsJson(
            """
            [
              {"status":"done"},
              {"title":"kept"},
              {"title":"   "}
            ]
            """.trimIndent(),
        )
        assertNotNull(parsed)
        assertEquals(1, parsed!!.items.size)
        assertEquals("kept", parsed.items[0].title)

        val many = (1..40).joinToString(",", prefix = "[", postfix = "]") { """{"title":"t$it"}""" }
        val capped = TaskListSnapshot.fromArgumentsJson(many)
        assertNotNull(capped)
        assertTrue("必须按上限截断", capped!!.items.size <= 24)
        assertEquals(24, capped.items.size)
    }

    @Test
    fun statisticsAreAccurate() {
        val snapshot = snapshot()
        assertEquals(3, snapshot.totalCount)
        assertEquals(1, snapshot.completedCount)
        assertEquals(0, snapshot.failedCount)
        assertEquals("b", snapshot.currentRunningItem?.id)
        assertFalse(snapshot.allCompleted)

        val allDone = TaskListSnapshot(
            items = listOf(
                TaskListItemSnapshot("a", "A", TaskListItemStatus.COMPLETED),
                TaskListItemSnapshot("b", "B", TaskListItemStatus.COMPLETED),
            ),
        )
        assertTrue(allDone.allCompleted)
        assertEquals(2, allDone.completedCount)
        assertNull(allDone.currentRunningItem)

        val withFailure = TaskListSnapshot(
            items = listOf(
                TaskListItemSnapshot("a", "A", TaskListItemStatus.COMPLETED),
                TaskListItemSnapshot("b", "B", TaskListItemStatus.FAILED),
                TaskListItemSnapshot("c", "C", TaskListItemStatus.FAILED),
            ),
        )
        assertEquals(2, withFailure.failedCount)
        assertEquals(1, withFailure.completedCount)
        assertEquals(3, withFailure.totalCount)
        assertFalse("有失败项就不算全部完成", withFailure.allCompleted)
    }

    @Test
    fun emptySnapshotIsNeverAllCompleted() {
        val empty = TaskListSnapshot()
        assertEquals(0, empty.totalCount)
        assertEquals(0, empty.completedCount)
        assertEquals(0, empty.failedCount)
        assertNull(empty.currentRunningItem)
        assertFalse("空清单不能被判定为全部完成", empty.allCompleted)
    }

    @Test
    fun firstRunningItemWinsWhenMultipleAreRunning() {
        val multiple = TaskListSnapshot(
            items = listOf(
                TaskListItemSnapshot("a", "A", TaskListItemStatus.IN_PROGRESS),
                TaskListItemSnapshot("b", "B", TaskListItemStatus.IN_PROGRESS),
            ),
        )
        assertEquals("a", multiple.currentRunningItem?.id)
    }

    @Test
    fun invalidOrEmptyInputReturnsNull() {
        assertNull(TaskListSnapshot.decode(null))
        assertNull(TaskListSnapshot.decode(""))
        assertNull(TaskListSnapshot.decode("   "))
        assertNull(TaskListSnapshot.decode("not json at all"))
        assertNull(TaskListSnapshot.decode("""{"title":"no items"}"""))
        assertNull(TaskListSnapshot.decode("""{"items":[]}"""))

        assertNull(TaskListSnapshot.fromArgumentsJson(null))
        assertNull(TaskListSnapshot.fromArgumentsJson(""))
        assertNull(TaskListSnapshot.fromArgumentsJson("{broken"))
        assertNull(TaskListSnapshot.fromArgumentsJson("""{"items":[]}"""))
        assertNull(TaskListSnapshot.fromArgumentsJson("""{"title":"only title"}"""))
        // 数组里全是无法取标题的元素
        assertNull(TaskListSnapshot.fromArgumentsJson("""[1,2,3]"""))
        assertNull(TaskListSnapshot.fromArgumentsJson("\"just a string\""))
    }

    @Test
    fun decodeFallsBackToArgumentsJsonForNonCanonicalPayloads() {
        // 不是 TaskListSnapshot 的规范结构，但含 items/status 别名 → 走 fromArgumentsJson
        val decoded = TaskListSnapshot.decode(
            """{"items":[{"title":"fallback","status":"running"}]}""",
        )
        assertNotNull(decoded)
        assertEquals(1, decoded!!.items.size)
        assertEquals("fallback", decoded.items[0].title)
        assertEquals(TaskListItemStatus.IN_PROGRESS, decoded.items[0].status)
    }
}
