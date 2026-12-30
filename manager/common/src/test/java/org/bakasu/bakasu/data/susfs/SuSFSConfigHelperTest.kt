package org.bakasu.bakasu.data.susfs

import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.bakasu.bakasu.data.shell.KsuCliRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SuSFSConfigHelperTest {
    private val libDir: File = Files.createTempDirectory("susfs-config-helper-test").toFile()
    private val config = File(libDir, "config.json")
    private val calls = File(libDir, "calls")

    private val context = object : ContextWrapper(null) {
        override fun getApplicationInfo() = ApplicationInfo().apply { nativeLibraryDir = libDir.path }
    }

    // made-up ksud: `debug su` is the root shell, `config list_all` prints the saved file, `show` prints the file of
    // that name and fails without one, the kernel takes no kstat entry while there is a file named refuse
    @Before
    fun setUp() {
        File(libDir, System.mapLibraryName("ksud")).apply {
            writeText(
                """
                #!/bin/sh
                cd '${libDir.path}' || exit 1
                [ "${'$'}1 ${'$'}2" = "debug su" ] && exec sh
                echo "${'$'}*" >> calls
                case "${'$'}2 ${'$'}3" in
                "config list_all") cat config.json ;;
                "show "*) cat "${'$'}3" ;;
                add_sus_kstat*) [ ! -e refuse ] ;;
                esac
                """.trimIndent() + "\n",
            )
            setExecutable(true)
        }
    }

    @After
    fun tearDown() {
        libDir.deleteRecursively()
    }

    private val appFilters = ""","priority_uid_filter":["org.example.a"],"sus_path_uid_filter":[]"""

    private fun savedConfig(version: Int = 2, filters: String = appFilters) =
        """
        {"version":$version,"enabled":true,"cmdline_or_bootconfig":"","avc_log_spoofing":false,"logging":true,
        "hide_sus_mnts_for_non_su_procs":false,"uname":{"version":"default","release":"default"},
        "sus_path":[{"path":"/data/x","is_loop":true}],"sus_kstat":[],"open_redirect":[],"sus_map":["/m.so"]$filters}
        """.trimIndent()

    private fun helper() = SuSFSConfigHelper(KsuCliRepository(context))

    // null: the caller was told that there is no configuration
    private fun read(helper: SuSFSConfigHelper) = runBlocking { runCatching { helper.refreshConfig() }.getOrNull() }

    @Test(timeout = 30_000)
    fun savedConfigIsReadCompletely() {
        config.writeText(savedConfig())

        val read = read(helper())

        assertEquals(setOf("org.example.a"), read?.priority_uid_filter)
        assertEquals(setOf(SusPathItem("/data/x", is_loop = true)), read?.sus_path)
        assertEquals(setOf("/m.so"), read?.sus_map)
        assertEquals(true, read?.logging)
    }

    // configurations from before the app filters have no lists for them
    @Test(timeout = 30_000)
    fun configWithoutAppFiltersIsStillRead() {
        config.writeText(savedConfig(filters = ""))

        val read = read(helper())

        assertEquals(setOf("/m.so"), read?.sus_map)
        assertTrue(read?.priority_uid_filter.isNullOrEmpty())
    }

    // an empty configuration would be shown as the saved one, and the next change of an app filter would replace the
    // saved list with it
    @Test(timeout = 30_000)
    fun failedReadIsNotAnEmptyConfig() {
        val helper = helper()

        val failed = read(helper)
        config.writeText(savedConfig())
        val later = runBlocking { runCatching { helper.loadConfig() }.getOrNull() }

        assertEquals(null, failed)
        assertEquals(setOf("org.example.a"), later?.priority_uid_filter)
    }

    @Test(timeout = 60_000)
    fun unusableAnswerIsNotAnEmptyConfig() {
        val answers = listOf("", savedConfig().dropLast(20), savedConfig(version = 1), savedConfig(version = 3))

        val read = answers.map { answer ->
            config.writeText(answer)
            read(helper())
        }

        assertEquals(answers.map { null }, read)
    }

    // an app filter is written as a whole list, in the kernel first
    @Test(timeout = 30_000)
    fun appFilterIsWrittenAsOneSortedList() {
        val saved = runBlocking { helper().setPriorityUidFilter(setOf("org.example.b", "org.example.a")) }

        assertTrue(saved)
        assertEquals(
            listOf(
                "susfs set_priority_uid_filter org.example.a,org.example.b",
                "susfs config priority_uid_filter add org.example.a,org.example.b",
            ),
            calls.readLines(),
        )
    }

    // ksud knows the twelve values by their place only
    @Test(timeout = 30_000)
    fun staticKstatValuesKeepTheirPlaces() {
        val values = "1 default default ${Long.MAX_VALUE} default default default default default default default 0"

        val saved = runBlocking { helper().addSusKstatStatically("/data/x", ino = 1, size = Long.MAX_VALUE, blksize = 0) }

        assertTrue(saved)
        assertEquals(
            listOf(
                "susfs add_sus_kstat_statically /data/x $values",
                "susfs config sus_kstat add /data/x statically $values",
            ),
            calls.readLines(),
        )
    }

    // a saved entry is applied at every start, one the kernel refuses must not get there
    @Test(timeout = 30_000)
    fun kstatEntryRefusedByTheKernelIsNotSaved() {
        File(libDir, "refuse").createNewFile()

        val saved = runBlocking { listOf(helper().addSusKstat("/data/x"), helper().addSusKstatStatically("/data/x", size = 1)) }

        assertEquals(listOf(false, false), saved)
        assertEquals(emptyList<String>(), calls.readLines().filter { it.startsWith("susfs config") })
    }

    // SuSFS without a variant is still SuSFS
    @Test(timeout = 30_000)
    fun versionIsKnownWhenTheVariantIsNot() {
        File(libDir, "version").writeText("v2.1.0\n")
        File(libDir, "enabled_features").writeText("CONFIG_KSU_SUSFS_SUS_PATH\n")

        val status = runBlocking { helper().loadStatusInfo() }

        assertEquals(SuSFSStatusInfo("v2.1.0", "CONFIG_KSU_SUSFS_SUS_PATH", ""), status)
    }
}
