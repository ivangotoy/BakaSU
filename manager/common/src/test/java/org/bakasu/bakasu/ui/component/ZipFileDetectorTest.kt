package org.bakasu.bakasu.ui.component

import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

class ZipFileDetectorTest {
    private val dir: File = Files.createTempDirectory("zip-detector-test").toFile()
    private val cache = File(dir, "cache").apply { mkdirs() }

    private val context: Context = object : ContextWrapper(null) {
        private val resolver = object : ContentResolver(null) {
            override fun openInputStream(uri: Uri): InputStream = File(uri.path!!).inputStream()
        }

        override fun getContentResolver(): ContentResolver = resolver

        override fun getCacheDir(): File = cache
    }

    private val own = "module.prop" to "id=own\nname=Own モジュール\nversion=2.0\nauthor=me\ndescription=a=b\n"
    private val nested = "addon/module.prop" to "id=addon\nname=Addon\nversion=0.1\nauthor=other\ndescription=c\n"
    private val kernel = arrayOf("anykernel.sh" to "kernel.string=Kernel\nkernel.version=6.1\n", "tools/busybox" to "")

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun zip(vararg files: Pair<String, String>): Uri {
        val file = File(dir, "test.zip")
        ZipOutputStream(file.outputStream()).use { zip ->
            files.forEach { (name, text) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(text.toByteArray())
                zip.closeEntry()
            }
        }
        return Uri.parse("file://${file.path}")
    }

    private fun assertOwnModule(info: ZipFileInfo) {
        assertEquals(ZipType.MODULE, info.type)
        assertEquals(listOf("Own モジュール", "2.0", "me", "a=b"), listOf(info.name, info.version, info.author, info.description))
    }

    @Test
    fun moduleIsDescribedByItsModuleProp() {
        val uri = zip("service.sh" to "", own)

        assertOwnModule(ZipFileDetector().parseModuleInfo(context, uri))
        assertOwnModule(ZipFileDetector().parseZipFile(context, uri))
        assertEquals(emptyList<String>(), cache.list()!!.toList())
    }

    @Test
    fun kernelZipIsDescribedByAnykernel() {
        val info = ZipFileDetector().parseZipFile(context, zip(*kernel))

        assertEquals(ZipType.KERNEL, info.type)
        assertEquals("Kernel", info.name)
        assertEquals("6.1", info.version)
    }

    // ksud installs what the module.prop at the top of the zip says: one in a folder describes something else
    @Test
    fun modulePropInAFolderIsIgnoredBeforeTheOwnOne() {
        val uri = zip(nested, own)

        assertOwnModule(ZipFileDetector().parseModuleInfo(context, uri))
        assertOwnModule(ZipFileDetector().parseZipFile(context, uri))
    }

    @Test
    fun modulePropInAFolderIsIgnoredAfterTheOwnOne() {
        val uri = zip(own, nested)

        assertOwnModule(ZipFileDetector().parseModuleInfo(context, uri))
        assertOwnModule(ZipFileDetector().parseZipFile(context, uri))
    }

    @Test
    fun kernelZipThatCarriesAModuleStaysAKernel() {
        val info = ZipFileDetector().parseZipFile(context, zip(*kernel, nested))

        assertEquals(ZipType.KERNEL, info.type)
        assertEquals("Kernel", info.name)
    }
}
