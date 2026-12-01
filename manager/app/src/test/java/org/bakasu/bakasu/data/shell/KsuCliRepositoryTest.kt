package org.bakasu.bakasu.data.shell

import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import android.net.Uri
import java.io.File
import java.io.IOException
import java.nio.file.Files
import org.bakasu.bakasu.domain.model.LkmSelection
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

class KsuCliRepositoryTest {
    private val cacheDir: File = Files.createTempDirectory("ksu-cli-test").toFile()

    // android.jar stub: ContentResolver.openInputStream returns null, like a provider that gives no stream
    private val context = object : ContextWrapper(null) {
        private val resolver = object : ContentResolver(null) {}

        override fun getApplicationInfo() = ApplicationInfo().apply { nativeLibraryDir = cacheDir.path }

        override fun getContentResolver(): ContentResolver = resolver

        override fun getCacheDir(): File = this@KsuCliRepositoryTest.cacheDir
    }

    @After
    fun tearDown() {
        cacheDir.deleteRecursively()
    }

    // B6: a boot image that cannot be opened fails the install instead of passing an empty image to ksud
    @Test(timeout = 30_000)
    fun unreadableBootImageFailsBeforeKsud() {
        val repository = KsuCliRepository(context)

        try {
            repository.installBoot(
                context as Context,
                Uri.parse("content://example.org/boot.img"),
                LkmSelection.KmiNone,
                ota = false,
                partition = null,
                onFinish = { _, _ -> },
                onStdout = {},
                onStderr = {},
            )
            fail("installBoot returned for an unreadable boot image")
        } catch (e: IOException) {
            assertEquals(emptyList<String>(), cacheDir.list()!!.toList())
        }
    }
}
