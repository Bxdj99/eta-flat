package io.github.mangi.eta.data.update

import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdateManagerTest {

    private class FakeAppUpdateStore(
        override var lastSuccessfulCheckMs: Long = 0L,
        override var dismissedVersionCode: Long = 0L,
        override var dismissedVersionName: String = "",
        override var promptedVersionCode: Long = 0L,
        override var promptedVersionName: String = "",
    ) : AppUpdateStore

    private fun sampleRelease(
        version: String = "4.3.0",
        versionCode: Long = 2026120802L,
    ) = AppLatestRelease(
        version = version,
        url = "https://github.com/Bxdj99/eta-flat/releases/tag/v$version",
        changelog = "测试更新说明",
        versionCode = versionCode,
    )

    @Test
    fun silentCheckSkipsWithinCooldown() = runBlocking {
        var now = 1_000_000L
        var fetchCalls = 0
        val store = FakeAppUpdateStore(lastSuccessfulCheckMs = now - 60_000L)
        val controller = AppUpdateController(
            store = store,
            fetcher = {
                fetchCalls += 1
                sampleRelease()
            },
            clock = { now },
            ioDispatcher = Dispatchers.Unconfined,
        )

        controller.checkSilentlyIfDue("4.2.1", 2026120801L)

        assertEquals(0, fetchCalls)
        assertFalse(controller.stateFlow.value.showBadge)
        assertNull(controller.stateFlow.value.availableRelease)
    }

    @Test
    fun silentCheckFailureSwallowsErrorAndStopsRetryInProcess() = runBlocking {
        var now = 10_000_000L
        var fetchCalls = 0
        val store = FakeAppUpdateStore(lastSuccessfulCheckMs = 0L)
        val controller = AppUpdateController(
            store = store,
            fetcher = {
                fetchCalls += 1
                throw IOException("network down")
            },
            clock = { now },
            ioDispatcher = Dispatchers.Unconfined,
        )

        controller.checkSilentlyIfDue("4.2.1", 2026120801L)
        now += 60_000L
        controller.checkSilentlyIfDue("4.2.1", 2026120801L)

        assertEquals(1, fetchCalls)
        assertEquals(0L, store.lastSuccessfulCheckMs)
        assertFalse(controller.stateFlow.value.showBadge)
    }

    @Test
    fun silentCheckShowsBadgeWhenNewerAndDismissHidesUntilHigherVersion() = runBlocking {
        var now = 100_000_000L
        var latest = sampleRelease(version = "4.3.0", versionCode = 2026120802L)
        val store = FakeAppUpdateStore()
        val controller = AppUpdateController(
            store = store,
            fetcher = { latest },
            clock = { now },
            ioDispatcher = Dispatchers.Unconfined,
        )

        controller.checkSilentlyIfDue("4.2.1", 2026120801L)
        assertTrue(controller.stateFlow.value.showBadge)
        assertEquals("4.3.0", controller.stateFlow.value.availableRelease?.version)
        assertEquals(now, store.lastSuccessfulCheckMs)

        controller.dismissUpdate(latest)
        assertFalse(controller.stateFlow.value.showBadge)
        // 暂不提醒后仍保留 availableRelease 供设置页展示提示与点击弹窗
        assertEquals("4.3.0", controller.stateFlow.value.availableRelease?.version)

        // 手动再查同版本，红点依然保持克制不重复亮起
        now += 1_000L
        val sameResult = controller.checkManually("4.2.1", 2026120801L)
        assertTrue(sameResult is ManualUpdateCheckResult.Available)
        assertFalse(controller.stateFlow.value.showBadge)

        // 若线上发布更高版本，红点重新点亮
        latest = sampleRelease(version = "4.3.1", versionCode = 2026120803L)
        now += 1_000L
        val nextResult = controller.checkManually("4.2.1", 2026120801L)
        assertTrue(nextResult is ManualUpdateCheckResult.Available)
        assertTrue(controller.stateFlow.value.showBadge)
        assertEquals("4.3.1", controller.stateFlow.value.availableRelease?.version)
    }

    @Test
    fun manualCheckUpToDateClearsExistingBadge() = runBlocking {
        var latest = sampleRelease(version = "4.3.0", versionCode = 2026120802L)
        val store = FakeAppUpdateStore()
        val controller = AppUpdateController(
            store = store,
            fetcher = { latest },
            clock = { 10_000L },
            ioDispatcher = Dispatchers.Unconfined,
        )

        controller.checkSilentlyIfDue("4.2.1", 2026120801L)
        assertTrue(controller.stateFlow.value.showBadge)

        latest = sampleRelease(version = "4.2.1", versionCode = 2026120801L)
        val result = controller.checkManually("4.2.1", 2026120801L)
        assertEquals(ManualUpdateCheckResult.UpToDate, result)
        assertFalse(controller.stateFlow.value.showBadge)
        assertFalse(controller.stateFlow.value.showStartupDialog)
        assertNull(controller.stateFlow.value.availableRelease)
    }

    @Test
    fun startupDialogShowsOncePerVersionAndRespectsIgnoreAndHigherVersion() = runBlocking {
        var now = 200_000_000L
        var latest = sampleRelease(version = "4.7.1", versionCode = 2026122002L)
        val store = FakeAppUpdateStore()
        val controller = AppUpdateController(
            store = store,
            fetcher = { latest },
            clock = { now },
            ioDispatcher = Dispatchers.Unconfined,
            cooldownMs = 0L,
        )

        controller.checkSilentlyIfDue("4.7.0", 2026122001L)
        assertTrue(controller.stateFlow.value.showStartupDialog)
        assertTrue(controller.stateFlow.value.showBadge)

        // 弹出一次后标记已提示：不再自动弹，但设置页红点仍保留
        controller.markStartupDialogShown(latest)
        assertFalse(controller.stateFlow.value.showStartupDialog)
        assertTrue(controller.stateFlow.value.showBadge)

        // 新实例模拟下次启动再次检查同版本，不会重复弹窗
        val secondLaunch = AppUpdateController(
            store = store,
            fetcher = { latest },
            clock = { now + 60_000L },
            ioDispatcher = Dispatchers.Unconfined,
            cooldownMs = 0L,
        )
        secondLaunch.checkSilentlyIfDue("4.7.0", 2026122001L)
        assertFalse(secondLaunch.stateFlow.value.showStartupDialog)
        assertTrue(secondLaunch.stateFlow.value.showBadge)

        // 手动检查不触发启动弹窗标志
        secondLaunch.checkManually("4.7.0", 2026122001L)
        assertFalse(secondLaunch.stateFlow.value.showStartupDialog)

        // 忽略此版本后红点与弹窗均静默
        secondLaunch.dismissUpdate(latest)
        assertFalse(secondLaunch.stateFlow.value.showBadge)
        assertFalse(secondLaunch.stateFlow.value.showStartupDialog)

        // 发布更高版本后重新弹窗并亮起红点
        latest = sampleRelease(version = "4.7.2", versionCode = 2026122003L)
        val thirdLaunch = AppUpdateController(
            store = store,
            fetcher = { latest },
            clock = { now + 120_000L },
            ioDispatcher = Dispatchers.Unconfined,
            cooldownMs = 0L,
        )
        thirdLaunch.checkSilentlyIfDue("4.7.0", 2026122001L)
        assertTrue(thirdLaunch.stateFlow.value.showStartupDialog)
        assertTrue(thirdLaunch.stateFlow.value.showBadge)
    }
}
