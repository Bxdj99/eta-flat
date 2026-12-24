package io.github.mangi.eta.agent.plugin.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File

class PluginPackageArchiveTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun unpacksSingleTopWrapperDirectoryAndPreservesFiles() {
        val bytes = PluginPackageArchive.packBytes(
            mapOf(
                "my-plugin/manifest.json" to """{"schema_version":1,"id":"com.eta.t1","name":"T1"}""".toByteArray(),
                "my-plugin/main.js" to "Eta.log('hi');".toByteArray(),
                "my-plugin/resources/a.txt" to "ok".toByteArray(),
            ),
        )
        val outDir = tempFolder.newFolder("out")
        PluginPackageArchive.unpackToDirectory(ByteArrayInputStream(bytes), outDir)

        assertTrue(File(outDir, "manifest.json").isFile)
        assertTrue(File(outDir, "main.js").isFile)
        assertEquals("ok", File(outDir, "resources/a.txt").readText())
    }

    @Test(expected = SecurityException::class)
    fun rejectsZipSlipTraversalEntry() {
        val baos = java.io.ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(java.util.zip.ZipEntry("../../evil.js"))
            zos.write("alert(1)".toByteArray())
            zos.closeEntry()
        }
        val outDir = tempFolder.newFolder("evil")
        PluginPackageArchive.unpackToDirectory(ByteArrayInputStream(baos.toByteArray()), outDir)
    }
}
