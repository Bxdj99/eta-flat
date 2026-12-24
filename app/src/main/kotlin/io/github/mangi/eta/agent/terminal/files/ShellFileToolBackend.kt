package io.github.mangi.eta.agent.terminal.files

import java.io.File
import java.security.MessageDigest
import io.github.mangi.eta.agent.terminal.OneShotShellResult
import io.github.mangi.eta.agent.terminal.SHELL_STDIN_FAILED_EXIT_CODE
import io.github.mangi.eta.agent.terminal.shellQuote

/** 文件操作在所选命名空间内执行，Linux 的链接不能交给 Android 宿主解析。 */
internal class ShellFileToolBackend(
    override val environment: String,
    override val identity: String,
    private val cwd: String,
    private val home: String,
    private val ensureActive: () -> Unit = {},
    private val execute: (command: String, stdin: ByteArray?, maxOutputBytes: Int) -> OneShotShellResult,
) : FileToolBackend {
    override fun checkActive() = ensureActive()

    override fun resolve(path: String): String {
        checkActive()
        if ('\u0000' in path || path.length > 4096) fail("INVALID_PATH", "文件路径无效或过长")
        val raw = path.ifEmpty { cwd }
        val absolute = when {
            raw == "~" -> home
            raw.startsWith("~/") -> "$home/${raw.removePrefix("~/")}"
            raw.startsWith('/') -> raw
            else -> "$cwd/$raw"
        }
        // 先让目标命名空间解析链接；提前折叠 link/.. 会改变内核实际访问的目录。
        val result = run("readlink -f -- ${shellQuote(absolute)}", maxOutputBytes = 8192, allowFailure = true)
        return if (result.exitCode == 0) {
            decode(result.output).removeSuffix("\n").takeIf { it.startsWith('/') }
                ?: fail("FILE_METADATA_INVALID", "系统返回的规范路径无效")
        } else absolute
    }

    override fun stat(path: String): FileToolStat {
        val result = run(statScript(shellQuote(path)), maxOutputBytes = MAX_STAT_BYTES)
        return parseStat(path, decode(result.output))
    }

    private fun statScript(quotedPath: String): String {
        val format = shellQuote("%s\n%d:%i:%s:%Y:%Z:%y:%z")
        return """
            if [ -L $quotedPath ]; then printf 'symlink\n'
            elif [ -f $quotedPath ]; then printf 'file\n'
            elif [ -d $quotedPath ]; then printf 'directory\n'
            elif [ -e $quotedPath ]; then printf 'other\n'
            else exit 41; fi
            LC_ALL=C stat -c $format -- $quotedPath
        """.trimIndent()
    }

    private fun parseStat(path: String, output: String): FileToolStat {
        val fields = output.split('\n', limit = 3)
        val kind = FileToolKind.entries.firstOrNull { it.wireName == fields.firstOrNull() }
            ?: fail("FILE_METADATA_INVALID", "无法识别系统返回的文件类型")
        val size = fields.getOrNull(1)?.toLongOrNull()
            ?: fail("FILE_METADATA_INVALID", "无法识别系统返回的文件大小")
        val metadata = fields.getOrNull(2)?.trimEnd('\n').orEmpty()
        val versionFields = metadata.split(':', limit = 6)
        if (size < 0 || versionFields.size != 6 ||
            versionFields.take(2).any { !it.matches(Regex("[0-9]+")) } ||
            versionFields[2].toLongOrNull() != size ||
            versionFields[3].toLongOrNull() == null || versionFields[4].toLongOrNull() == null ||
            versionFields[5].isBlank() || '?' in metadata || '%' in metadata || '\n' in metadata
        ) fail("FILE_METADATA_INVALID", "系统返回的文件版本信息无效")
        return FileToolStat(path, File(path).name.ifEmpty { "/" }, kind, size, digest(metadata.toByteArray()))
    }

    override fun readBytes(path: String, offset: Long, limit: Int): ByteArray {
        if (offset < 0 || limit !in 1..MAX_READ_BYTES) fail("INVALID_ARGUMENT", "读取范围超出限制")
        val blockOffset = offset / BLOCK_BYTES
        val prefix = (offset % BLOCK_BYTES).toInt()
        val blocks = (prefix + limit + BLOCK_BYTES - 1) / BLOCK_BYTES
        val quoted = shellQuote(path)
        val result = run(
            "[ -f $quoted ] || exit 42; [ -r $quoted ] || exit 43; " +
                "dd if=$quoted bs=$BLOCK_BYTES skip=$blockOffset count=$blocks",
            maxOutputBytes = blocks * BLOCK_BYTES,
        )
        val from = prefix.coerceAtMost(result.output.size)
        return result.output.copyOfRange(from, (from + limit).coerceAtMost(result.output.size))
    }

    /**
     * 在单次 Shell / chroot 调用内完成 resolve + 前置 stat + 窗口 dd 读取 + 后置 stat，
     * 帧格式：[resolved_utf8] 0x00 [before_stat_utf8] 0x00 [raw_dd_bytes] 0x00 [after_stat_utf8]。
     * 因 stat 元数据不含 NUL，按前两个 NUL 与末尾最后一个 NUL 切分可 100% 保证二进制安全。
     */
    override fun readWindowSnapshot(
        path: String,
        offset: Long,
        limit: Int,
        expectedRevision: String?,
    ): FileToolReadSnapshot {
        checkActive()
        if ('\u0000' in path || path.length > 4096) fail("INVALID_PATH", "文件路径无效或过长")
        if (offset < 0 || limit !in 1..MAX_READ_BYTES) fail("INVALID_ARGUMENT", "读取范围超出限制")
        val raw = path.ifEmpty { cwd }
        val absolute = when {
            raw == "~" -> home
            raw.startsWith("~/") -> "$home/${raw.removePrefix("~/")}"
            raw.startsWith('/') -> raw
            else -> "$cwd/$raw"
        }
        val quotedAbs = shellQuote(absolute)
        val blockOffset = offset / BLOCK_BYTES
        val prefix = (offset % BLOCK_BYTES).toInt()
        val blocks = (prefix + limit + BLOCK_BYTES - 1) / BLOCK_BYTES
        val script = buildString {
            append("eta_stat() {\n")
            append(statScript("\"${'$'}1\""))
            append("\n}\n")
            append("eta_p=$(readlink -f -- ").append(quotedAbs).append(" 2>/dev/null)\n")
            append("eta_rc=${'$'}?\n")
            append("if [ \"${'$'}eta_rc\" -ne 0 ] && [ \"${'$'}eta_rc\" -ne 1 ]; then exit \"${'$'}eta_rc\"; fi\n")
            append("if [ \"${'$'}eta_rc\" -ne 0 ] || [ -z \"${'$'}eta_p\" ]; then eta_p=").append(quotedAbs).append("; fi\n")
            append("printf '%s\\000' \"${'$'}eta_p\"\n")
            append("eta_stat \"${'$'}eta_p\" || exit ${'$'}?\n")
            append("printf '\\000'\n")
            append("[ -f \"${'$'}eta_p\" ] || exit 42\n")
            append("[ -r \"${'$'}eta_p\" ] || exit 43\n")
            append("dd if=\"${'$'}eta_p\" bs=$BLOCK_BYTES skip=$blockOffset count=$blocks 2>/dev/null || exit ${'$'}?\n")
            append("printf '\\000'\n")
            append("eta_stat \"${'$'}eta_p\" || exit ${'$'}?\n")
        }
        val result = run(
            script,
            maxOutputBytes = blocks * BLOCK_BYTES + MAX_STAT_BYTES * 2 + 8192,
        )
        val out = result.output
        val nul1 = out.indexOfByte(0, 0)
        val nul2 = if (nul1 >= 0) out.indexOfByte(0, nul1 + 1) else -1
        val nulLast = out.lastIndexOfByte(0)
        if (nul1 <= 0 || nul2 <= nul1 || nulLast <= nul2) {
            fail("FILE_METADATA_INVALID", "文件合并读取返回帧格式无效")
        }
        val resolved = decode(out.copyOfRange(0, nul1))
        if (!resolved.startsWith('/')) {
            fail("FILE_METADATA_INVALID", "系统返回的规范路径无效")
        }
        val before = parseStat(resolved, decode(out.copyOfRange(nul1 + 1, nul2)))
        if (before.kind != FileToolKind.FILE) {
            fail("NOT_REGULAR_FILE", "目标不是普通文件")
        }
        if (expectedRevision != null && before.revision != expectedRevision) {
            fail("FILE_CHANGED", "文件已变化，请重新读取")
        }
        val after = parseStat(resolved, decode(out.copyOfRange(nulLast + 1, out.size)))
        if (after.revision != before.revision) {
            fail("FILE_CHANGED", "文件在操作期间已变化，请重试")
        }
        val rawLength = nulLast - (nul2 + 1)
        val sliceStart = (nul2 + 1) + prefix.coerceAtMost(rawLength)
        val sliceEnd = (sliceStart + limit).coerceAtMost(nulLast)
        return FileToolReadSnapshot(before, out.copyOfRange(sliceStart, sliceEnd))
    }

    private fun ByteArray.indexOfByte(target: Byte, fromIndex: Int): Int {
        for (i in fromIndex until size) {
            if (this[i] == target) return i
        }
        return -1
    }

    private fun ByteArray.lastIndexOfByte(target: Byte): Int {
        for (i in size - 1 downTo 0) {
            if (this[i] == target) return i
        }
        return -1
    }

    override fun list(path: String, offset: Int, limit: Int, expectedRevision: String?): FileToolDirectoryPage {
        if (offset < 0 || limit !in 1..200) fail("INVALID_ARGUMENT", "目录分页范围无效")
        val before = stat(path)
        if (before.kind != FileToolKind.DIRECTORY) fail("NOT_DIRECTORY", "目标不是目录")
        if (expectedRevision != null && expectedRevision != before.revision) {
            fail("STALE_CURSOR", "目录已变化，请从第一页重新读取")
        }
        val quoted = shellQuote(path)
        val result = run(
            "[ -r $quoted ] && [ -x $quoted ] || exit 43; " +
                "find $quoted -mindepth 1 -maxdepth 1 -print0",
            maxOutputBytes = MAX_DIRECTORY_BYTES,
        )
        if (result.output.isNotEmpty() && result.output.last() != 0.toByte()) {
            fail("DIRECTORY_TOO_LARGE", "目录枚举超过预算，请缩小目录范围")
        }
        val names = decode(result.output).split('\u0000').filter(String::isNotEmpty)
        if (names.size > MAX_DIRECTORY_ENTRIES) fail("DIRECTORY_TOO_LARGE", "目录条目过多，请缩小范围")
        val sorted = names.sorted()
        val selected = statPage(sorted.drop(offset).take(limit))
        if (stat(path).revision != before.revision) fail("STALE_CURSOR", "目录读取期间已变化，请重新读取")
        val next = (offset.toLong() + selected.size).coerceAtMost(sorted.size.toLong()).toInt()
        return FileToolDirectoryPage(selected, next, next < sorted.size, before.revision)
    }

    /** 一页条目的元数据共用一次命名空间；路径经 stdin 传入，避免撑满 exec 参数。 */
    private fun statPage(paths: List<String>): List<FileToolStat> {
        if (paths.isEmpty()) return emptyList()
        val script = buildString {
            append("eta_file_stat() {\n")
            append(statScript("\"${'$'}1\""))
            append("\n}\n")
            paths.forEach { path ->
                append("eta_file_stat ").append(shellQuote(path)).append(" || exit ${'$'}?\n")
                append("printf '\\000'\n")
            }
        }
        val result = run(
            "sh -s",
            stdin = script.toByteArray(Charsets.UTF_8),
            maxOutputBytes = minOf(paths.size * MAX_STAT_BYTES, MAX_DIRECTORY_BYTES),
        )
        val records = decode(result.output).split('\u0000')
        if (records.size != paths.size + 1 || records.last().isNotEmpty()) {
            fail("FILE_METADATA_INVALID", "目录条目元数据不完整，请重新读取")
        }
        return paths.mapIndexed { index, path -> parseStat(path, records[index]) }
    }

    override fun write(
        path: String,
        bytes: ByteArray,
        append: Boolean,
        expectedRevision: String?,
        expectedSha256: String?,
    ): FileToolWriteResult {
        if (bytes.size > MAX_READ_BYTES) fail("FILE_TOO_LARGE", "单次写入内容超过限制")
        if (expectedSha256 != null && !expectedSha256.matches(Regex("[a-f0-9]{64}"))) {
            fail("INVALID_ARGUMENT", "内容版本格式无效")
        }
        val quoted = shellQuote(path)
        val parent = shellQuote(File(path).parent ?: "/")
        expectedRevision?.let {
            if (stat(path).revision != it) fail("FILE_CHANGED", "文件已变化，请重新读取后编辑")
        }
        val hashCheck = expectedSha256?.let {
            "eta_hash=${'$'}(sha256sum < $quoted) || exit 45; " +
                "[ \"${'$'}{eta_hash%% *}\" = ${shellQuote(it)} ] || exit 44; "
        }.orEmpty()
        // 保留既有 inode 的属主、模式和 SELinux 标签；如实报告非原子写入。
        run(
            "mkdir -p -- $parent || exit 43; " +
                "if [ -e $quoted ] && [ ! -f $quoted ]; then exit 42; fi; " +
                hashCheck + "cat ${if (append) ">>" else ">"} $quoted",
            stdin = bytes,
            maxOutputBytes = 8192,
        )
        return FileToolWriteResult(stat(path), atomic = false)
    }

    private fun run(
        command: String,
        stdin: ByteArray? = null,
        maxOutputBytes: Int,
        allowFailure: Boolean = false,
    ): OneShotShellResult {
        checkActive()
        val result = execute(command, stdin, maxOutputBytes)
        checkActive()
        when (result.exitCode) {
            SHELL_STDIN_FAILED_EXIT_CODE -> fail("FILE_INPUT_FAILED", "文件写入内容未能完整传输，请重新读取并确认文件状态")
            -3 -> fail("CANCELLED", "文件操作已取消")
            -2 -> fail("FILE_TIMEOUT", "文件操作超时")
            -1 -> fail("FILE_PROCESS_FAILED", "无法启动文件操作")
            41 -> fail("FILE_NOT_FOUND", "文件不存在或当前身份无法访问")
            42 -> fail("NOT_REGULAR_FILE", "目标不是普通文件")
            43 -> fail("FILE_ACCESS_DENIED", "当前身份没有文件访问权限")
            44 -> fail("FILE_CHANGED", "文件内容已变化，请重新读取后编辑")
            45 -> fail("FILE_HASH_UNAVAILABLE", "当前环境无法验证文件内容版本")
            0 -> Unit
            else -> if (!allowFailure || result.exitCode != 1) fail("FILE_COMMAND_FAILED", "文件操作失败（exit=${result.exitCode}）")
        }
        if (result.outputTruncated) fail("FILE_OUTPUT_LIMIT", "文件操作结果超过预算，请缩小范围")
        return result
    }

    private fun decode(bytes: ByteArray): String = try {
        bytes.decodeToString(throwOnInvalidSequence = true)
    } catch (_: CharacterCodingException) {
        fail("UNSUPPORTED_ENCODING", "文件名或元数据不是有效 UTF-8")
    }

    private fun digest(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it) }

    private fun fail(code: String, message: String): Nothing = throw FileToolException(code, message)

    private companion object {
        const val BLOCK_BYTES = 4096
        const val MAX_READ_BYTES = 512 * 1024
        const val MAX_DIRECTORY_BYTES = 1024 * 1024
        const val MAX_DIRECTORY_ENTRIES = 20_000
        const val MAX_STAT_BYTES = 8192
    }
}
