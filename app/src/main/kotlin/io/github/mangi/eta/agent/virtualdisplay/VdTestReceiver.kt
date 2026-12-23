package io.github.mangi.eta.agent.virtualdisplay

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/**
 * 外部触发口：eta 自己的虚拟屏单独开应用并回报 display_id/帧率。
 *
 * root am broadcast -a io.github.mangi.eta.VD_TEST --es action launch --es package_name com.tencent.mm
 * root am broadcast -a io.github.mangi.eta.VD_TEST --es action open_uri --es package_name com.quark.browser --es uri https://example.com
 * root am broadcast -a io.github.mangi.eta.VD_TEST --es action status
 * root am broadcast -a io.github.mangi.eta.VD_TEST --es action release
 *
 * 结果写外部目录 eta_vd_result.json 并打 Logcat tag EtaVdTest。
 * 仅启动/状态/释放虚拟屏，不改 LSPosed 作用域、不填表单、不提交任何内容。
 */
internal class VdTestReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        Thread {
            val startedAt = SystemClock.elapsedRealtime()
            val result = JSONObject()
            try {
                val appContext = context.applicationContext
                val action = intent.getStringExtra("action")?.trim()?.lowercase() ?: "status"
                val packageName = intent.getStringExtra("package_name")?.trim().orEmpty()
                val uri = intent.getStringExtra("uri")?.trim().orEmpty()
                val waitMs = intent.getIntExtra("wait_ms", 2_500).coerceIn(0, 15_000)
                val sampleMs = intent.getIntExtra("sample_ms", 2_000).coerceIn(0, 10_000)
                result.put("action", action).put("package_name", packageName)
                when (action) {
                    "launch" -> {
                        val launchIntent = appContext.packageManager
                            .getLaunchIntentForPackage(packageName)
                            ?: error("NO_LAUNCH_INTENT:$packageName")
                        val appName = runCatching {
                            val info = appContext.packageManager.getApplicationInfo(packageName, 0)
                            appContext.packageManager.getApplicationLabel(info).toString()
                        }.getOrDefault(packageName)
                        VirtualDisplayController.setStageExpanded(true)
                        val displayId = VirtualDisplayController.launchAppOnVirtualDisplay(
                            appContext, packageName, appName, launchIntent,
                        )
                        result.put("ok", displayId != null)
                            .put("launched_display_id", displayId ?: -1)
                            .put("app_name", appName)
                        if (waitMs > 0) Thread.sleep(waitMs.toLong())
                    }
                    "open_uri" -> {
                        require(uri.isNotBlank()) { "EMPTY_URI" }
                        val viewIntent = Intent(Intent.ACTION_VIEW, Uri.parse(uri)).apply {
                            if (packageName.isNotBlank()) setPackage(packageName)
                        }
                        VirtualDisplayController.setStageExpanded(true)
                        val displayId = VirtualDisplayController.openUriOnVirtualDisplay(
                            appContext, viewIntent, packageName.ifBlank { uri }, packageName,
                        )
                        result.put("ok", displayId != null)
                            .put("launched_display_id", displayId ?: -1)
                            .put("uri", uri)
                        if (waitMs > 0) Thread.sleep(waitMs.toLong())
                    }
                    "release" -> {
                        VirtualDisplayController.release(appContext)
                        result.put("ok", true)
                    }
                    "status" -> result.put("ok", true)
                    else -> result.put("ok", false).put("error", "UNKNOWN_ACTION:$action")
                }
                // 原始帧采样：ImageReader 收到帧的真实速率（非 UI 节流后的预览帧率）。
                if (sampleMs > 0 && action != "release") {
                    val before = VirtualDisplayController.rawFrameCount()
                    val t0 = SystemClock.elapsedRealtime()
                    Thread.sleep(sampleMs.toLong())
                    val after = VirtualDisplayController.rawFrameCount()
                    val elapsed = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)
                    result.put("frame_sample_ms", elapsed)
                        .put("frame_sample_count", after - before)
                        .put("frame_fps", (after - before) * 1000.0 / elapsed)
                }
                result.put("status", statusJson(appContext))
            } catch (e: Throwable) {
                Log.e("EtaVdTest", "failed", e)
                result.put("ok", false).put("error", "${e.javaClass.simpleName}:${e.message}")
                runCatching { result.put("status", statusJson(context.applicationContext)) }
            } finally {
                result.put("elapsed_ms", SystemClock.elapsedRealtime() - startedAt)
                val text = result.toString()
                Log.i("EtaVdTest", text.take(3000))
                runCatching {
                    context.getExternalFilesDir(null)?.let {
                        File(it, "eta_vd_result.json").writeText(text)
                    }
                }
                pending.finish()
            }
        }.start()
    }

    private fun statusJson(context: Context): JSONObject {
        val snapshot = VirtualDisplayController.snapshots.value
        val json = JSONObject()
            .put("active", snapshot.active)
            .put("display_id", snapshot.displayId)
            .put("width", snapshot.width)
            .put("height", snapshot.height)
            .put("app_name", snapshot.appName)
            .put("package_name", snapshot.packageName)
            .put("frame_sequence", snapshot.frameSequence)
            .put("raw_frame_count", VirtualDisplayController.rawFrameCount())
            .put("requested_refresh_rate", snapshot.requestedRefreshRate.toDouble())
        val dm = context.getSystemService(DisplayManager::class.java)
        val main = dm?.getDisplay(android.view.Display.DEFAULT_DISPLAY)
        if (main != null) {
            json.put("main_display_refresh_rate", main.refreshRate.toDouble())
                .put("main_display_mode_fps", main.mode?.refreshRate?.toDouble() ?: 0.0)
        }
        val display = if (snapshot.active) dm?.getDisplay(snapshot.displayId) else null
        if (display != null) {
            json.put("display_present", true)
                .put("display_valid", display.isValid)
                .put("display_name", display.name ?: "")
                .put("display_flags", "0x${Integer.toHexString(display.flags)}")
                .put("display_state", display.state)
                .put("display_refresh_rate", display.refreshRate.toDouble())
                .put("display_mode_fps", display.mode?.refreshRate?.toDouble() ?: 0.0)
                .put("display_mode_width", display.mode?.physicalWidth ?: 0)
                .put("display_mode_height", display.mode?.physicalHeight ?: 0)
            val modes = JSONArray()
            display.supportedModes.forEach { mode ->
                modes.put(
                    JSONObject()
                        .put("width", mode.physicalWidth)
                        .put("height", mode.physicalHeight)
                        .put("fps", mode.refreshRate.toDouble()),
                )
            }
            json.put("display_supported_modes", modes)
        } else {
            json.put("display_present", false)
        }
        return json
    }
}
