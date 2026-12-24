package io.github.mangi.eta.agent.model.format

/**
 * 将常见终端命令行映射为简短、脱敏的中文意图标签，供工作过程主标题兜底展示。
 *
 * 绝不回显原始命令参数、路径或 Token，避免主界面直接暴露 `rm -rf ...` 等底层指令噪音。
 */
internal object TerminalCommandSemanticFormatter {
    private val WHITESPACE_REGEX = Regex("\\s+")
    private val ENV_PREFIX_REGEX = Regex("^(?:[A-Za-z_][A-Za-z0-9_]*=(?:\"[^\"]*\"|'[^']*'|\\S+)\\s+)+")
    private val CD_PREFIX_REGEX = Regex("^cd\\s+(?:\"[^\"]*\"|'[^']*'|[^;&|]+?)\\s*(?:&&|;)\\s*")
    private val EXECUTABLE_PATH_REGEX = Regex("^(?:\\./|/[^\\s]+/)")

    fun describe(command: String?): String? {
        val core = extractEffectiveCommand(command) ?: return null
        val lower = core.lowercase()
        val firstToken = lower.substringBefore(' ').replace(EXECUTABLE_PATH_REGEX, "")
        val secondToken = lower.substringAfter(' ', "").trim().substringBefore(' ')

        return when {
            firstToken == "git" -> when (secondToken) {
                "status" -> "检查仓库状态"
                "diff" -> "查看代码改动"
                "log", "show" -> "查看提交历史"
                "branch", "checkout", "switch" -> "查看或切换分支"
                "fetch", "pull" -> "拉取远端更新"
                "push" -> "推送代码到远端"
                "commit", "add" -> "暂存或提交改动"
                "clone" -> "克隆代码仓库"
                "rev-parse", "ls-files", "grep" -> "检查仓库信息"
                else -> "执行 Git 操作"
            }
            firstToken in SEARCH_TOOLS -> "搜索文件内容"
            firstToken in FIND_TOOLS -> "查找目录文件"
            firstToken in LIST_TOOLS -> "查看目录结构"
            firstToken in READ_TOOLS -> "查看或处理文件"
            firstToken in BUILD_TOOLS -> "构建或运行测试"
            firstToken in SCRIPT_TOOLS -> "运行脚本"
            firstToken == "sqlite3" -> "查询数据库"
            firstToken == "adb" -> "执行 ADB 命令"
            firstToken in ANDROID_SYS_TOOLS -> "检查或操作 Android 系统"
            firstToken == "rm" || firstToken == "unlink" -> "清理文件"
            firstToken in FILE_OP_TOOLS -> "整理或打包文件"
            firstToken == "curl" || firstToken == "wget" -> "请求网络资源"
            firstToken == "ps" || firstToken == "top" || firstToken == "free" || firstToken == "df" || firstToken == "du" ->
                "查看系统资源状态"
            firstToken == "id" || firstToken == "whoami" || firstToken == "uname" || firstToken == "which" || firstToken == "command" ->
                "检查运行环境"
            firstToken == "chmod" || firstToken == "chown" -> "调整文件权限"
            else -> null
        }
    }

    private fun extractEffectiveCommand(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val line = raw.lineSequence()
            .map(String::trim)
            .firstOrNull { it.isNotEmpty() && !it.startsWith('#') }
            ?: return null
        var current = line.replace(WHITESPACE_REGEX, " ").trim()
        repeat(3) {
            val strippedCd = current.replaceFirst(CD_PREFIX_REGEX, "").trim()
            val strippedEnv = strippedCd.replaceFirst(ENV_PREFIX_REGEX, "").trim()
            if (strippedEnv == current) return@repeat
            current = strippedEnv
        }
        return current.takeIf { it.isNotEmpty() }
    }

    private val SEARCH_TOOLS = setOf("rg", "grep", "egrep", "fgrep", "ag")
    private val FIND_TOOLS = setOf("find", "fd", "locate")
    private val LIST_TOOLS = setOf("ls", "ll", "tree", "stat")
    private val READ_TOOLS = setOf("cat", "head", "tail", "sed", "awk", "wc", "less", "nl", "sort", "uniq", "cut")
    private val BUILD_TOOLS = setOf(
        "gradlew", "gradlew.bat", "gradle", "make", "cmake", "ninja",
        "cargo", "clang", "clang++", "gcc", "g++", "javac", "kotlinc",
        "npm", "pnpm", "yarn", "mvn", "go",
    )
    private val SCRIPT_TOOLS = setOf("python", "python3", "node", "sh", "bash", "ash", "busybox", "perl")
    private val ANDROID_SYS_TOOLS = setOf("pm", "am", "dumpsys", "getprop", "setprop", "settings", "logcat", "wm", "cmd", "input")
    private val FILE_OP_TOOLS = setOf("mkdir", "cp", "mv", "tar", "zip", "unzip", "gzip", "touch", "ln")
}
