package io.github.mangi.eta.agent.terminal

import io.github.mangi.eta.agent.terminal.linux.LinuxEnvironmentPaths
import io.github.mangi.eta.core.AgentLogger
import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TerminalDefaultEnvironmentTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun omitsEnvironmentRoutesLinuxGuestPathsAndLinuxProjectsToLinuxWhileRespectingExplicitAndroid() {
        val rootfs = tempFolder.newFolder("rootfs")
        File(rootfs, LinuxEnvironmentPaths.READY_MARKER).writeText("ok")
        val logger = object : AgentLogger {
            override fun debug(message: () -> String) = Unit
            override fun info(message: String) = Unit
            override fun warn(message: String) = Unit
            override fun error(message: String, throwable: Throwable?) = Unit
        }
        val projectController = RootShellTerminalController(
            logger = logger,
            executionContext = TerminalExecutionContext(
                linuxEnvironment = TerminalEnvironment.ALPINE,
                linuxRootfsPath = rootfs.absolutePath,
                projectLinuxCwd = "/workspace/eta-flat",
            ),
        )
        assertEquals(TerminalEnvironment.ALPINE, projectController.resolveDefaultEnvironment(null, null))
        assertEquals(TerminalEnvironment.ALPINE, projectController.resolveDefaultEnvironment(null, "src/Main.kt"))
        assertEquals(TerminalEnvironment.ALPINE, projectController.resolveDefaultEnvironment(null, "/workspace/a.kt"))
        assertEquals(TerminalEnvironment.ANDROID, projectController.resolveDefaultEnvironment(null, "/data/data/io.github.mangi.eta/files"))
        assertEquals(TerminalEnvironment.ANDROID, projectController.resolveDefaultEnvironment("android", "/workspace/a.kt"))

        val noProjectController = RootShellTerminalController(
            logger = logger,
            executionContext = TerminalExecutionContext(
                linuxEnvironment = TerminalEnvironment.ALPINE,
                linuxRootfsPath = rootfs.absolutePath,
            ),
        )
        assertEquals(TerminalEnvironment.ANDROID, noProjectController.resolveDefaultEnvironment(null, null))
        assertEquals(TerminalEnvironment.ALPINE, noProjectController.resolveDefaultEnvironment(null, "/workspace/demo"))
        assertEquals(TerminalEnvironment.ALPINE, noProjectController.resolveDefaultEnvironment(null, "/root/.profile"))
        assertEquals(TerminalEnvironment.ANDROID, noProjectController.resolveDefaultEnvironment("android", "/root/.profile"))

        val notReadyController = RootShellTerminalController(
            logger = logger,
            executionContext = TerminalExecutionContext(
                linuxEnvironment = TerminalEnvironment.ALPINE,
                linuxRootfsPath = File(tempFolder.root, "missing-rootfs").absolutePath,
                projectLinuxCwd = "/workspace/eta-flat",
            ),
        )
        assertEquals(TerminalEnvironment.ANDROID, notReadyController.resolveDefaultEnvironment(null, "/workspace/demo"))
    }

    @Test
    fun executeToolAcceptsLinuxEnvironmentWithoutWireNameRoundTripError() {
        val logger = object : AgentLogger {
            override fun debug(message: () -> String) = Unit
            override fun info(message: String) = Unit
            override fun warn(message: String) = Unit
            override fun error(message: String, throwable: Throwable?) = Unit
        }
        val controller = RootShellTerminalController(
            logger = logger,
            executionContext = TerminalExecutionContext(
                linuxEnvironment = TerminalEnvironment.DEBIAN,
                linuxRootfsPath = File(tempFolder.root, "missing-rootfs").absolutePath,
            ),
            rootAvailable = { true },
        )

        val openRes = JSONObject(
            controller.executeTool(
                "terminal",
                JSONObject().put("action", "open").put("environment", "linux"),
            ),
        )
        assertFalse(openRes.optBoolean("ok"))
        assertEquals("LINUX_ENVIRONMENT_NOT_READY", openRes.optString("code"))

        val execRes = JSONObject(
            controller.executeTool(
                "terminal",
                JSONObject()
                    .put("action", "exec")
                    .put("environment", "linux")
                    .put("command", "echo ok"),
            ),
        )
        assertFalse(execRes.optBoolean("ok"))
        assertEquals("LINUX_ENVIRONMENT_NOT_READY", execRes.optString("code"))

        val daemonRes = JSONObject(
            controller.executeTool(
                "terminal_daemon",
                JSONObject()
                    .put("action", "start")
                    .put("environment", "linux")
                    .put("command", "sleep 1"),
            ),
        )
        assertFalse(daemonRes.optBoolean("ok"))
        assertEquals("DAEMON_UNAVAILABLE", daemonRes.optString("code"))

        val invalid = runCatching {
            controller.executeTool(
                "terminal",
                JSONObject()
                    .put("action", "exec")
                    .put("environment", "ubuntu")
                    .put("command", "echo bad"),
            )
        }.exceptionOrNull()
        assertTrue(invalid is IllegalArgumentException)
        assertTrue(invalid?.message.orEmpty().contains("android/linux"))
    }
}
