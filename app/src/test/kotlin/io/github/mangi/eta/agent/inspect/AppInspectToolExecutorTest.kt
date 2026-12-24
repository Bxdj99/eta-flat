package io.github.mangi.eta.agent.inspect

import io.github.mangi.eta.agent.device.BoundedRootCommandExecutor
import java.io.File
import java.nio.charset.StandardCharsets
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AppInspectToolExecutorTest {
    @Test
    fun executesNativeExtractListWithStdinPayloadAndRedactsSensitiveFields() {
        val context = RuntimeEnvironment.getApplication()
        val fakeBin = File.createTempFile("libeta_inspect", ".so", context.cacheDir).apply {
            deleteOnExit()
        }
        var capturedStdin = ""

        val executor = AppInspectToolExecutor(
            context = context,
            runRootCommand = { cmd, _, _, input ->
                when {
                    cmd.startsWith("pidof -s") -> BoundedRootCommandExecutor.Result(
                        exitCode = 0,
                        stdout = "24680\n",
                        stderr = "",
                        timedOut = false,
                        truncated = false,
                    )
                    else -> {
                        capturedStdin = input?.toString(StandardCharsets.UTF_8).orEmpty()
                        val payload = JSONObject()
                            .put("ok", true)
                            .put("backend", "art_memory_read_only")
                            .put("returned_count", 1)
                            .put("items", JSONArray().put(
                                JSONObject()
                                    .put("title", "帖1")
                                    .put("cover", "https://image.coolapk.com/a.jpg")
                                    .put("token", "leak-me"),
                            ))
                        BoundedRootCommandExecutor.Result(
                            exitCode = 0,
                            stdout = payload.toString(),
                            stderr = "",
                            timedOut = false,
                            truncated = false,
                        )
                    }
                }
            },
            configProvider = { AppInspectConfig(enabled = true, tier = AppInspectTier.STANDARD) },
            rootAvailable = { true },
            activeDisplayId = { 2 },
            binaryFileProvider = { fakeBin },
            profileEnsurer = {
                AppInspectCalibrationProbe.Companion.CalibrationOutcome(
                    ok = true,
                    profile = JSONObject().put("wmg_class_addr", "0x70001000"),
                )
            },
        )

        val resultJson = JSONObject(
            executor.execute(
                JSONObject()
                    .put("action", "extract_list")
                    .put("package_name", "com.coolapk.market")
                    .put("limit", 15),
            ),
        )

        assertTrue(resultJson.getBoolean("ok"))
        assertEquals("com.coolapk.market", resultJson.getString("package_name"))
        assertEquals("standard", resultJson.getString("tier"))
        val item = resultJson.getJSONArray("items").getJSONObject(0)
        assertEquals("https://image.coolapk.com/a.jpg", item.getString("cover"))
        assertEquals("[REDACTED]", item.getString("token"))

        val req = JSONObject(capturedStdin)
        assertEquals("extract_list", req.getString("mode"))
        assertEquals(24680, req.getInt("pid"))
        assertEquals(-1, req.getInt("display_id"))
        assertEquals(15, req.getInt("limit"))
        assertFalse(req.getBoolean("allow_secure"))
    }

    @Test
    fun fallsBackToDumpsysWhenTargetProcessIs32BitOnViewTree() {
        val context = RuntimeEnvironment.getApplication()
        val fakeBin = File.createTempFile("libeta_inspect", ".so", context.cacheDir).apply {
            deleteOnExit()
        }

        val executor = AppInspectToolExecutor(
            context = context,
            runRootCommand = { cmd, _, _, _ ->
                when {
                    cmd.startsWith("pidof -s") -> BoundedRootCommandExecutor.Result(0, "13579\n", "", false, false)
                    cmd == "dumpsys activity top" -> BoundedRootCommandExecutor.Result(
                        0,
                        """
                            ACTIVITY com.legacy.app/.MainActivity 1122 pid=13579
                              View Hierarchy:
                                DecorView@1{abc V.E...... ........ 0,0-1080,2400}
                                  TextView@2{def V.ED..C.. ........ 10,20-100,80 app:id/hello}
                        """.trimIndent(),
                        "",
                        false,
                        false,
                    )
                    else -> BoundedRootCommandExecutor.Result(
                        0,
                        JSONObject().put("ok", false).put("code", "UNSUPPORTED_ARCH").toString(),
                        "",
                        false,
                        false,
                    )
                }
            },
            configProvider = { AppInspectConfig(enabled = true, tier = AppInspectTier.STANDARD) },
            rootAvailable = { true },
            binaryFileProvider = { fakeBin },
            profileEnsurer = {
                AppInspectCalibrationProbe.Companion.CalibrationOutcome(
                    ok = true,
                    profile = JSONObject().put("wmg_class_addr", "0x70001000"),
                )
            },
        )

        val resultJson = JSONObject(
            executor.execute(
                JSONObject()
                    .put("action", "view_tree")
                    .put("package_name", "com.legacy.app"),
            ),
        )

        assertTrue(resultJson.getBoolean("ok"))
        assertEquals("dumpsys_fallback", resultJson.getString("backend"))
        assertEquals(2, resultJson.getInt("node_count"))
    }

    @Test
    fun surfacesNativeErrorCodeAndMessageEvenWhenProcessExitsNonZero() {
        val context = RuntimeEnvironment.getApplication()
        val fakeBin = File.createTempFile("libeta_inspect", ".so", context.cacheDir).apply {
            deleteOnExit()
        }

        val executor = AppInspectToolExecutor(
            context = context,
            runRootCommand = { cmd, _, _, _ ->
                when {
                    cmd.startsWith("pidof -s") -> BoundedRootCommandExecutor.Result(0, "24680\n", "", false, false)
                    else -> BoundedRootCommandExecutor.Result(
                        exitCode = 1,
                        stdout = JSONObject()
                            .put("ok", false)
                            .put("code", "CALIBRATION_PROBE_NOT_FOUND")
                            .put("message", "Probe calibration failed (regions=3, pages=120, hits=1, stage=wmg)")
                            .toString(),
                        stderr = "",
                        timedOut = false,
                        truncated = false,
                    )
                }
            },
            configProvider = { AppInspectConfig(enabled = true, tier = AppInspectTier.STANDARD) },
            rootAvailable = { true },
            binaryFileProvider = { fakeBin },
            profileEnsurer = {
                AppInspectCalibrationProbe.Companion.CalibrationOutcome(
                    ok = true,
                    profile = JSONObject().put("wmg_class_addr", "0x70001000"),
                )
            },
        )

        val resultJson = JSONObject(
            executor.execute(
                JSONObject()
                    .put("action", "extract_list")
                    .put("package_name", "com.coolapk.market"),
            ),
        )

        assertFalse(resultJson.getBoolean("ok"))
        assertEquals("CALIBRATION_PROBE_NOT_FOUND", resultJson.getString("code"))
        assertTrue(resultJson.getString("message").contains("stage=wmg"))
    }

    @Test
    fun usesActiveDisplayIdWhenPackageNameIsOmitted() {
        val context = RuntimeEnvironment.getApplication()
        val fakeBin = File.createTempFile("libeta_inspect", ".so", context.cacheDir).apply {
            deleteOnExit()
        }
        var capturedStdin = ""

        val executor = AppInspectToolExecutor(
            context = context,
            runRootCommand = { cmd, _, _, stdinBytes ->
                when {
                    cmd == "dumpsys window displays" -> BoundedRootCommandExecutor.Result(
                        0,
                        "Display #2 (init=1080x2400):\n  mCurrentFocus=Window{abc u0 com.coolapk.market/com.coolapk.market.view.main.MainActivity}\n",
                        "",
                        false,
                        false,
                    )
                    cmd.startsWith("pidof -s") -> BoundedRootCommandExecutor.Result(0, "24680\n", "", false, false)
                    else -> {
                        capturedStdin = stdinBytes?.toString(StandardCharsets.UTF_8).orEmpty()
                        BoundedRootCommandExecutor.Result(
                            0,
                            JSONObject().put("ok", true).put("items", listOf<Any>()).toString(),
                            "",
                            false,
                            false,
                        )
                    }
                }
            },
            configProvider = { AppInspectConfig(enabled = true, tier = AppInspectTier.STANDARD) },
            rootAvailable = { true },
            activeDisplayId = { 2 },
            binaryFileProvider = { fakeBin },
            profileEnsurer = {
                AppInspectCalibrationProbe.Companion.CalibrationOutcome(
                    ok = true,
                    profile = JSONObject().put("wmg_class_addr", "0x70001000"),
                )
            },
        )

        val resultJson = JSONObject(
            executor.execute(JSONObject().put("action", "extract_list")),
        )

        assertTrue(resultJson.getBoolean("ok"))
        assertEquals("com.coolapk.market", resultJson.getString("package_name"))
        assertEquals(2, JSONObject(capturedStdin).getInt("display_id"))
    }

    @Test
    fun android13FallsBackForViewTreeAndRejectsOtherActionsCleanly() {
        val context = RuntimeEnvironment.getApplication()
        val executor = AppInspectToolExecutor(
            context = context,
            runRootCommand = { cmd, _, _, _ ->
                if (cmd == "dumpsys activity top") {
                    BoundedRootCommandExecutor.Result(
                        0,
                        "TASK com.coolapk.market id=1\n  ACTIVITY com.coolapk.market/.MainActivity\n    View Hierarchy:\n      android.widget.TextView{1234 V.ED..... ... 0,0-100,50 #7f010001 app:id/title}\n",
                        "",
                        false,
                        false,
                    )
                } else {
                    BoundedRootCommandExecutor.Result(1, "", "should not run native", false, false)
                }
            },
            configProvider = { AppInspectConfig(enabled = true, tier = AppInspectTier.ADVANCED) },
            rootAvailable = { true },
            sdkIntProvider = { 33 },
        )

        val viewTree = JSONObject(
            executor.execute(
                JSONObject()
                    .put("action", "view_tree")
                    .put("package_name", "com.coolapk.market"),
            ),
        )
        assertTrue(viewTree.getBoolean("ok"))
        assertTrue(viewTree.optString("fallback_reason").contains("Android 13"))

        val other = JSONObject(
            executor.execute(
                JSONObject()
                    .put("action", "extract_list")
                    .put("package_name", "com.coolapk.market"),
            ),
        )
        assertFalse(other.getBoolean("ok"))
        assertEquals("UNSUPPORTED_ANDROID_VERSION", other.getString("code"))
    }
}
