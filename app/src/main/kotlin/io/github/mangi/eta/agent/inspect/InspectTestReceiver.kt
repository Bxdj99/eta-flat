package io.github.mangi.eta.agent.inspect

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import io.github.mangi.eta.agent.device.BoundedRootCommandExecutor
import io.github.mangi.eta.core.AndroidAgentLogger
import java.io.File
import org.json.JSONObject

/** 外部调用口：root am broadcast -a io.github.mangi.eta.INSPECT_TEST --es action webview_dom --es package_name alook.browser
 * 结果写外部目录 eta_inspect_result.json。仅透视动作，form 拒密码不提交。 */
internal class InspectTestReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        Thread {
            try {
                val args = JSONObject()
                    .put("action", intent.getStringExtra("action") ?: "content_snapshot")
                    .put("package_name", intent.getStringExtra("package_name") ?: "")
                    .put("query", intent.getStringExtra("query") ?: "")
                    .put("display_id", intent.getIntExtra("display_id", -1))
                    .put("max_scrolls", intent.getIntExtra("max_scrolls", 3))
                    .put("pid", intent.getIntExtra("pid", 0))
                val root = BoundedRootCommandExecutor(AndroidAgentLogger)
                val exec = AppInspectToolExecutor(context.applicationContext, root::execute)
                val result = exec.execute(args)
                Log.i("EtaInspectTest", result.take(2000))
                context.getExternalFilesDir(null)?.let {
                    File(it, "eta_inspect_result.json").writeText(result)
                }
            } catch (e: Throwable) {
                Log.e("EtaInspectTest", "failed", e)
            } finally { pending.finish() }
        }.start()
    }
}
