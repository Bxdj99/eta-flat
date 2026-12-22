package io.github.mangi.eta.agent.inspect

import android.content.Context
import android.os.Build
import io.github.mangi.eta.agent.device.BoundedRootCommandExecutor
import io.github.mangi.eta.agent.device.RootAccess
import io.github.mangi.eta.config.Prefs
import java.io.File
import java.nio.charset.StandardCharsets
import org.json.JSONArray
import org.json.JSONObject

internal class AppInspectToolExecutor(
    private val context: Context,
    private val runRootCommand: (String, Long, Int, ByteArray?) -> BoundedRootCommandExecutor.Result,
    private val configProvider: () -> AppInspectConfig = {
        AppInspectConfig.fromPreferences(Prefs.localAgentPreferences())
    },
    private val rootAvailable: () -> Boolean = { RootAccess.isGranted },
    private val activeDisplayId: () -> Int = { 0 },
    private val binaryFileProvider: () -> File? = {
        File(context.applicationInfo.nativeLibraryDir, BINARY_NAME)
    },
    private val profileEnsurer: (File) -> AppInspectCalibrationProbe.Companion.CalibrationOutcome = { binary ->
        AppInspectCalibrationProbe.ensureProfile(context, binary, runRootCommand)
    },
    private val sdkIntProvider: () -> Int = { Build.VERSION.SDK_INT },
) {
    fun execute(args: JSONObject): String {
        val fusionAction = args.optString("action").trim()
        if (fusionAction in FUSION_ACTIONS) return executeFusion(fusionAction, args)
        return executeNative(args)
    }

    // Content Graph fusion (ported concept from Muse Agent): view_tree + extract_list
    // merged into unified text nodes with page-state classification and text find.
    private fun executeFusion(action: String, args: JSONObject): String {
        val treeArgs = JSONObject(args.toString()).put("action", "view_tree")
        val tree = runCatching { JSONObject(executeNative(treeArgs)) }.getOrNull()
            ?: return errorJson("INSPECT_PARSE_ERROR", "content fusion: view_tree parse failed")
        if (!tree.optBoolean("ok", false)) return tree.toString()
        val listArgs = JSONObject(args.toString()).put("action", "extract_list")
        val list = runCatching { JSONObject(executeNative(listArgs)) }.getOrNull()
        val texts = LinkedHashSet<String>()
        collectTexts(tree, texts); if (list != null) collectTexts(list, texts)
        val nodes = JSONArray(); texts.take(300).forEach { nodes.put(JSONObject().put("text", it)) }
        val joined = texts.joinToString(" ")
        val pageState = when {
            listOf("登录", "验证码", "密码").any { joined.contains(it) } -> "login"
            listOf("加载中", "请稍候").any { joined.contains(it) } -> "loading"
            listOf("网络错误", "加载失败", "重试").any { joined.contains(it) } -> "error"
            texts.isEmpty() -> "empty"
            else -> "content"
        }
        val out = JSONObject().put("ok", true).put("action", action)
            .put("package_name", tree.optString("package_name"))
            .put("page_state", pageState).put("node_count", texts.size).put("nodes", nodes)
            .put("coverage", JSONObject().put("view_tree", "ok")
                .put("extract_list", if (list?.optBoolean("ok", false) == true) "ok" else "unavailable"))
        when (action) {
            "adapter_data" -> out.put("source", "extract_list_alias").put("items", list?.optJSONArray("items") ?: nodes)
            "webview_dom" -> out.put("source", "a11y_virtual").put("dom_source", "a11y_virtual")
                .put("note", "no scoped bridge in eta; virtual DOM from live view tree, not real DOM")
            "ocr_snapshot" -> out.put("source", "unavailable").put("ocr_engine", "none")
                .put("note", "ML Kit not bundled in eta; content nodes from live tree instead")
            "content_collect" -> out.put("collected", nodes).put("stop_reason", "single_snapshot_no_scroll_control")
            "form_snapshot" -> {
                val fields = JSONArray()
                texts.filter { it.contains("输入") || it.contains("搜索") || it.contains("账号") || it.contains("密码") }
                    .forEach { fields.put(JSONObject().put("label", it).put("is_password", it.contains("密码"))) }
                out.put("fields", fields)
            }
            "form_fill" -> {
                val req = args.optJSONArray("fields")
                var refused = 0
                if (req != null) for (i in 0 until req.length()) {
                    val label = req.optJSONObject(i)?.optString("label").orEmpty()
                    if (label.contains("密码") || label.contains("password", true)) refused++
                }
                out.put("filled", 0).put("refused_password", refused).put("submitted", false)
                    .put("note", "eta executor has no input injection here; never auto-submits, passwords refused")
            }
            "live_snapshot" -> out.put("batch", JSONObject().put("view_tree_ok", true)
                .put("extract_list_ok", list?.optBoolean("ok", false) == true))
        }
        if (action == "content_find") {
            val q = args.optString("query").trim()
            val hits = JSONArray(); texts.filter { q.isEmpty() || it.contains(q) }.take(50).forEach { hits.put(it) }
            out.put("query", q).put("hits", hits).put("hit_count", hits.length())
        }
        return out.toString()
    }

    private fun collectTexts(value: Any?, out: MutableSet<String>) {
        when (value) {
            is JSONObject -> value.keys().forEach { k ->
                val v = value.opt(k)
                if (k in TEXT_KEYS && v is String && v.isNotBlank()) out.add(v.trim())
                collectTexts(v, out)
            }
            is JSONArray -> for (i in 0 until value.length()) collectTexts(value.opt(i), out)
        }
    }

    private fun executeNative(args: JSONObject): String {
        val action = args.optString("action").trim()
        if (action !in AppInspectPolicy.ALL_ACTIONS) {
            return errorJson("INVALID_ARGUMENT", "不支持的透视动作：${action.ifEmpty { "<empty>" }}")
        }
        val config = configProvider()
        val explicitPkg = args.optString("package_name").trim()
        val displayId = when {
            args.has("display_id") -> args.optInt("display_id", -1)
            explicitPkg.isNotEmpty() -> -1
            else -> activeDisplayId()
        }
        if (explicitPkg.isNotEmpty() && !AppInspectDumpsysFallback.isValidPackageName(explicitPkg)) {
            return errorJson("INVALID_ARGUMENT", "package_name 格式无效：$explicitPkg")
        }

        // 先按非包名维度做基础开关/Root/档位拦截，避免未开启或无 Root 时触发任何命令。
        when (val preDecision = AppInspectPolicy.evaluateAction(config, rootAvailable(), action, explicitPkg.ifEmpty { null })) {
            is AppInspectPolicy.Decision.Reject -> return errorJson(preDecision.code, preDecision.message)
            AppInspectPolicy.Decision.Allow -> Unit
        }

        val targetPackage = explicitPkg.ifEmpty {
            detectForegroundPackage(displayId)
                ?: return errorJson("FOREGROUND_APP_UNKNOWN", "未能识别显示屏 #$displayId 的前台应用包名，请显式传 package_name")
        }

        when (val pkgDecision = AppInspectPolicy.evaluateAction(config, rootAvailable(), action, targetPackage)) {
            is AppInspectPolicy.Decision.Reject -> return errorJson(pkgDecision.code, pkgDecision.message)
            AppInspectPolicy.Decision.Allow -> Unit
        }

        // 纯 JVM 单测中 Build.VERSION.SDK_INT 为 0，因此仅对真实 Android 13 及以下（1..33）触发降级。
        val sdkInt = sdkIntProvider()
        if (sdkInt in 1 until Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            return if (action == "view_tree") {
                runDumpsysViewTreeFallback(
                    targetPackage,
                    args,
                    "当前系统为 Android 13（API $sdkInt），原生 ART 透视仅支持 Android 14+，已回落 dumpsys 视图树",
                )
            } else {
                errorJson(
                    "UNSUPPORTED_ANDROID_VERSION",
                    "应用运行时原生透视引擎仅支持 Android 14 及以上系统（当前 API $sdkInt）",
                )
            }
        }

        val binary = binaryFileProvider()?.takeIf { it.isFile }
            ?: return if (action == "view_tree") {
                runDumpsysViewTreeFallback(targetPackage, args, "原生透视引擎不可用，已回落 dumpsys 视图树")
            } else {
                errorJson("BINARY_MISSING", "未找到原生透视引擎 $BINARY_NAME")
            }

        val pid = resolvePid(targetPackage)
            ?: return errorJson("PROCESS_NOT_RUNNING", "目标应用 $targetPackage 当前未运行或未取得 PID")

        val calibration = profileEnsurer(binary)
        if (!calibration.ok || (calibration.profileFile == null && calibration.profile == null)) {
            return if (action == "view_tree") {
                runDumpsysViewTreeFallback(
                    targetPackage,
                    args,
                    "ART 自校准未就绪（${calibration.errorCode}），已回落 dumpsys 视图树",
                )
            } else {
                errorJson(
                    calibration.errorCode.ifBlank { "CALIBRATION_FAILED" },
                    calibration.message.ifBlank { "ART 运行时自校准失败" },
                )
            }
        }

        val request = buildNativeRequest(action, pid, displayId, args, config, calibration)
        val cmd = AppInspectCalibrationProbe.shellSingleQuote(binary.absolutePath)
        val result = runRootCommand(
            cmd,
            NATIVE_TIMEOUT_MS,
            MAX_OUTPUT_BYTES,
            request.toString().toByteArray(StandardCharsets.UTF_8),
        )
        val parsed = runCatching { JSONObject(result.stdout.trim()) }.getOrNull()
        if (parsed != null && !parsed.optBoolean("ok", false)) {
            val code = parsed.optString("code", "INSPECT_FAILED")
            if (action == "view_tree" && code in FALLBACK_ERROR_CODES) {
                return runDumpsysViewTreeFallback(
                    targetPackage,
                    args,
                    "进程 $targetPackage 为受限/32位架构（$code），已自动回落 dumpsys 视图树",
                )
            }
            return parsed.toString()
        }
        if (!result.ok) {
            return if (action == "view_tree") {
                runDumpsysViewTreeFallback(
                    targetPackage,
                    args,
                    "原生透视命令失败（${result.errorCode.ifBlank { "exit=${result.exitCode}" }}），已回落 dumpsys",
                )
            } else {
                errorJson(
                    result.errorCode.ifBlank { "INSPECT_EXEC_FAILED" },
                    result.stderr.ifBlank { "透视命令执行失败（exit=${result.exitCode}）" },
                )
            }
        }

        if (parsed == null) {
            return errorJson("INSPECT_PARSE_ERROR", "透视引擎返回了无法解析的 JSON 输出")
        }

        parsed.put("package_name", targetPackage)
        parsed.put("tier", config.effectiveTier.wireValue)
        if (result.truncated) parsed.put("output_truncated", true)
        return AppInspectPolicy.redactJson(parsed, config.effectiveRedactSensitiveFields).toString()
    }

    private fun buildNativeRequest(
        action: String,
        pid: Int,
        displayId: Int,
        args: JSONObject,
        config: AppInspectConfig,
        calibration: AppInspectCalibrationProbe.Companion.CalibrationOutcome,
    ): JSONObject {
        val req = JSONObject()
            .put("mode", action)
            .put("pid", pid)
            .put("display_id", displayId)
            .put("allow_secure", config.effectiveAllowSecureWindow)
            .put("redact_sensitive", config.effectiveRedactSensitiveFields)

        if (calibration.profile != null) {
            req.put("profile", calibration.profile)
        } else if (calibration.profileFile != null) {
            req.put("profile_path", calibration.profileFile.absolutePath)
        }

        args.optString("target_ref").trim().takeIf { it.isNotEmpty() }?.let { req.put("target_ref", it) }
        args.optString("class_query").trim().takeIf { it.isNotEmpty() }?.let { req.put("class_query", it) }
        args.optString("query").trim().takeIf { it.isNotEmpty() }?.let { req.put("query", it) }
        if (args.has("include_gone")) req.put("include_gone", args.optBoolean("include_gone", false))
        if (args.has("offset")) req.put("offset", args.optInt("offset", 0))
        if (args.has("limit")) req.put("limit", args.optInt("limit", 20))
        if (args.has("max_depth")) req.put("max_depth", args.optInt("max_depth", 2))
        if (args.has("max_nodes")) req.put("max_nodes", args.optInt("max_nodes", 120))
        return req
    }

    private fun detectForegroundPackage(displayId: Int): String? {
        val windowRes = runRootCommand("dumpsys window displays", 3_000L, 128 * 1024, null)
        if (windowRes.ok) {
            AppInspectDumpsysFallback.parseForegroundPackage(windowRes.stdout, displayId)?.let { return it }
        }
        val actRes = runRootCommand("dumpsys activity activities", 3_000L, 128 * 1024, null)
        if (actRes.ok) {
            AppInspectDumpsysFallback.parseForegroundPackage(actRes.stdout, displayId)?.let { return it }
        }
        return null
    }

    private fun resolvePid(packageName: String): Int? {
        val quoted = AppInspectCalibrationProbe.shellSingleQuote(packageName)
        val res = runRootCommand("pidof -s $quoted", 2_000L, 4 * 1024, null)
        if (!res.ok) return null
        return res.stdout.trim().split(Regex("\\s+")).firstNotNullOfOrNull { it.toIntOrNull() }
            ?.takeIf { it > 0 }
    }

    private fun runDumpsysViewTreeFallback(
        packageName: String,
        args: JSONObject,
        reason: String,
    ): String {
        val res = runRootCommand("dumpsys activity top", 4_000L, 256 * 1024, null)
        if (!res.ok) {
            return errorJson(
                res.errorCode.ifBlank { "DUMPSYS_FAILED" },
                res.stderr.ifBlank { "dumpsys activity top 执行失败" },
            )
        }
        val maxNodes = args.optInt("max_nodes", 120)
        val query = args.optString("query", "")
        val parsed = AppInspectDumpsysFallback.parseTopViewHierarchy(res.stdout, maxNodes, query)
        if (parsed.optString("package_name").isBlank()) {
            parsed.put("package_name", packageName)
        }
        parsed.put("fallback_reason", reason)
        return parsed.toString()
    }

    private fun errorJson(code: String, message: String): String =
        JSONObject()
            .put("ok", false)
            .put("code", code)
            .put("message", message)
            .toString()

    companion object {
        const val BINARY_NAME = "libeta_inspect.so"
        private val FUSION_ACTIONS = setOf("content_snapshot", "content_find", "page_state", "content_collect", "form_snapshot", "form_fill", "webview_dom", "ocr_snapshot", "adapter_data", "live_snapshot")
        private val TEXT_KEYS = setOf("text", "label", "desc", "contentDescription", "title", "name")
        private const val NATIVE_TIMEOUT_MS = 6_500L
        private const val MAX_OUTPUT_BYTES = 256 * 1024
        private val FALLBACK_ERROR_CODES = setOf("UNSUPPORTED_ARCH", "PROFILE_REQUIRED", "CALIBRATION_FAILED")
    }
}
