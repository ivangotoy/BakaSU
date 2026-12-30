package org.bakasu.bakasu.data.download

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import org.bakasu.bakasu.BuildConfig
import org.bakasu.bakasu.R
import org.bakasu.bakasu.data.module.registry.DownloadVerificationException
import org.bakasu.bakasu.data.module.registry.DownloadVerifier
import org.bakasu.bakasu.data.module.registry.RegistryDownloadStore
import org.bakasu.bakasu.data.module.registry.RegistryUrls
import org.bakasu.bakasu.data.network.HttpClientProvider
import org.bakasu.bakasu.data.settings.SettingsPlatformRepository
import org.bakasu.bakasu.data.update.ManagerUpdateRepository
import org.bakasu.bakasu.data.update.ZipRangeArchive
import org.bakasu.bakasu.domain.model.DownloadStatus
import org.bakasu.bakasu.domain.model.DownloadVerificationFailure
import org.bakasu.bakasu.domain.model.ExpectedFile
import org.bakasu.bakasu.domain.model.HttpStatusException
import org.koin.android.ext.android.inject

class DownloadService : Service() {
    private val downloadRepository: DownloadRepository by inject()
    private val httpClients: HttpClientProvider by inject()
    private val managerUpdateRepository: ManagerUpdateRepository by inject()
    private val settingsRepository: SettingsPlatformRepository by inject()

    companion object {
        const val CHANNEL_ID = "download_channel"
        const val ACTION_DOWNLOAD = "org.bakasu.bakasu.action.DOWNLOAD"
        const val ACTION_DOWNLOAD_MANAGER_APK = "org.bakasu.bakasu.action.DOWNLOAD_MANAGER_APK"
        const val ACTION_REMOVE = "org.bakasu.bakasu.action.REMOVE_DOWNLOAD"
        const val ACTION_CANCEL = "org.bakasu.bakasu.action.CANCEL_DOWNLOAD"
        const val ACTION_DISMISS_DOWNLOAD = "org.bakasu.bakasu.action.DISMISS_DOWNLOAD"
        const val ACTION_INSTALL_MODULE = "org.bakasu.bakasu.action.INSTALL_MODULE"
        const val EXTRA_URL = "url"
        const val EXTRA_TOKEN = "token"
        const val EXTRA_FILE_NAME = "fileName"
        const val EXTRA_DOWNLOAD_ID = "downloadId"
        const val EXTRA_MODULE_URI = "moduleUri"
        const val EXTRA_FILE_PATH = "filePath"
        const val EXTRA_MANAGER_SOURCE = "managerSource"
        const val EXTRA_MANAGER_ABI = "managerAbi"
        const val EXTRA_MANAGER_EXPECTED_VERSION_CODE = "managerExpectedVersionCode"
        const val EXTRA_EXPECTED_SIZE = "expectedSize"
        const val EXTRA_EXPECTED_SHA256 = "expectedSha256"

        const val SOURCE_DIRECT_APK = "direct_apk"
        const val SOURCE_NIGHTLY_ARTIFACT = "nightly_artifact"

        private const val COMPLETION_NOTIFICATION_ID_BASE = 100000
        private const val PROGRESS_STEP_BYTES = 64L * 1024L
    }

    private val removingIds = ConcurrentHashMap.newKeySet<Int>()
    private val activeJobs = ConcurrentHashMap<Int, Job>()
    private val activeCalls = ConcurrentHashMap<Int, Call>()
    private fun registryClient(): OkHttpClient = httpClients.current().newBuilder().followSslRedirects(true).addNetworkInterceptor { chain ->
        if (!RegistryUrls.isAllowedDownloadHop(chain.request().url.toString())) {
            throw DownloadVerificationException(DownloadVerificationException.Reason.URL_NOT_ALLOWED, "Download redirect not allowed")
        }
        chain.proceed(chain.request())
    }.addInterceptor { chain ->
        val response = chain.proceed(chain.request())
        if (!RegistryUrls.isAllowedDownloadHop(response.request.url.toString())) {
            response.close()
            throw DownloadVerificationException(DownloadVerificationException.Reason.URL_NOT_ALLOWED, "Download redirect not allowed")
        }
        response
    }.build()
    private val lastNotifiedProgress = ConcurrentHashMap<Int, Int>()
    private val serviceScope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.IO) }
    private lateinit var notificationManager: NotificationManager
    private var foregroundDownloadId: Int? = null
    private var lastStartId = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(NotificationManager::class.java)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        when (intent?.action) {
            ACTION_DOWNLOAD -> {
                val url = intent.getStringExtra(EXTRA_URL) ?: return START_NOT_STICKY
                val fileName = intent.getStringExtra(EXTRA_FILE_NAME) ?: return START_NOT_STICKY
                val downloadId = intent.getIntExtra(EXTRA_DOWNLOAD_ID, -1)
                if (downloadId == -1 || downloadId !in downloadRepository.downloads.value) return START_NOT_STICKY

                val expected = if (intent.hasExtra(EXTRA_EXPECTED_SIZE) || intent.hasExtra(EXTRA_EXPECTED_SHA256)) {
                    ExpectedFile(intent.getLongExtra(EXTRA_EXPECTED_SIZE, -1L), intent.getStringExtra(EXTRA_EXPECTED_SHA256).orEmpty())
                } else {
                    null
                }
                if (expected != null && runCatching { DownloadVerifier(expected) }.isFailure) {
                    val reason = if (expected.size <= 0) DownloadVerificationFailure.SIZE_MISMATCH else DownloadVerificationFailure.SHA256_MISMATCH
                    downloadRepository.markFailed(downloadId, "Invalid verification metadata", reason)
                    // started with startForegroundService: enter the foreground before stopping,
                    // or the system kills the app for a service that never called startForeground
                    if (activeJobs.isEmpty()) startForegroundDownload(downloadId, fileName)
                    stopForegroundIfIdle()
                    return START_NOT_STICKY
                }
                startForegroundDownload(downloadId, fileName)
                startDownload(downloadId, url, fileName, expected)
            }

            ACTION_DOWNLOAD_MANAGER_APK -> {
                val url = intent.getStringExtra(EXTRA_URL) ?: return START_NOT_STICKY
                val fileName = intent.getStringExtra(EXTRA_FILE_NAME) ?: return START_NOT_STICKY
                val source = intent.getStringExtra(EXTRA_MANAGER_SOURCE) ?: return START_NOT_STICKY
                val preferredAbi = intent.getStringExtra(EXTRA_MANAGER_ABI)
                val expectedVersionCode = intent.getIntExtra(
                    EXTRA_MANAGER_EXPECTED_VERSION_CODE,
                    -1,
                )
                val downloadId = intent.getIntExtra(EXTRA_DOWNLOAD_ID, -1)
                if (downloadId == -1 || downloadId !in downloadRepository.downloads.value) return START_NOT_STICKY
                if (source == SOURCE_NIGHTLY_ARTIFACT &&
                    (preferredAbi.isNullOrBlank() || expectedVersionCode <= 0)
                ) {
                    return START_NOT_STICKY
                }

                startForegroundDownload(downloadId, fileName)
                startManagerApkDownload(
                    downloadId,
                    url,
                    fileName,
                    source,
                    preferredAbi,
                    expectedVersionCode,
                )
            }

            ACTION_CANCEL -> {
                val downloadId = intent.getIntExtra(EXTRA_DOWNLOAD_ID, -1)
                if (downloadId != -1 && downloadRepository.markCancelled(downloadId)) {
                    activeCalls.remove(downloadId)?.cancel()
                    activeJobs[downloadId]?.cancel()
                    activeJobs.remove(downloadId)
                    lastNotifiedProgress.remove(downloadId)
                    notificationManager.cancel(downloadId)
                }
            }

            ACTION_REMOVE -> {
                val downloadId = intent.getIntExtra(EXTRA_DOWNLOAD_ID, -1)
                if (downloadId != -1 && removingIds.add(downloadId)) {
                    serviceScope.launch {
                        try {
                            activeCalls[downloadId]?.cancel()
                            activeJobs[downloadId]?.cancelAndJoin()
                            withContext(Dispatchers.Main.immediate) {
                                lastNotifiedProgress.remove(downloadId)
                                notificationManager.cancel(downloadId)
                                notificationManager.cancel(COMPLETION_NOTIFICATION_ID_BASE + downloadId)
                                downloadRepository.removeRecord(downloadId)
                            }
                        } finally {
                            removingIds.remove(downloadId)
                            stopForegroundIfIdle()
                        }
                    }
                }
            }

            ACTION_DISMISS_DOWNLOAD -> {
                val downloadId = intent.getIntExtra(EXTRA_DOWNLOAD_ID, -1)
                val filePath = intent.getStringExtra(EXTRA_FILE_PATH)
                if (downloadId != -1) {
                    notificationManager.cancel(COMPLETION_NOTIFICATION_ID_BASE + downloadId)
                }
                if (!filePath.isNullOrEmpty()) {
                    val file = File(filePath)
                    if (RegistryDownloadStore.expectedFor(registryStoreRoot(), file) != null) {
                        RegistryDownloadStore.delete(registryStoreRoot(), file)
                    } else {
                        file.delete()
                    }
                    // by file: numbers begin again after a restart, and two entries can have the same file
                    val uri = Uri.fromFile(file).toString()
                    downloadRepository.downloads.value.values.filter { it.status == DownloadStatus.COMPLETED && it.resultUri?.substringBefore('#') == uri }
                        .forEach { downloadRepository.removeRecord(it.id) }
                }
            }
        }
        stopForegroundIfIdle()
        return START_NOT_STICKY
    }

    private fun startDownload(id: Int, url: String, fileName: String, expected: ExpectedFile? = null) {
        if (expected != null) {
            startRegistryDownload(id, url, fileName, expected)
            return
        }
        val job = serviceScope.launch(start = CoroutineStart.LAZY) {
            val target = reserveDownloadTarget(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                fileName,
            )
            try {
                val received = downloadUrlToTarget(id, url, target)
                ensureActive()

                // other apps can write to this folder: the address says what the install must find in the file
                val uri = Uri.fromFile(target).buildUpon().fragment(RegistryDownloadStore.dirNameFor(received)).build()
                downloadRepository.markCompleted(id, uri.toString())

                notificationManager.cancel(id)
                notificationManager.notify(
                    COMPLETION_NOTIFICATION_ID_BASE + id,
                    buildModuleCompletionNotification(id, target.name, uri),
                )
            } catch (e: CancellationException) {
                target.delete()
                throw e
            } catch (e: Exception) {
                // the target was a fresh name: drop the partial file
                target.delete()
                ensureActive()
                downloadRepository.markFailed(id, e.message ?: "Unknown error")

                notificationManager.cancel(id)
                notificationManager.notify(
                    COMPLETION_NOTIFICATION_ID_BASE + id,
                    buildFailureNotification(target.name),
                )
            } finally {
                // a progress report may have come after Cancel removed the notification
                notificationManager.cancel(id)
                activeJobs.remove(id)
                lastNotifiedProgress.remove(id)
                stopForegroundIfIdle()
            }
        }
        activeJobs[id] = job
        job.start()
    }

    private fun registryStoreRoot() = File(filesDir, RegistryDownloadStore.DIR_NAME)

    private fun startRegistryDownload(id: Int, url: String, fileName: String, expected: ExpectedFile) {
        val job = serviceScope.launch(start = CoroutineStart.LAZY) {
            var stored: File? = null
            try {
                if (!RegistryUrls.isAllowedReleaseDownloadUrl(url)) {
                    throw DownloadVerificationException(DownloadVerificationException.Reason.URL_NOT_ALLOWED, "Download URL not allowed")
                }
                val root = registryStoreRoot()
                runCatching { RegistryDownloadStore.cleanup(root, 7L * 24 * 60 * 60 * 1000) }
                    .onFailure { Log.w("DownloadService", "Registry cleanup failed", it) }
                val call = registryClient().newCall(Request.Builder().url(url).build())
                activeCalls[id] = call
                ensureActive()
                val file = call.execute().use { response ->
                    if (!response.isSuccessful) throw HttpStatusException(response.code)
                    val body = response.body
                    RegistryDownloadStore.download(
                        input = body.byteStream(),
                        root = root,
                        expected = expected,
                        fileName = fileName,
                        onProgress = { bytes -> reportProgress(id, fileName, ((bytes * 100L) / expected.size).toInt().coerceIn(0, 100), bytes, expected.size) },
                        checkActive = { ensureActive() },
                    )
                }
                stored = file
                ensureActive()
                val uri = Uri.fromFile(file)
                downloadRepository.markCompleted(id, uri.toString())
                notificationManager.cancel(id)
                notificationManager.notify(COMPLETION_NOTIFICATION_ID_BASE + id, buildModuleCompletionNotification(id, file.name, uri))
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (!isActive) throw CancellationException("Registry download cancelled", error)
                val reason = (error as? DownloadVerificationException)?.reason?.let { DownloadVerificationFailure.valueOf(it.name) }
                downloadRepository.markFailed(id, error.message.orEmpty(), reason)
                notificationManager.cancel(id)
                notificationManager.notify(COMPLETION_NOTIFICATION_ID_BASE + id, buildFailureNotification(fileName, reason))
            } finally {
                if (!isActive || downloadRepository.downloads.value[id]?.status != DownloadStatus.COMPLETED) {
                    stored?.let { RegistryDownloadStore.delete(registryStoreRoot(), it) }
                    if (downloadRepository.downloads.value[id]?.status != DownloadStatus.FAILED) downloadRepository.markFailed(id, "Cancelled")
                    notificationManager.cancel(id)
                }
                activeCalls.remove(id)?.cancel()
                activeJobs.remove(id)
                lastNotifiedProgress.remove(id)
                stopForegroundIfIdle()
            }
        }
        activeJobs[id] = job
        job.start()
    }

    private fun startManagerApkDownload(
        id: Int,
        url: String,
        fileName: String,
        source: String,
        preferredAbi: String?,
        expectedVersionCode: Int,
    ) {
        val job = serviceScope.launch(start = CoroutineStart.LAZY) {
            val target = reserveDownloadTarget(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                fileName,
            )
            try {
                when (source) {
                    SOURCE_DIRECT_APK -> downloadUrlToTarget(id, url, target)

                    SOURCE_NIGHTLY_ARTIFACT -> {
                        val archive = ZipRangeArchive(httpClients.current())
                        val entry = managerUpdateRepository.findNightlyApkEntry(
                            entries = archive.listEntries(url),
                            expectedVersionCode = expectedVersionCode,
                            preferredAbi = preferredAbi ?: throw IOException(),
                        ) ?: throw IOException()
                        archive.extractEntry(url, entry, target) { progress ->
                            reportProgress(id, target.name, progress)
                        }
                    }

                    else -> throw IOException("Unknown manager APK source")
                }
                // extractEntry does not check for cancellation: a cancelled download is not completed
                ensureActive()

                val uri = Uri.fromFile(target)
                downloadRepository.markCompleted(id, uri.toString())

                notificationManager.cancel(id)
                notificationManager.notify(
                    COMPLETION_NOTIFICATION_ID_BASE + id,
                    buildApkCompletionNotification(id, target),
                )
            } catch (e: CancellationException) {
                target.delete()
                throw e
            } catch (e: Exception) {
                // the target was a fresh name: drop the partial file
                target.delete()
                ensureActive()
                downloadRepository.markFailed(id, e.message ?: "Unknown error")

                notificationManager.cancel(id)
                notificationManager.notify(
                    COMPLETION_NOTIFICATION_ID_BASE + id,
                    buildFailureNotification(target.name),
                )
            } finally {
                // a progress report may have come after Cancel removed the notification
                notificationManager.cancel(id)
                activeJobs.remove(id)
                lastNotifiedProgress.remove(id)
                stopForegroundIfIdle()
            }
        }
        activeJobs[id] = job
        job.start()
    }

    private fun startForegroundDownload(downloadId: Int, fileName: String, progress: Int = 0) {
        foregroundDownloadId = downloadId
        val notification = buildProgressNotification(downloadId, fileName, progress)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                downloadId,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            startForeground(downloadId, notification)
        }
    }

    /** Size and SHA-256 of the bytes as they came from the network, whatever [target] holds by now. */
    private suspend fun downloadUrlToTarget(id: Int, url: String, target: File): ExpectedFile {
        val digest = MessageDigest.getInstance("SHA-256")
        val call = httpClients.current().newCall(Request.Builder().url(url).build())
        activeCalls[id] = call
        var completed = false
        try {
            currentCoroutineContext().ensureActive()
            return call.execute().use { response ->
                if (!response.isSuccessful) throw HttpStatusException(response.code)
                val body = response.body
                val total = body.contentLength()
                body.byteStream().use { source ->
                    FileOutputStream(target).use { output ->
                        val buffer = ByteArray(8 * 1024)
                        var copied = 0L
                        var reported = 0L
                        reportProgress(id, target.name, 0, copied, total)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = source.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                            digest.update(buffer, 0, read)
                            copied += read
                            if (copied - reported >= PROGRESS_STEP_BYTES) {
                                reported = copied
                                reportProgress(id, target.name, percentOf(copied, total), copied, total)
                            }
                        }
                        output.flush()
                        currentCoroutineContext().ensureActive()
                        reportProgress(id, target.name, percentOf(copied, total), copied, total)
                        completed = true
                        // nothing received is no module: size 1 with the hash of nothing fits no file
                        ExpectedFile(copied.coerceAtLeast(1L), digest.digest().joinToString("") { "%02x".format(it) })
                    }
                }
            }
        } finally {
            activeCalls.remove(id)?.cancel()
            if (!completed) target.delete()
        }
    }

    private fun percentOf(copied: Long, total: Long) = if (total > 0L) ((copied * 100L) / total).toInt().coerceIn(0, 100) else 0

    private fun reportProgress(id: Int, fileName: String, progress: Int, downloadedBytes: Long = 0L, totalBytes: Long = -1L) {
        if (id !in downloadRepository.downloads.value || id in removingIds) return
        downloadRepository.updateProgress(id, progress, downloadedBytes, totalBytes)
        val previous = lastNotifiedProgress[id] ?: -1
        if (progress - previous >= 2 || progress == 100) {
            notificationManager.notify(id, buildProgressNotification(id, fileName, progress))
            lastNotifiedProgress[id] = progress
        }
    }

    private fun buildProgressNotification(
        id: Int,
        fileName: String,
        progress: Int,
    ) = NotificationCompat.Builder(this, CHANNEL_ID)
        .setContentTitle(getString(R.string.download_progress_title, fileName))
        .setContentText("$progress%")
        .setSmallIcon(android.R.drawable.stat_sys_download)
        .setProgress(100, progress, progress == 0)
        .setOngoing(true)
        .setSilent(true)
        .addAction(
            android.R.drawable.ic_menu_close_clear_cancel,
            getString(R.string.download_cancel),
            createCancelPendingIntent(id),
        )
        .build()

    private fun buildModuleCompletionNotification(
        id: Int,
        fileName: String,
        uri: Uri,
    ): android.app.Notification {
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.download_complete_title))
            .setContentText(getString(R.string.download_complete_content, fileName))
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setAutoCancel(true)

        // Add "Install" action button
        val mainState = packageManager.getComponentEnabledSetting(ComponentName(this, MAIN_ACTIVITY))
        val installIntent = Intent().setClassName(this, launcherActivityName(mainState)).apply {
            action = ACTION_INSTALL_MODULE
            putExtra(EXTRA_MODULE_URI, uri.toString())
            putExtra(EXTRA_DOWNLOAD_ID, id)
            putExtra(EXTRA_TOKEN, settingsRepository.intentToken)
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val installPendingIntent = PendingIntent.getActivity(
            this,
            id,
            installIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        builder.addAction(
            android.R.drawable.ic_menu_save,
            getString(R.string.download_install),
            installPendingIntent,
        )
        builder.setContentIntent(installPendingIntent)

        // Add "Cancel" action button
        val dismissIntent = Intent(this, DownloadService::class.java).apply {
            action = ACTION_DISMISS_DOWNLOAD
            putExtra(EXTRA_DOWNLOAD_ID, id)
            putExtra(EXTRA_FILE_PATH, uri.path)
        }
        val dismissPendingIntent = PendingIntent.getService(
            this,
            COMPLETION_NOTIFICATION_ID_BASE + id,
            dismissIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        builder.addAction(
            android.R.drawable.ic_menu_close_clear_cancel,
            getString(R.string.download_cancel),
            dismissPendingIntent,
        )

        return builder.build()
    }

    private fun buildApkCompletionNotification(
        id: Int,
        target: File,
    ): android.app.Notification {
        val installUri = FileProvider.getUriForFile(
            this,
            "${BuildConfig.APPLICATION_ID}.fileprovider",
            target,
        )
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(installUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val installPendingIntent = PendingIntent.getActivity(
            this,
            COMPLETION_NOTIFICATION_ID_BASE + id,
            installIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val dismissIntent = Intent(this, DownloadService::class.java).apply {
            action = ACTION_DISMISS_DOWNLOAD
            putExtra(EXTRA_DOWNLOAD_ID, id)
            putExtra(EXTRA_FILE_PATH, target.absolutePath)
        }
        val dismissPendingIntent = PendingIntent.getService(
            this,
            (COMPLETION_NOTIFICATION_ID_BASE * 2) + id,
            dismissIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.download_complete_title))
            .setContentText(getString(R.string.download_complete_content, target.name))
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setAutoCancel(true)
            .setContentIntent(installPendingIntent)
            .addAction(
                android.R.drawable.ic_menu_save,
                getString(R.string.download_install),
                installPendingIntent,
            )
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                getString(R.string.download_cancel),
                dismissPendingIntent,
            )
            .build()
    }

    private fun buildFailureNotification(fileName: String, verificationFailure: DownloadVerificationFailure? = null) = NotificationCompat.Builder(this, CHANNEL_ID)
        .setContentTitle(getString(R.string.download_failed_title))
        .setContentText(
            getString(verificationFailure?.resId ?: R.string.download_failed_content, fileName),
        )
        .setSmallIcon(android.R.drawable.stat_notify_error)
        .setAutoCancel(true)
        .build()

    private fun createCancelPendingIntent(downloadId: Int): PendingIntent {
        val intent = Intent(this, DownloadService::class.java).apply {
            action = ACTION_CANCEL
            putExtra(EXTRA_DOWNLOAD_ID, downloadId)
        }
        return PendingIntent.getService(
            this,
            downloadId,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.download_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        )
        notificationManager.createNotificationChannel(channel)
    }

    // On the main thread, in turn with onStartCommand; a start that is still on its way keeps the service.
    private fun stopForegroundIfIdle() {
        serviceScope.launch(Dispatchers.Main.immediate) {
            val running = activeJobs.filter { it.value.isActive && it.key !in removingIds }.keys
            if (running.isEmpty() && removingIds.isEmpty()) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelfResult(lastStartId)
                return@launch
            }
            // The notification of the foreground cannot be cancelled: a running download takes it over. Not after
            // stopForeground, or Android refuses startForeground while the app is in the background.
            if (foregroundDownloadId in running) return@launch
            val next = running.firstNotNullOfOrNull { downloadRepository.downloads.value[it] } ?: return@launch
            startForegroundDownload(next.id, next.fileName, next.progress)
        }
    }

    override fun onDestroy() {
        activeCalls.values.forEach { it.cancel() }
        serviceScope.cancel()
        super.onDestroy()
    }
}

private const val MAIN_ACTIVITY = "org.bakasu.bakasu.ui.MainActivity"
private const val MAIN_ACTIVITY_ALIAS = "org.bakasu.bakasu.ui.MainActivityAlias"

// MainActivity is disabled while the alternative launcher icon is on: target the enabled entry
internal fun launcherActivityName(mainActivityState: Int): String {
    if (mainActivityState == PackageManager.COMPONENT_ENABLED_STATE_DISABLED) return MAIN_ACTIVITY_ALIAS
    return MAIN_ACTIVITY
}

// Claim a free name in [directory] by creating the file: a download of the same name started at the
// same time gets the next name instead of writing into, or deleting on failure, this one's file
internal fun reserveDownloadTarget(directory: File, fileName: String): File {
    val dotIndex = fileName.lastIndexOf('.')
    val baseName = if (dotIndex > 0) fileName.substring(0, dotIndex) else fileName
    val extension = if (dotIndex > 0) fileName.substring(dotIndex) else ""

    var index = 0
    while (true) {
        val candidate = File(directory, if (index == 0) fileName else "$baseName ($index)$extension")
        val created = try {
            candidate.createNewFile()
        } catch (e: IOException) {
            // the directory cannot be written: writing this name fails and reports the error
            return candidate
        }
        if (created) return candidate
        index++
    }
}
