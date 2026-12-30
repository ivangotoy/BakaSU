package org.bakasu.bakasu.data.file

import android.content.ContentResolver
import android.content.ContextWrapper
import android.net.Uri
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class ModuleUtilsTest {
    private val cacheDir: File = Files.createTempDirectory("module-utils-test").toFile()
    private val uri = Uri.parse("content://example.org/document/primary%3ADownload%2FAudio-1.2.zip")

    @After
    fun tearDown() {
        cacheDir.deleteRecursively()
    }

    private fun contextOf(moduleProp: String) = object : ContextWrapper(null) {
        private val resolver = object : ContentResolver(null) {
            override fun openInputStream(uri: Uri?): InputStream {
                val zip = ByteArrayOutputStream()
                ZipOutputStream(zip).use {
                    it.putNextEntry(ZipEntry("module.prop"))
                    it.write(moduleProp.toByteArray())
                    it.closeEntry()
                }
                return ByteArrayInputStream(zip.toByteArray())
            }
        }

        override fun getContentResolver(): ContentResolver = resolver

        override fun getCacheDir(): File = this@ModuleUtilsTest.cacheDir
    }

    private fun nameOf(moduleProp: String) = ModuleUtils().extractModuleName(contextOf(moduleProp), uri)

    @Test
    fun nameComesFromModulePropElseFromTheFile() {
        assertEquals("Audio Fix (v2)", nameOf("id = audio\nname = Audio Fix (v2)\n"))
        assertEquals("Audio-1.2", nameOf("id=audio\n"))
        assertEquals("Audio-1.2", nameOf("id=audio\nname=\n"))
        assertEquals("audio", ModuleUtils().extractModuleId(contextOf("id=audio\nname=音频\n"), uri))
        assertEquals(emptyList<String>(), cacheDir.list()!!.toList())
    }

    // module.prop is UTF-8 text
    @Test
    fun chineseNameIsKept() {
        assertEquals("音频修复", nameOf("id=audio\nname=音频修复\n"))
        assertEquals("音频 Fix", nameOf("id=audio\nname=音频 Fix\n"))
    }

    @Test
    fun nameInAnotherScriptIsNeverShownAsNothing() {
        for (name in listOf("Звук", "폰트", "フォント")) {
            assertNotEquals(name, "", nameOf("id=audio\nname=$name\n"))
        }
    }
}
