package org.bakasu.bakasu.data.shell

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.SystemClock
import android.system.Os
import android.util.Log
import androidx.core.net.toUri
import com.topjohnwu.superuser.CallbackList
import com.topjohnwu.superuser.Shell
import com.topjohnwu.superuser.ShellUtils
import com.topjohnwu.superuser.io.SuFile
import java.io.File
import java.io.IOException
import java.util.Properties
import java.util.concurrent.Executor
import java.util.zip.ZipFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.bakasu.bakasu.BuildConfig
import org.bakasu.bakasu.Natives
import org.bakasu.bakasu.R
import org.bakasu.bakasu.data.flash.parseKmiFromBoot
import org.bakasu.bakasu.data.module.registry.DownloadVerificationException
import org.bakasu.bakasu.data.module.registry.RegistryDownloadStore
import org.bakasu.bakasu.data.module.registry.copyForInstall
import org.bakasu.bakasu.domain.model.LkmSelection
import org.bakasu.bakasu.parseKmi
import org.json.JSONArray
import org.json.JSONObject

/**
 * @author weishu
 * @date 2023/1/1.
 */
class KsuCliRepository(context: Context) {
    private companion object {
        const val TAG = "KsuCli"
        val MODULE_ID_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9._-]+$")
    }

    private val nativeLibraryDir = context.applicationInfo.nativeLibraryDir
    private val shellLock = Any()
    private val featureLock = Mutex()
    private var rootShell: Shell? = null
    private var globalMountShell: Shell? = null

    // CallbackList hands lines to the main thread by default: the last ones then come after exec() has returned
    private val direct = Executor { it.run() }

    private fun getNativeLibraryPath(name: String): String {
        val library = File(nativeLibraryDir, System.mapLibraryName(name))
        require(library.isFile) {
            "${library.name} was not found in the application native library path"
        }
        return library.absolutePath
    }

    fun getKsuDaemonPath(): String = getNativeLibraryPath("ksud")

    /** Shared shells belong to this repository; callers must not close them. */
    fun getRootShell(globalMnt: Boolean = false): Shell = synchronized(shellLock) {
        val cached = if (globalMnt) globalMountShell else rootShell
        if (cached != null && cached.isAlive) {
            cached
        } else {
            createRootShell(globalMnt).also {
                if (globalMnt) globalMountShell = it else rootShell = it
            }
        }
    }

    fun generateMainShellBuilder(): Shell.Builder {
        val builder = Shell.Builder.create()
        try {
            builder.setCommands(getKsuDaemonPath(), "debug", "su")
            builder.build().close()
        } catch (e: Throwable) {
            Log.w(TAG, "ksu failed: ", e)
            try {
                builder.setCommands("su")
                builder.build().close()
            } catch (e: Throwable) {
                Log.e(TAG, "su failed: ", e)
                builder.setCommands("sh")
                builder.build().close()
            }
        }

        return builder
    }

    inline fun <T> withNewRootShell(
        globalMnt: Boolean = false,
        block: Shell.() -> T,
    ): T = createRootShell(globalMnt).use(block)

    fun createRootShell(globalMnt: Boolean = false): Shell {
        Shell.enableVerboseLogging = BuildConfig.DEBUG
        val builder = Shell.Builder.create()
        return try {
            if (globalMnt) {
                builder.build(getKsuDaemonPath(), "debug", "su", "-g")
            } else {
                builder.build(getKsuDaemonPath(), "debug", "su")
            }
        } catch (e: Throwable) {
            Log.w(TAG, "ksu failed: ", e)
            try {
                if (globalMnt) {
                    builder.build("su", "-mm")
                } else {
                    builder.build("su")
                }
            } catch (e: Throwable) {
                Log.e(TAG, "su failed: ", e)
                builder.build("sh")
            }
        }
    }

    fun execKsud(args: String, newShell: Boolean = false, globalMnt: Boolean = false): Boolean = if (newShell) {
        withNewRootShell(globalMnt = globalMnt) {
            ShellUtils.fastCmdResult(this, "${getKsuDaemonPath()} $args")
        }
    } else {
        ShellUtils.fastCmdResult(getRootShell(globalMnt), "${getKsuDaemonPath()} $args")
    }

    private fun shellQuote(value: String): String = "'${value.replace("'", "'\"'\"'")}'"

    data class DynamicManagerCliConfig(
        val size: Int = 0,
        val hash: String = "",
    ) {
        fun isValid(): Boolean = size > 0 && hash.length == 64
    }

    suspend fun getDynamicManagerConfig(): DynamicManagerCliConfig? = withContext(Dispatchers.IO) {
        val shell = getRootShell()
        val result = shell.newJob()
            .add("${getKsuDaemonPath()} kernel dynamic-manager get --internal true")
            .to(ArrayList<String>(), null)
            .exec()
        if (!result.isSuccess) return@withContext null

        runCatching {
            val obj = JSONObject(result.out.joinToString("\n"))
            DynamicManagerCliConfig(
                size = obj.optInt("size", 0),
                hash = obj.optString("hash", ""),
            )
        }.getOrNull()
    }

    fun setDynamicManager(size: Int, hash: String): Boolean {
        val result = execKsud("kernel dynamic-manager set $size ${shellQuote(hash)}", true)
        Log.i(TAG, "set dynamic manager result: $result")
        return result
    }

    fun setDynamicManagerApk(apkPath: String): Boolean {
        val result = execKsud("kernel dynamic-manager set-apk ${shellQuote(apkPath)}", true)
        Log.i(TAG, "set dynamic manager apk result: $result")
        return result
    }

    fun clearDynamicManager(): Boolean {
        val result = execKsud("kernel dynamic-manager clear", true)
        Log.i(TAG, "clear dynamic manager result: $result")
        return result
    }

    suspend fun isOfficialSignature(packageResourcePath: String): Boolean = withContext(Dispatchers.IO) {
        val shell = getRootShell()
        val out = shell.newJob()
            .add("${getKsuDaemonPath()} debug get-sign ${shellQuote(packageResourcePath)}")
            .to(ArrayList<String>(), null).exec().out
        officialSignature(out.firstOrNull()) {
            shell.newJob()
                .add("${getKsuDaemonPath()} kernel dynamic-manager get")
                .to(ArrayList<String>(), null).exec().out.firstOrNull()
        }
    }

    suspend fun getFeatureStatus(feature: String): String = withContext(Dispatchers.IO) {
        val shell = getRootShell()
        val out = shell.newJob()
            .add("${getKsuDaemonPath()} feature check $feature").to(ArrayList<String>(), null)
            .exec().out
        out.firstOrNull()?.trim().orEmpty()
    }

    suspend fun getFeaturePersistValue(feature: String): Long? = readFeatureValue("--config $feature")

    // Current value in kernel
    suspend fun getFeatureValue(feature: String): Long? = readFeatureValue(feature)

    private suspend fun readFeatureValue(args: String): Long? = withContext(Dispatchers.IO) {
        val shell = getRootShell()
        val out = shell.newJob()
            .add("${getKsuDaemonPath()} feature get $args")
            .to(ArrayList<String>(), null)
            .exec().out
        val valueLine =
            out.firstOrNull { it.trim().startsWith("Value:") } ?: return@withContext null
        valueLine.substringAfter("Value:").trim().toLongOrNull()
    }

    // one change at a time, and none stops half-way
    suspend fun <T> changeFeature(block: suspend () -> T): T = featureLock.withLock {
        withContext(NonCancellable + Dispatchers.IO) { block() }
    }

    // within changeFeature: saves this feature only, su may be off just until the reboot.
    // A value that was not saved must not stay live: back to the old one, or to the saved one
    suspend fun saveFeature(feature: String, old: Boolean? = null, set: (Boolean) -> Unit): Boolean {
        if (execKsud("feature save $feature", true)) return true
        set(old ?: (getFeaturePersistValue(feature) == 1L))
        return false
    }

    fun install() {
        val start = SystemClock.elapsedRealtime()
        val libadbroot = getNativeLibraryPath("adbroot")
        val result = execKsud("install --libadbroot $libadbroot", true)
        Log.w(TAG, "install result: $result, cost: ${SystemClock.elapsedRealtime() - start}ms")
    }

    fun listModules(): String {
        val shell = getRootShell()

        val result = shell.newJob()
            .add("${getKsuDaemonPath()} module list").to(ArrayList(), null).exec()
        // ksud prints "[]" when there are no modules: no list is a failure
        if (!result.isSuccess) throw IOException("ksud module list failed (exit ${result.code})")
        return result.out.joinToString("\n")
    }

    fun getModuleCount(): Int {
        runCatching {
            val array = JSONArray(listModules())
            return array.length()
        }.getOrElse { return 0 }
    }

    fun getSuperuserCount(): Int = Natives.getSuperuserCount()

    fun toggleModule(id: String, enable: Boolean): Boolean {
        val cmd = if (enable) {
            "module enable $id"
        } else {
            "module disable $id"
        }
        val result = execKsud(cmd, true)
        Log.i(TAG, "$cmd result: $result")
        return result
    }

    fun uninstallModule(id: String): Boolean {
        val cmd = "module uninstall $id"
        val result = execKsud(cmd, true)
        Log.i(TAG, "uninstall module $id result: $result")
        return result
    }

    fun undoUninstallModule(id: String): Boolean {
        val cmd = "module undo-uninstall $id"
        val result = execKsud(cmd, true)
        Log.i(TAG, "undo uninstall module $id result: $result")
        return result
    }

    private fun flashWithIO(
        cmd: String,
        onStdout: (String) -> Unit,
        onStderr: (String) -> Unit,
    ): Shell.Result {
        val stdoutCallback: CallbackList<String?> = object : CallbackList<String?>(direct, null) {
            override fun onAddElement(s: String?) {
                onStdout(s ?: "")
            }
        }

        val stderrCallback: CallbackList<String?> = object : CallbackList<String?>(direct, null) {
            override fun onAddElement(s: String?) {
                onStderr(s ?: "")
            }
        }

        return withNewRootShell {
            newJob().add(cmd).to(stdoutCallback, stderrCallback).exec()
        }
    }

    fun flashModule(
        context: Context,
        uri: Uri,
        onFinish: (Boolean, Int) -> Unit,
        onStdout: (String) -> Unit,
        onStderr: (String) -> Unit,
    ): Boolean {
        val root = File(context.filesDir, RegistryDownloadStore.DIR_NAME)
        val expected = if (uri.scheme == "file") uri.path?.let { RegistryDownloadStore.expectedFor(root, File(it)) } else null
        val file = File.createTempFile("module-", ".zip", context.cacheDir)
        try {
            try {
                val input = context.contentResolver.openInputStream(uri) ?: throw IOException("Cannot open module")
                // a download in the shared Download folder has its size and hash in the fragment
                input.use { copyForInstall(it, file, expected ?: uri.fragment?.let(RegistryDownloadStore::expectedFromDirName)) }
            } catch (error: IOException) {
                if (error is DownloadVerificationException) uri.path?.let { RegistryDownloadStore.delete(root, File(it)) }
                onStderr(context.getString(if (error is DownloadVerificationException) R.string.repo_install_verify_failed else R.string.repo_error_module_archive))
                onFinish(false, 1)
                return false
            }
            val cmd = "module install ${file.absolutePath}"
            val result = flashWithIO("${getKsuDaemonPath()} $cmd", onStdout, onStderr)
            Log.i("KernelSU", "install module $uri result: $result")

            onFinish(result.isSuccess && moduleNeedsReboot(file), result.code)
            return result.isSuccess
        } finally {
            file.delete()
        }
    }

    private fun moduleNeedsReboot(zip: File): Boolean {
        val id = runCatching {
            ZipFile(zip).use { archive ->
                val entry = archive.getEntry("module.prop") ?: return@use null
                // read like ksud (properties file, UTF-8): the last id wins, "id = x" is valid
                archive.getInputStream(entry).bufferedReader().use { reader ->
                    java.util.Properties().apply { load(reader) }.getProperty("id")?.trim()
                }
            }
        }.getOrNull()
        if (id == null || !MODULE_ID_REGEX.matches(id)) return true
        val dir = shellQuote("/data/adb/modules/$id")
        return runCatching {
            !ShellUtils.fastCmdResult(getRootShell(), "[ -d $dir ] && [ ! -e $dir/update ]")
        }.getOrDefault(true)
    }

    fun flashAnyKernel(
        zipFile: File,
        slot: String?,
        onStdout: (String) -> Unit,
        onStderr: (String) -> Unit,
    ): Boolean {
        val command = buildString {
            append("${getKsuDaemonPath()} anykernel3 ${shellQuote(zipFile.absolutePath)}")
            slot?.let {
                append(" --slot ${shellQuote(it)}")
            }
        }
        val result = flashWithIO(command, onStdout, onStderr)
        Log.i(TAG, "AnyKernel3 flash result: ${result.isSuccess}, code: ${result.code}")
        return result.isSuccess
    }

    fun runModuleAction(
        moduleId: String,
        onStdout: (String) -> Unit,
        onStderr: (String) -> Unit,
    ): Boolean {
        val stdoutCallback: CallbackList<String?> = object : CallbackList<String?>(direct, null) {
            override fun onAddElement(s: String?) {
                onStdout(s ?: "")
            }
        }

        val stderrCallback: CallbackList<String?> = object : CallbackList<String?>(direct, null) {
            override fun onAddElement(s: String?) {
                onStderr(s ?: "")
            }
        }

        val result = withNewRootShell(true) {
            newJob().add("${getKsuDaemonPath()} module action ${shellQuote(moduleId)}")
                .to(stdoutCallback, stderrCallback).exec()
        }

        Log.i("KernelSU", "Module runAction result: $result")

        return result.isSuccess
    }

    /** A dedicated shell keeps the script out of the manager's command stream. */
    fun runOneshotScript(command: String, onStdout: (String) -> Unit, onStderr: (String) -> Unit): Int = withNewRootShell(globalMnt = true) {
        check(isRoot) { "Root access is unavailable" }
        val stdout = object : CallbackList<String?>(direct, null) {
            override fun onAddElement(s: String?) = onStdout(s.orEmpty())
        }
        val stderr = object : CallbackList<String?>(direct, null) {
            override fun onAddElement(s: String?) = onStderr(s.orEmpty())
        }
        newJob().add(command).to(stdout, stderr).exec().code
    }

    fun removeScriptDirectory(path: String): Boolean = withNewRootShell {
        isRoot && ShellUtils.fastCmdResult(this, "rm -rf -- ${shellQuote(path)}")
    }

    fun restoreBoot(
        onFinish: (Boolean, Int) -> Unit,
        onStdout: (String) -> Unit,
        onStderr: (String) -> Unit,
    ): Boolean {
        val result = flashWithIO(
            "${getKsuDaemonPath()} boot-restore -f",
            onStdout,
            onStderr,
        )
        onFinish(result.isSuccess, result.code)
        return result.isSuccess
    }

    fun uninstallPermanently(
        onFinish: (Boolean, Int) -> Unit,
        onStdout: (String) -> Unit,
        onStderr: (String) -> Unit,
    ): Boolean {
        val result =
            flashWithIO(
                "${getKsuDaemonPath()} uninstall --package-name ${BuildConfig.APPLICATION_ID}",
                onStdout,
                onStderr,
            )
        onFinish(result.isSuccess, result.code)
        return result.isSuccess
    }

    fun installBoot(
        context: Context,
        bootUri: Uri?,
        lkm: LkmSelection,
        ota: Boolean,
        partition: String?,
        allowShell: Boolean = false,
        enableAdb: Boolean = false,
        forceBackup: Boolean = false,
        onFinish: (Boolean, Int) -> Unit,
        onStdout: (String) -> Unit,
        onStderr: (String) -> Unit,
    ): Boolean {
        val resolver = context.contentResolver

        // a selected file that cannot be read fails here, not as an empty image passed to ksud
        fun copyToCache(uri: Uri, name: String): File {
            val file = File(context.cacheDir, name)
            val input = resolver.openInputStream(uri) ?: throw IOException("cannot open $uri")
            try {
                input.use { source -> file.outputStream().use { output -> source.copyTo(output) } }
            } catch (e: Throwable) {
                // no partial copy stays in the cache
                file.delete()
                throw e
            }
            return file
        }

        val bootFile = bootUri?.let { uri -> copyToCache(uri, "boot.img") }

        var cmd = "boot-patch"

        cmd += if (bootFile == null) {
            // no boot.img, use -f to flash
            " -f"
        } else {
            " -b ${bootFile.absolutePath}"
        }

        if (ota) {
            cmd += " -u"
        }

        var lkmFile: File? = null
        when (lkm) {
            is LkmSelection.LkmUri -> {
                lkmFile = try {
                    copyToCache(lkm.uri.toUri(), "kernelsu-tmp-lkm.ko")
                } catch (e: Throwable) {
                    bootFile?.delete()
                    throw e
                }
                cmd += " -m ${lkmFile.absolutePath}"
            }

            is LkmSelection.KmiString -> {
                cmd += " --kmi ${lkm.value}"
            }

            LkmSelection.KmiNone -> {
                if (bootFile != null && !ota) {
                    parseKmiFromBoot(bootFile)?.let { cmd += " --kmi $it" }
                }
            }
        }

        // output dir
        if (bootFile != null) {
            val downloadsDir =
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            cmd += " -o $downloadsDir"
        }

        partition?.let { part ->
            cmd += " --partition $part"
        }

        if (allowShell) {
            cmd += " --allow-shell"
        }
        if (enableAdb) {
            cmd += " --enable-adbd"
        }
        if (forceBackup) {
            cmd += " --backup"
        }

        val result = try {
            flashWithIO("${getKsuDaemonPath()} $cmd", onStdout, onStderr)
        } finally {
            bootFile?.delete()
            lkmFile?.delete()
        }
        Log.i("KernelSU", "install boot result: ${result.isSuccess}")

        // if boot uri is empty, it is direct install, when success, we should show reboot button
        onFinish(bootUri == null && result.isSuccess, result.code)

        if (bootUri == null && result.isSuccess) {
            install()
        }

        return result.isSuccess
    }

    fun reboot(reason: String = "") {
        if (reason == "soft_reboot") {
            // ksud refuses a soft reboot while a module install runs: the caller shows its message
            val result = withNewRootShell(globalMnt = true) {
                newJob().add("${getKsuDaemonPath()} soft-reboot").to(ArrayList(), ArrayList()).exec()
            }
            check(result.isSuccess) {
                val err = result.err.filter { it.isNotBlank() }
                err.firstOrNull { it.startsWith("Error:") } ?: err.lastOrNull()
                    ?: "ksud soft-reboot failed (exit ${result.code})"
            }
            return
        }
        val shell = getRootShell()
        if (reason == "recovery") {
            // KEYCODE_POWER = 26, hide incorrect "Factory data reset" message
            ShellUtils.fastCmd(shell, "/system/bin/input keyevent 26")
        }
        ShellUtils.fastCmd(
            shell,
            "/system/bin/svc power reboot $reason || /system/bin/reboot $reason",
        )
    }

    fun rootAvailable(): Boolean {
        val shell = getRootShell()
        return shell.isRoot
    }

    suspend fun getCurrentKmi(): String = withContext(Dispatchers.IO) {
        parseKmi(Os.uname().release)?.let { return@withContext it }
        // ksud also checks module metadata when uname lacks an Android release.
        val shell = getRootShell()
        val cmd = "boot-info current-kmi"
        ShellUtils.fastCmd(shell, "${getKsuDaemonPath()} $cmd")
    }

    suspend fun getSupportedKmis(): List<String> = withContext(Dispatchers.IO) {
        val shell = getRootShell()
        val cmd = "boot-info supported-kmis"
        val out = shell.newJob().add("${getKsuDaemonPath()} $cmd").to(ArrayList(), null).exec().out
        out.filter { it.isNotBlank() }.map { it.trim() }
    }

    suspend fun isAbDevice(): Boolean = withContext(Dispatchers.IO) {
        val shell = getRootShell()
        val cmd = "boot-info is-ab-device"
        ShellUtils.fastCmd(shell, "${getKsuDaemonPath()} $cmd").trim().toBoolean()
    }

    suspend fun getDefaultPartition(): String = withContext(Dispatchers.IO) {
        val shell = getRootShell()
        if (shell.isRoot) {
            val cmd = "boot-info default-partition"
            ShellUtils.fastCmd(shell, "${getKsuDaemonPath()} $cmd").trim()
        } else {
            if (!Os.uname().release.contains("android12-")) "init_boot" else "boot"
        }
    }

    suspend fun getSlotSuffix(ota: Boolean): String = withContext(Dispatchers.IO) {
        val shell = getRootShell()
        val cmd = if (ota) {
            "boot-info slot-suffix --ota"
        } else {
            "boot-info slot-suffix"
        }
        ShellUtils.fastCmd(shell, "${getKsuDaemonPath()} $cmd").trim()
    }

    suspend fun getAvailablePartitions(): List<String> = withContext(Dispatchers.IO) {
        val shell = getRootShell()
        val cmd = "boot-info available-partitions"
        val out = shell.newJob().add("${getKsuDaemonPath()} $cmd").to(ArrayList(), null).exec().out
        out.filter { it.isNotBlank() }.map { it.trim() }
    }

    fun hasMagisk(): Boolean {
        val shell = getRootShell(true)
        val result = shell.newJob().add("which magisk").exec()
        Log.i(TAG, "has magisk: ${result.isSuccess}")
        return result.isSuccess
    }

    fun isSepolicyValid(rules: String?): Boolean {
        if (rules == null) {
            return true
        }
        val shell = getRootShell()
        val result =
            shell.newJob().add("${getKsuDaemonPath()} sepolicy check ${shellQuote(rules)}")
                .to(ArrayList(), null)
                .exec()
        return result.isSuccess
    }

    fun getSepolicy(pkg: String): String {
        val shell = getRootShell()
        val result =
            shell.newJob().add("${getKsuDaemonPath()} profile get-sepolicy ${shellQuote(pkg)}")
                .to(ArrayList(), null)
                .exec()
        Log.i(TAG, "code: ${result.code}, out: ${result.out}, err: ${result.err}")
        return result.out.joinToString("\n")
    }

    fun setSepolicy(pkg: String, rules: String): Boolean {
        val shell = getRootShell()
        val result = shell.newJob().add("${getKsuDaemonPath()} profile set-sepolicy ${shellQuote(pkg)} ${shellQuote(rules)}")
            .to(ArrayList(), null).exec()
        Log.i(TAG, "set sepolicy result: ${result.code}")
        return result.isSuccess
    }

    fun listAppProfileTemplates(): List<String> {
        val shell = getRootShell()
        return shell.newJob().add("${getKsuDaemonPath()} profile list-templates")
            .to(ArrayList(), null)
            .exec().out
    }

    fun getAppProfileTemplate(id: String): String {
        val shell = getRootShell()
        return shell.newJob().add("${getKsuDaemonPath()} profile get-template ${shellQuote(id)}")
            .to(ArrayList(), null).exec().out.joinToString("\n")
    }

    fun setAppProfileTemplate(id: String, template: String): Boolean {
        val shell = getRootShell()
        val cmd = "${getKsuDaemonPath()} profile set-template ${shellQuote(id)} ${shellQuote(template)}"
        return shell.newJob().add(cmd)
            .to(ArrayList(), null).exec().isSuccess
    }

    fun deleteAppProfileTemplate(id: String): Boolean {
        val shell = getRootShell()
        return shell.newJob().add("${getKsuDaemonPath()} profile delete-template ${shellQuote(id)}")
            .to(ArrayList(), null).exec().isSuccess
    }

    fun runCmd(shell: Shell, cmd: String): String {
        val result = shell.newJob()
            .add(cmd)
            .to(mutableListOf<String>(), null)
            .exec()
        check(result.isSuccess) { "code: ${result.code}" }
        return result.out.joinToString("\n")
    }

    fun forceStopApp(packageName: String, userId: Int) {
        val shell = getRootShell()
        val result = shell.newJob().add("am force-stop --user $userId $packageName").exec()
        Log.i(TAG, "force stop $packageName of user $userId result: $result")
    }

    fun launchApp(packageName: String, userId: Int) {
        val shell = getRootShell()
        val result =
            shell.newJob()
                // the app chooses the name of its activity: its answer is one argument, or no start when it has several lines
                .add("c=\"$(cmd package resolve-activity --user $userId --brief $packageName | tail -n +2)\"; case \"\$c\" in *\"\n\"*) ;; */*) cmd activity start-activity --user $userId -n \"\$c\" ;; esac")
                .exec()
        Log.i(TAG, "launch $packageName of user $userId result: $result")
    }

    fun restartApp(packageName: String, userId: Int) {
        forceStopApp(packageName, userId)
        launchApp(packageName, userId)
    }

    fun getMetaModuleImplement(): String {
        try {
            val metaModuleProp = SuFile.open("/data/adb/metamodule/module.prop")
            if (!metaModuleProp.isFile) {
                Log.i(TAG, "Meta module implement: None")
                return "None"
            }

            val prop = Properties()
            metaModuleProp.newInputStream().bufferedReader().use { prop.load(it) }

            val name = prop.getProperty("name") ?: "None"
            Log.i(TAG, "Meta module implement: $name")
            return name
        } catch (_: Throwable) {
            Log.i(TAG, "Meta module implement: None")
            return "None"
        }
    }

    fun getZygiskImplement(): String {
        val zygiskModuleIds = listOf(
            "zygisksu",
            "rezygisk",
        )

        for (moduleId in zygiskModuleIds) {
            val modulePath = "/data/adb/modules/$moduleId"
            val name = try {
                if (SuFile.open("$modulePath/disable").isFile || SuFile.open("$modulePath/remove").isFile) continue
                val propFile = SuFile.open("$modulePath/module.prop")
                if (!propFile.isFile) continue

                val properties = Properties()
                propFile.newInputStream().bufferedReader().use { properties.load(it) }
                properties.getProperty("name")?.takeIf { it.isNotBlank() } ?: continue
            } catch (e: IOException) {
                Log.w(TAG, "Failed to read module.prop for $moduleId", e)
                continue
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "Invalid module.prop for $moduleId", e)
                continue
            }

            Log.i(TAG, "Zygisk implement: $name")
            return name
        }

        Log.i(TAG, "Zygisk implement: None")
        return "None"
    }

    fun addKernelUmountPath(path: String, flags: Int): Boolean {
        val shell = getRootShell()
        val flagsArg = if (flags >= 0) "--flags $flags" else ""
        val cmd = "${getKsuDaemonPath()} kernel umount add ${shellQuote(path)} $flagsArg"
        val result = ShellUtils.fastCmdResult(shell, cmd)
        Log.i(TAG, "add umount path $path result: $result")
        return result
    }

    fun removeKernelUmountPath(path: String): Boolean {
        val shell = getRootShell()
        val cmd = "${getKsuDaemonPath()} kernel umount del ${shellQuote(path)}"
        val result = ShellUtils.fastCmdResult(shell, cmd)
        Log.i(TAG, "remove umount path $path result: $result")
        return result
    }

    fun listKernelUmountPaths(): String {
        val shell = getRootShell()
        val cmd = "${getKsuDaemonPath()} kernel umount list"
        return try {
            runCmd(shell, cmd).trim()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to list umount paths", e)
            throw e
        }
    }

    fun addUmountConfigUmountPath(path: String, flags: Int): Boolean {
        val shell = getRootShell()
        val flagsArg = if (flags >= 0) "--flags $flags" else ""
        val cmd = "${getKsuDaemonPath()} umount-config add ${shellQuote(path)} $flagsArg"
        val result = ShellUtils.fastCmdResult(shell, cmd)
        Log.i(TAG, "add umount path $path result: $result")
        return result
    }

    fun removeUmountConfigUmountPath(path: String): Boolean {
        val shell = getRootShell()
        val cmd = "${getKsuDaemonPath()} umount-config del ${shellQuote(path)}"
        val result = ShellUtils.fastCmdResult(shell, cmd)
        Log.i(TAG, "remove umount path $path result: $result")
        return result
    }

    fun listUmountConfigUmountPaths(): String {
        val shell = getRootShell()
        val cmd = "${getKsuDaemonPath()} umount-config list"
        return try {
            runCmd(shell, cmd).trim()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to list umount paths", e)
            throw e
        }
    }
}

// Baka-SU's release key and this fork's release key (docs/FORK.md, MANAGER_CERT_* of .forgejo/manager-ci.sh):
// every kernel and kernelsu.ko built from this tree accepts both (kernel/manager/manager_sign.h)
private val OFFICIAL_SIGNATURES = setOf(
    0x377 to "d3469712b6214462764a1d8d3e5cbe1d6819a0b629791b9f4101867821f1df64",
    725 to "572983b8a1be2134c6768f6505109ebe45f0796d78004a700c6d321c41e0efc8",
)

/**
 * Whether the manager APK signature [getSignLine] (`ksud debug get-sign`) is an official one: a release
 * key above, or the signature registered as the kernel's dynamic manager ([dynamicManagerLine], read
 * only when needed).
 */
internal fun officialSignature(getSignLine: String?, dynamicManagerLine: () -> String?): Boolean {
    val sign = parseSign(getSignLine) ?: return false
    if (sign in OFFICIAL_SIGNATURES) return true
    return sign == parseSign(dynamicManagerLine())
}

// "size: 0x377, hash: <64 hex>" (debug get-sign) or "size: 725, hash: <64 hex>" (dynamic-manager get)
private fun parseSign(line: String?): Pair<Int, String>? {
    val m = Regex("""size:\s*(0x[0-9a-fA-F]+|\d+),\s*hash:\s*([0-9a-f]{64})""").find(line ?: return null) ?: return null
    val raw = m.groupValues[1]
    val size = (if (raw.startsWith("0x")) raw.substring(2).toIntOrNull(16) else raw.toIntOrNull()) ?: return null
    return size to m.groupValues[2]
}
