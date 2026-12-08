package io.github.mangi.eta.agent.plugin.runtime

import io.github.mangi.eta.agent.plugin.js.PluginJsEngine
import io.github.mangi.eta.agent.plugin.js.QuickJsPluginJsEngine
import io.github.mangi.eta.agent.plugin.model.PluginAuthType
import io.github.mangi.eta.agent.plugin.model.PluginManifest
import io.github.mangi.eta.agent.plugin.model.PluginManifestParser
import io.github.mangi.eta.agent.plugin.model.PluginPermission
import io.github.mangi.eta.agent.plugin.model.PluginViewParser
import java.io.File

/**
 * 确定性插件静态与语法校验器，供 `plugin_validate` 工具与导入前检查共用。
 */
internal class PluginValidator(
    private val jsEngine: PluginJsEngine = QuickJsPluginJsEngine,
) {
    data class ValidationResult(
        val ok: Boolean,
        val errors: List<String> = emptyList(),
        val warnings: List<String> = emptyList(),
        val manifest: PluginManifest? = null,
    )

    private data class ForbiddenPattern(
        val regex: Regex,
        val message: String,
    )

    private val forbiddenPatterns = listOf(
        ForbiddenPattern(
            Regex("""\brequire\s*\("""),
            "不支持 Node.js require(...)，请将辅助文件改为 Eta.include(\"相对路径.js\") 或合并进 main.js",
        ),
        ForbiddenPattern(
            Regex("""\bmodule\.exports\b|\bexports\."""),
            "不支持 CommonJS module.exports / exports，请使用 Eta.include(...) 共享全局辅助函数",
        ),
        ForbiddenPattern(
            Regex("""^\s*import\s+[^\(]""", RegexOption.MULTILINE),
            "插件脚本按经典全局脚本执行，不支持 ES module 顶层 import 语句，请改用 Eta.include(...)",
        ),
        ForbiddenPattern(
            Regex("""\bprocess\.(env|argv|cwd|exit|platform)\b"""),
            "不存在 Node.js process 全局对象，请移除 process.* 调用",
        ),
        ForbiddenPattern(
            Regex("""\bBuffer\.(from|alloc|byteLength)\b"""),
            "不存在 Node.js Buffer，请使用标准 JS 字符串、TextEncoder 或普通数组",
        ),
        ForbiddenPattern(
            Regex("""\bfetch\s*\("""),
            "Eta QuickJS 为全同步模型且未内置异步 fetch()，请改用同步接口 Eta.http.request(...) 或 Eta.http.get(...)",
        ),
        ForbiddenPattern(
            Regex("""\b(setTimeout|setInterval|XMLHttpRequest)\b"""),
            "QuickJS 同步插件不支持异步定时器或浏览器 XHR，请使用同步逻辑完成返回",
        ),
    )

    fun validateDirectory(dir: File): ValidationResult {
        if (!dir.exists() || !dir.isDirectory) {
            return ValidationResult(ok = false, errors = listOf("插件目录不存在: ${dir.path}"))
        }
        val manifestFile = File(dir, "manifest.json")
        if (!manifestFile.isFile) {
            return ValidationResult(ok = false, errors = listOf("插件目录缺少 manifest.json"))
        }

        val manifestRaw = runCatching { manifestFile.readText(Charsets.UTF_8) }.getOrElse {
            return ValidationResult(ok = false, errors = listOf("读取 manifest.json 失败: ${it.message}"))
        }
        val parseRes = PluginManifestParser.parse(manifestRaw)
        val errors = parseRes.errors.toMutableList()
        val warnings = parseRes.warnings.toMutableList()
        val manifest = parseRes.manifest
        if (manifest == null) {
            return ValidationResult(ok = false, errors = errors, warnings = warnings)
        }

        val rootCanonical = dir.canonicalFile
        val rootPrefix = rootCanonical.path.let { if (it.endsWith(File.separator)) it else it + File.separator }

        // 检查静态视图文件
        manifest.contributes.panels.forEach { panel ->
            val vp = panel.viewPath ?: return@forEach
            val vf = File(rootCanonical, vp).canonicalFile
            if (!vf.path.startsWith(rootPrefix) || !vf.isFile) {
                errors += "面板 ${panel.id} 指定的视图文件不存在: $vp"
            } else {
                val doc = PluginViewParser.parse(vf.readText(Charsets.UTF_8))
                warnings += doc.warnings.map { "面板 ${panel.id}: $it" }
            }
        }

        // 检查入口脚本及目录下全部 .js 文件
        val entryRel = manifest.entry
        if (entryRel != null) {
            val entryFile = File(rootCanonical, entryRel).canonicalFile
            if (!entryFile.path.startsWith(rootPrefix) || !entryFile.isFile) {
                errors += "manifest.entry 指定的脚本不存在: $entryRel"
            }
        }

        val jsFiles = collectJsFiles(rootCanonical, rootPrefix)
        if (entryRel == null && jsFiles.isNotEmpty()) {
            warnings += "目录中存在 .js 文件但 manifest.json 未声明 entry，脚本不会被执行"
        }

        val combinedCode = StringBuilder()
        jsFiles.forEach { (rel, file) ->
            if (file.length() > PluginHostBridge.MAX_FS_FILE_BYTES) {
                errors += "$rel 超过 512 KiB 大小上限"
                return@forEach
            }
            val code = file.readText(Charsets.UTF_8)
            combinedCode.append('\n').append(code)

            // 1) 静态屏蔽 Node/浏览器不兼容写法
            forbiddenPatterns.forEach { rule ->
                if (rule.regex.containsMatchIn(code)) {
                    errors += "$rel: ${rule.message}"
                }
            }

            // 2) 检查 Eta.include 目标存在性
            Regex("""Eta\.include\s*\(\s*["']([^"']+)["']\s*\)""").findAll(code).forEach { match ->
                val incPath = match.groupValues[1].trim()
                if (!PluginManifestParser.isSafeRelativePath(incPath)) {
                    errors += "$rel: Eta.include 路径不合法: $incPath"
                } else {
                    val target = File(rootCanonical, incPath).canonicalFile
                    if (!target.path.startsWith(rootPrefix) || !target.isFile) {
                        errors += "$rel: Eta.include 引用的文件不存在: $incPath"
                    }
                }
            }

            // 3) 真实 QuickJS 编译语法校验
            if (jsEngine.isNativeAvailable) {
                val syntax = jsEngine.checkSyntax(code, rel)
                if (!syntax.ok) {
                    errors += "$rel JS 语法错误: ${syntax.error}"
                }
            }
        }

        // 4) 权限交叉校验
        val allCode = combinedCode.toString()
        if (allCode.isNotEmpty()) {
            checkPermissionUsage(allCode, manifest, errors, warnings)
        }

        return ValidationResult(
            ok = errors.isEmpty(),
            errors = errors,
            warnings = warnings,
            manifest = manifest,
        )
    }

    private fun checkPermissionUsage(
        code: String,
        manifest: PluginManifest,
        errors: MutableList<String>,
        warnings: MutableList<String>,
    ) {
        if (Regex("""\bEta\.storage\.""").containsMatchIn(code) && PluginPermission.STORAGE !in manifest.permissions) {
            errors += "脚本使用了 Eta.storage.*，但 manifest.permissions 未声明 \"storage\""
        }
        if (Regex("""\bEta\.fs\.""").containsMatchIn(code) && PluginPermission.FS !in manifest.permissions) {
            errors += "脚本使用了 Eta.fs.*，但 manifest.permissions 未声明 \"fs\""
        }
        if (Regex("""\bEta\.tools\.register\b""").containsMatchIn(code) && PluginPermission.TOOLS_REGISTER !in manifest.permissions) {
            errors += "脚本使用了 Eta.tools.register，但 manifest.permissions 未声明 \"tools.register\""
        }
        if (manifest.auth != null && manifest.auth.type != PluginAuthType.NONE && PluginPermission.AUTH !in manifest.permissions) {
            errors += "manifest.json 声明了 auth 鉴权能力，但 permissions 未声明 \"auth\""
        }
        if ((Regex("""\bEta\.auth\.""").containsMatchIn(code) || Regex("""\buseAuth\s*:\s*true\b""").containsMatchIn(code)) &&
            PluginPermission.AUTH !in manifest.permissions
        ) {
            errors += "脚本使用了账号鉴权能力（Eta.auth.* 或 useAuth: true），但 manifest.permissions 未声明 \"auth\""
        }
        if (Regex("""\bEta\.http\.download\b""").containsMatchIn(code) && PluginPermission.FS !in manifest.permissions) {
            errors += "脚本使用了 Eta.http.download，但 manifest.permissions 未声明 \"fs\""
        }
        if (Regex("""\bEta\.http\.""").containsMatchIn(code)) {
            val hasPublic = PluginPermission.NETWORK in manifest.permissions
            val hasLocal = PluginPermission.NETWORK_LOCAL in manifest.permissions
            if (!hasPublic && !hasLocal) {
                errors += "脚本使用了 Eta.http.*，但 manifest.permissions 未声明 \"network\" 或 \"network.local\""
            }
            if (Regex("""(127\.0\.0\.1|localhost|192\.168\.|10\.|0\.0\.0\.0)""").containsMatchIn(code) && !hasLocal) {
                warnings += "检测到脚本可能访问本地/内网地址，若实际请求本机服务需在 permissions 中声明 \"network.local\""
            }
        }
        if (Regex("""\basync\s+function\b|\bawait\b""").containsMatchIn(code)) {
            warnings += "检测到 async/await 关键字：Eta QuickJS 采用全同步阻塞模型，请确认调用链无需 Promise 调度"
        }
    }

    private fun collectJsFiles(root: File, rootPrefix: String): List<Pair<String, File>> {
        val out = mutableListOf<Pair<String, File>>()
        fun walk(dir: File) {
            dir.listFiles()?.sortedBy { it.name }?.forEach { file ->
                if (file.name.startsWith(".")) return@forEach
                val canonical = file.canonicalFile
                if (!canonical.path.startsWith(rootPrefix)) return@forEach
                if (canonical.isDirectory) walk(canonical)
                else if (canonical.isFile && canonical.name.endsWith(".js", ignoreCase = true)) {
                    out += canonical.path.removePrefix(rootPrefix).replace(File.separatorChar, '/') to canonical
                }
            }
        }
        walk(root)
        return out
    }
}
