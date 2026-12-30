package org.bakasu.bakasu.data.shell

import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import android.net.Uri
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import org.bakasu.bakasu.domain.model.LkmSelection
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class KsuCliRepositoryTest {
    private val cacheDir: File = Files.createTempDirectory("ksu-cli-test").toFile()

    private var picked: File? = null

    // openInputStream returns null while nothing is picked, like a provider that gives no stream
    private val context = object : ContextWrapper(null) {
        private val resolver = object : ContentResolver(null) {
            override fun openInputStream(uri: Uri): InputStream? = picked?.inputStream()
        }

        override fun getApplicationInfo() = ApplicationInfo().apply { nativeLibraryDir = cacheDir.path }

        override fun getContentResolver(): ContentResolver = resolver

        override fun getCacheDir(): File = this@KsuCliRepositoryTest.cacheDir

        override fun getFilesDir(): File = this@KsuCliRepositoryTest.cacheDir
    }

    // the root shell of a stand-in ksud finds a stand-in "cmd", which prints the start activity of the
    // app as Android does and writes down, one in a line, what it is told to start
    private fun startsOf(packageName: String, activity: String, userId: Int): List<String> {
        val starts = File(cacheDir, "starts")
        File(cacheDir, "activity").writeText("$activity\n")
        File(cacheDir, System.mapLibraryName("ksud")).writeText(
            $$"""
            #!/bin/sh
            [ "$1" = debug ] && PATH="${0%/*}:$PATH" exec sh
            """.trimIndent() + "\n",
        )
        File(cacheDir, "cmd").writeText(
            $$"""
            #!/bin/sh
            dir="${0%/*}"
            case "$1 $2" in
            "package resolve-activity" | "package query-activities")
                case "$*" in *--components*) ;; *) echo "priority=0 preferredOrder=0 match=0x108000 specificIndex=-1 isDefault=false" ;; esac
                cat "$dir/activity" ;;
            "activity start-activity" | "activity start") shift 2; printf '%s\n' "$@" >> "$dir/starts" ;;
            esac
            """.trimIndent() + "\n",
        )
        for ((name, service) in listOf("am" to "activity", "pm" to "package")) {
            File(cacheDir, name).writeText("#!/bin/sh\nexec \"\${0%/*}/cmd\" $service \"\$@\"\n")
        }
        listOf(System.mapLibraryName("ksud"), "cmd", "am", "pm").forEach { File(cacheDir, it).setExecutable(true) }

        val repository = KsuCliRepository(context)
        repository.launchApp(packageName, userId)
        repository.getRootShell().close()
        return if (starts.exists()) starts.readLines().also { starts.delete() } else emptyList()
    }

    @After
    fun tearDown() {
        cacheDir.deleteRecursively()
    }

    // a boot image that cannot be opened fails the install instead of passing an empty image to ksud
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

    @Test(timeout = 30_000)
    fun launchStartsTheActivityOfTheAppInItsProfile() {
        for (activity in listOf("org.example/.Main", "org.example/com.library.PlayerActivity", "org.example/.Outer\$Main")) {
            val starts = startsOf("org.example", activity, userId = 10)

            assertTrue("$starts", activity in starts)
            assertEquals("10", starts[starts.indexOf("--user") + 1])
        }
    }

    // the app chooses the name of its activity: root must not read a part of it as an argument of its own
    @Test(timeout = 30_000)
    fun nameOfAnActivityNeverBecomesArgumentsOfTheStart() {
        for (activity in listOf("org.example/.Main -n org.other/.Private", "org.example/.Main\torg.other/.Private", "org.example/.Main\norg.other/.Private")) {
            assertFalse(activity, "org.other/.Private" in startsOf("org.example", activity, userId = 0))
        }
    }

    // a zip the user picked has no known checksum: ksud gets exactly what the file holds now
    @Test(timeout = 30_000)
    fun pickedModuleIsInstalledAsItIs() {
        picked = File(cacheDir, "My module #1.zip").apply { writeText("content of the zip") }
        File(cacheDir, System.mapLibraryName("ksud")).apply {
            writeText(
                $$"""
                #!/bin/sh
                [ "$1" = debug ] && exec sh
                [ "$1 $2" = "module install" ] && cat "$3"
                """.trimIndent() + "\n",
            )
            setExecutable(true)
        }

        for (uri in listOf("content://org.example/document/primary%3ADownload%2FMy%20module%20%231.zip", "file://${cacheDir.path}/My%20module%20%231.zip")) {
            val output = mutableListOf<String>()
            val results = mutableListOf<Int>()

            KsuCliRepository(context).flashModule(context as Context, Uri.parse(uri), { _, code -> results += code }, { output += it }, { output += it })

            assertEquals(listOf("content of the zip"), output)
            assertEquals(listOf(0), results)
        }
    }
}
