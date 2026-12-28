package io.github.mangi.eta.agent.plugin.runtime

import io.github.mangi.eta.agent.plugin.model.PluginManifestParser
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * `.etaplugin` / `.zip` 安全解包与打包工具。
 *
 * 严格限制压缩包体积、解压总字节数、文件总数与相对路径安全，防止 Zip Slip / Zip Bomb。
 */
internal object PluginPackageArchive {
    const val MAX_ARCHIVE_BYTES = 32L * 1024L * 1024L
    const val MAX_UNPACKED_BYTES = 128L * 1024L * 1024L
    const val MAX_ENTRY_COUNT = 200
    private const val MAX_SINGLE_FILE_BYTES = 16L * 1024L * 1024L

    fun unpackToDirectory(input: InputStream, targetDir: File) {
        if (targetDir.exists()) {
            targetDir.deleteRecursively()
        }
        targetDir.mkdirs()

        val rootCanonical = targetDir.canonicalFile
        val rootPrefix = rootCanonical.path.let { if (it.endsWith(File.separator)) it else it + File.separator }
        val seenEntries = mutableSetOf<String>()
        var totalEntries = 0
        var totalBytes = 0L

        val boundedInput = BoundedInputStream(input, MAX_ARCHIVE_BYTES)
        ZipInputStream(boundedInput).use { zis ->
            val buffer = ByteArray(8192)
            while (true) {
                val entry = zis.nextEntry ?: break
                totalEntries++
                if (totalEntries > MAX_ENTRY_COUNT) {
                    throw IllegalArgumentException("插件压缩包条目数超过上限 $MAX_ENTRY_COUNT")
                }
                val rawName = entry.name.replace('\\', '/').trim('/')
                if (rawName.isEmpty()) {
                    zis.closeEntry()
                    continue
                }
                if (!PluginManifestParser.isSafeRelativePath(rawName)) {
                    throw SecurityException("插件包包含非法路径: ${entry.name}")
                }
                if (!seenEntries.add(rawName.lowercase())) {
                    throw IllegalArgumentException("插件包存在重复条目: $rawName")
                }

                val dest = File(rootCanonical, rawName).canonicalFile
                if (!dest.path.startsWith(rootPrefix)) {
                    throw SecurityException("插件包路径逃逸: ${entry.name}")
                }

                if (entry.isDirectory) {
                    dest.mkdirs()
                } else {
                    dest.parentFile?.mkdirs()
                    var entryBytes = 0L
                    dest.outputStream().use { out ->
                        while (true) {
                            val read = zis.read(buffer)
                            if (read <= 0) break
                            entryBytes += read
                            totalBytes += read
                            if (entryBytes > MAX_SINGLE_FILE_BYTES) {
                                throw IllegalArgumentException("插件包单文件超过 16 MiB 上限: $rawName")
                            }
                            if (totalBytes > MAX_UNPACKED_BYTES) {
                                throw IllegalArgumentException("插件包解压总大小超过 128 MiB 上限")
                            }
                            out.write(buffer, 0, read)
                        }
                    }
                }
                zis.closeEntry()
            }
        }
        // 自动识别并提升单层包裹目录（如 my-plugin/manifest.json）
        unwrapSingleTopDirectoryIfNeeded(rootCanonical)
    }

    private fun unwrapSingleTopDirectoryIfNeeded(rootDir: File) {
        if (File(rootDir, "manifest.json").isFile) return
        val children = rootDir.listFiles()?.toList().orEmpty()
        if (children.size != 1 || !children.first().isDirectory) return
        val inner = children.first()
        if (!File(inner, "manifest.json").isFile) return
        inner.listFiles()?.forEach { child ->
            val target = File(rootDir, child.name)
            if (!child.renameTo(target)) {
                child.copyRecursively(target, overwrite = true)
                child.deleteRecursively()
            }
        }
        inner.deleteRecursively()
    }

    fun packDirectory(sourceDir: File, outputArchive: File) {
        val rootCanonical = sourceDir.canonicalFile
        require(rootCanonical.isDirectory) { "插件源目录不存在: ${sourceDir.path}" }
        val manifestFile = File(rootCanonical, "manifest.json")
        require(manifestFile.isFile) { "缺少 manifest.json" }

        val files = collectSafeFiles(rootCanonical)
        outputArchive.parentFile?.mkdirs()
        ZipOutputStream(outputArchive.outputStream().buffered()).use { zos ->
            files.forEach { (relPath, file) ->
                val entry = ZipEntry(relPath)
                zos.putNextEntry(entry)
                file.inputStream().use { it.copyTo(zos) }
                zos.closeEntry()
            }
        }
    }

    fun packBytes(entries: Map<String, ByteArray>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            entries.forEach { (relPath, data) ->
                require(PluginManifestParser.isSafeRelativePath(relPath)) { "非法条目路径: $relPath" }
                zos.putNextEntry(ZipEntry(relPath))
                zos.write(data)
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    private fun collectSafeFiles(root: File): List<Pair<String, File>> {
        val out = mutableListOf<Pair<String, File>>()
        val rootPrefix = root.path.let { if (it.endsWith(File.separator)) it else it + File.separator }
        fun walk(dir: File) {
            dir.listFiles()?.sortedBy { it.name }?.forEach { file ->
                if (file.name.startsWith(".")) return@forEach
                val canonical = file.canonicalFile
                if (!canonical.path.startsWith(rootPrefix)) return@forEach
                if (canonical.isDirectory) {
                    walk(canonical)
                } else if (canonical.isFile) {
                    val rel = canonical.path.removePrefix(rootPrefix).replace(File.separatorChar, '/')
                    if (out.size >= MAX_ENTRY_COUNT) {
                        throw IllegalArgumentException("插件文件数量超过上限 $MAX_ENTRY_COUNT")
                    }
                    out += rel to canonical
                }
            }
        }
        walk(root)
        return out
    }

    private class BoundedInputStream(
        private val delegate: InputStream,
        private val maxBytes: Long,
    ) : InputStream() {
        private var readSoFar = 0L

        override fun read(): Int {
            val b = delegate.read()
            if (b != -1) {
                readSoFar++
                if (readSoFar > maxBytes) {
                    throw IllegalArgumentException("插件压缩包超过 32 MiB 体积上限")
                }
            }
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = delegate.read(b, off, len)
            if (n > 0) {
                readSoFar += n
                if (readSoFar > maxBytes) {
                    throw IllegalArgumentException("插件压缩包超过 32 MiB 体积上限")
                }
            }
            return n
        }
    }
}
