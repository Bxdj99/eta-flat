package io.github.mangi.eta.agent.scheduler

import android.content.Context
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.data.model.ScheduledTask
import io.github.mangi.eta.data.model.ScheduledTaskDeliveryMode
import io.github.mangi.eta.data.model.ScheduledTaskSchedule
import io.github.mangi.eta.data.model.ScheduledTaskSessionMode
import io.github.mangi.eta.data.model.ScheduledTaskTriggerKind
import io.github.mangi.eta.data.repository.ScheduledTaskRepository
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ScheduledTaskDispatchFixTest {
    private lateinit var context: Context
    private val zone: ZoneId = ZoneId.of("Asia/Shanghai")

    @Before
    fun setUp() {
        EtaDatabase.closeForTests()
        context = RuntimeEnvironment.getApplication()
        ScheduledTaskRepository.init(context)
    }

    @After
    fun tearDown() {
        EtaDatabase.closeForTests()
    }

    @Test
    fun dispatchAdvancementPreventsImmediateDuplicateDueLookupForIntervalTask() = runBlocking {
        val startMs = ZonedDateTime.of(2026, 12, 9, 10, 0, 0, 0, zone).toInstant().toEpochMilli()
        val task = ScheduledTaskRepository.saveTask(
            task = ScheduledTask(
                id = "task-interval-dispatch",
                name = "周期巡检",
                prompt = "检查状态",
                schedule = ScheduledTaskSchedule(kind = ScheduledTaskTriggerKind.INTERVAL, intervalMinutes = 15),
                deliveryMode = ScheduledTaskDeliveryMode.SILENT,
                sessionMode = ScheduledTaskSessionMode.ISOLATED,
            ),
            nowMs = startMs,
            defaultZone = zone,
            rescheduleAlarm = false,
            context = context,
        )

        val fireMs = requireNotNull(task.nextRunAt)
        assertEquals(listOf(task.id), ScheduledTaskRepository.dueTasks(fireMs, context).map { it.id })

        val nextAt = ScheduledTaskRepository.advanceScheduleOnDispatch(
            task = task,
            scheduledForAt = fireMs,
            nowMs = fireMs,
            defaultZone = zone,
            context = context,
        )
        assertEquals(fireMs + 15 * 60_000L, nextAt)
        // 5 秒后主闹钟重新扫描到期任务时，绝不能再次捞出已在运行的同一任务。
        assertTrue(ScheduledTaskRepository.dueTasks(fireMs + 5_000L, context).isEmpty())
        assertEquals(nextAt, ScheduledTaskRepository.nextEnabledTask(context)?.nextRunAt)
    }

    @Test
    fun dispatchAdvancementClearsNextRunAtForOneShotTaskWhileKeepingEnabledUntilCompletion() = runBlocking {
        val baseMs = ZonedDateTime.of(2026, 12, 9, 10, 0, 0, 0, zone).toInstant().toEpochMilli()
        val triggerMs = baseMs + 10 * 60_000L
        val onceTask = ScheduledTaskRepository.saveTask(
            task = ScheduledTask(
                id = "task-once-dispatch",
                name = "一次性提醒",
                prompt = "提醒喝水",
                schedule = ScheduledTaskSchedule(kind = ScheduledTaskTriggerKind.ONCE, triggerAtEpochMs = triggerMs),
                deliveryMode = ScheduledTaskDeliveryMode.ALWAYS,
                sessionMode = ScheduledTaskSessionMode.ISOLATED,
            ),
            nowMs = baseMs,
            defaultZone = zone,
            rescheduleAlarm = false,
            context = context,
        )

        val advanced = ScheduledTaskRepository.advanceScheduleOnDispatch(
            task = onceTask,
            scheduledForAt = triggerMs,
            nowMs = triggerMs,
            defaultZone = zone,
            context = context,
        )
        assertNull(advanced)
        assertTrue(ScheduledTaskRepository.dueTasks(triggerMs + 5_000L, context).isEmpty())
        assertNull(ScheduledTaskRepository.nextEnabledTask(context))
        assertEquals(true, ScheduledTaskRepository.getTask(onceTask.id, context)?.enabled)
    }
}
