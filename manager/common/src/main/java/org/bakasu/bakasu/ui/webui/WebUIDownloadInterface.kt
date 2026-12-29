package org.bakasu.bakasu.ui.webui

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.util.Log
import android.webkit.JavascriptInterface
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import java.io.ByteArrayInputStream
import java.io.FileInputStream
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.bakasu.bakasu.BuildConfig
import org.bakasu.bakasu.R
import org.bakasu.bakasu.data.download.DownloadService
import org.bakasu.bakasu.data.download.reserveDownloadTarget
import org.bakasu.bakasu.ui.screen.main.urlForLog

/**
 * Bridge exposed to the WebUI as `ksu_download`.
 *
 * Saves blobs either directly (`save`, small payloads) or in chunks spooled through
 * [BlobDownloadHandler] (large payloads); both end up in the public Downloads collection.
 */
class WebUIDownloadInterface(private val state: WebUIState) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // blob sessions of this WebUI: closing it must not cancel another WebUI's downloads
    private val blobSessions = ConcurrentHashMap.newKeySet<String>()
    private val webView get() = state.webView

    companion object {
        // Use a different notification ID range to avoid collision with DownloadService
        private const val WEBUI_NOTIFICATION_ID_BASE = 200000

        // one sequence per process: notification ids are app-wide, every WebUI instance shares them
        private val idCounter = AtomicInteger(0)
        private const val TAG = "WebUIDownload"
    }

    @JavascriptInterface
    fun openExternal(url: String) {
        val currentWebView = webView ?: return
        val uri = url.toUri()
        if (uri.scheme != "http" && uri.scheme != "https") return

        runCatching {
            currentWebView.context.startActivity(Intent(Intent.ACTION_VIEW, uri))
        }.onFailure { throwable ->
            Log.e(TAG, "Failed to open ${urlForLog(url)}", throwable)
            postToast(currentWebView.context.getString(R.string.external_link_open_failed))
        }
    }

    @JavascriptInterface
    fun save(base64: String, fileName: String?) {
        val currentWebView = webView ?: return
        val context = currentWebView.context
        val displayName = sanitizeWebUIDownloadFileName(fileName)
        val mimeType = MimeUtil.getMimeFromFileName(displayName) ?: "application/octet-stream"
        val notificationManager = context.getSystemService(NotificationManager::class.java)
        val downloadId = WEBUI_NOTIFICATION_ID_BASE + idCounter.incrementAndGet()

        ensureNotificationChannel(notificationManager, context)
        notificationManager.notify(downloadId, buildProgressNotification(context, displayName, 0))

        scope.launchSave(onNotStarted = { notificationManager.cancel(downloadId) }) {
            val decoded = runCatching { Base64.decode(base64, Base64.DEFAULT) }.getOrElse {
                Log.e(TAG, "Failed to decode $displayName", it)
                notificationManager.notify(downloadId, buildFailureNotification(context, displayName))
                postToast(context.getString(R.string.download_failed_content, displayName))
                return@launchSave
            }
            publishWithNotifications(
                context,
                notificationManager,
                downloadId,
                displayName,
                mimeType,
                decoded.size.toLong(),
            ) { ByteArrayInputStream(decoded) }
        }
    }

    /** Write a save into Downloads with progress, completion or failure notification and toast. */
    private fun publishWithNotifications(
        context: Context,
        notificationManager: NotificationManager,
        downloadId: Int,
        displayName: String,
        mimeType: String,
        size: Long,
        open: () -> InputStream,
    ) {
        var notifiedProgress = -1
        val savedUri = try {
            publishToDownloads(context, displayName, mimeType, open) { written ->
                val progress = if (size <= 0L) {
                    100
                } else {
                    ((written * 100L) / size).toInt().coerceIn(0, 100)
                }
                // the callback runs per 8 KiB: notify once per step, not for every chunk
                if (progress != notifiedProgress && (progress % 2 == 0 || progress == 100)) {
                    notifiedProgress = progress
                    notificationManager.notify(
                        downloadId,
                        buildProgressNotification(context, displayName, progress),
                    )
                }
            }
        } catch (throwable: Throwable) {
            Log.e(TAG, "Failed to save $displayName", throwable)
            notificationManager.notify(downloadId, buildFailureNotification(context, displayName))
            postToast(context.getString(R.string.download_failed_content, displayName))
            null
        }

        if (savedUri != null) {
            notificationManager.notify(
                downloadId,
                buildCompletionNotification(context, downloadId, displayName, savedUri, mimeType),
            )
            postToast(context.getString(R.string.download_complete_content, displayName))
        }
    }

    @JavascriptInterface
    fun startChunkedDownload(fileName: String?, mimeType: String?): String {
        val currentWebView = webView ?: return ""
        val sanitizedFileName = sanitizeWebUIDownloadFileName(fileName)
        return runCatching {
            BlobDownloadHandler.registerBlobDownload(
                sanitizedFileName,
                mimeType,
                currentWebView.context.cacheDir,
            ).also { blobSessions.add(it) }
        }.getOrElse {
            Log.e(TAG, "Failed to start chunked download", it)
            ""
        }
    }

    @JavascriptInterface
    fun writeDownloadChunk(downloadId: String, base64Chunk: String): Boolean = BlobDownloadHandler.writeChunk(downloadId, base64Chunk)

    /** Finish the spooled download and write it into Downloads, like [save]; the spool file goes. */
    @JavascriptInterface
    fun completeChunkedDownload(downloadId: String): Boolean {
        val context = webView?.context
        if (context == null) {
            BlobDownloadHandler.cancelDownload(downloadId)
            return false
        }
        val download = BlobDownloadHandler.completeDownload(downloadId) ?: return false
        val notificationManager = context.getSystemService(NotificationManager::class.java)
        val notificationId = WEBUI_NOTIFICATION_ID_BASE + idCounter.incrementAndGet()
        val mimeType = chunkedDownloadMimeType(download.mimeType, download.fileName)
        ensureNotificationChannel(notificationManager, context)
        notificationManager.notify(notificationId, buildProgressNotification(context, download.fileName, 0))
        // destroy must not delete the spool while it is published: the save drops it when done
        blobSessions.remove(downloadId)
        scope.launchSave(
            onNotStarted = { notificationManager.cancel(notificationId) },
            onDone = { BlobDownloadHandler.cancelDownload(downloadId) },
        ) {
            publishWithNotifications(
                context,
                notificationManager,
                notificationId,
                download.fileName,
                mimeType,
                download.file.length(),
            ) { FileInputStream(download.file) }
        }
        return true
    }

    @JavascriptInterface
    fun cancelChunkedDownload(downloadId: String) {
        BlobDownloadHandler.cancelDownload(downloadId)
        blobSessions.remove(downloadId)
    }

    /** A download failed in the page, before [save] or [completeChunkedDownload] took it over. */
    @JavascriptInterface
    fun reportFailure(fileName: String?) {
        val context = webView?.context ?: return
        val displayName = sanitizeWebUIDownloadFileName(fileName)
        val notificationManager = context.getSystemService(NotificationManager::class.java)
        ensureNotificationChannel(notificationManager, context)
        notificationManager.notify(
            WEBUI_NOTIFICATION_ID_BASE + idCounter.incrementAndGet(),
            buildFailureNotification(context, displayName),
        )
        postToast(context.getString(R.string.download_failed_content, displayName))
    }

    fun destroy() {
        scope.cancel()
        blobSessions.forEach(BlobDownloadHandler::cancelDownload)
        blobSessions.clear()
    }

    /**
     * Persist what [open] reads into the public Downloads collection and return the publishable uri.
     * A failed write removes what it created: no pending MediaStore entry or partial file stays.
     */
    private fun publishToDownloads(
        context: Context,
        displayName: String,
        mimeType: String,
        open: () -> InputStream,
        onBytesWritten: (Long) -> Unit,
    ): Uri {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = context.contentResolver.insert(collection, values)
                ?: error("Failed to create download")
            try {
                val output = context.contentResolver.openOutputStream(uri)
                    ?: error("Failed to open download")
                output.use { stream ->
                    open().use { input -> writeWebUIDownload(input, stream, onBytesWritten) }
                }
                val published = ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }
                if (context.contentResolver.update(uri, published, null, null) != 1) {
                    error("Failed to publish download")
                }
            } catch (throwable: Throwable) {
                runCatching { context.contentResolver.delete(uri, null, null) }.onFailure(throwable::addSuppressed)
                throw throwable
            }
            return uri
        }

        @Suppress("DEPRECATION")
        val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val target = reserveDownloadTarget(downloadsDir, displayName)
        try {
            open().use { input -> writeWebUIDownload(target, input, onBytesWritten = onBytesWritten) }
        } catch (throwable: Throwable) {
            target.delete()
            throw throwable
        }
        return FileProvider.getUriForFile(
            context,
            "${BuildConfig.APPLICATION_ID}.fileprovider",
            target,
        )
    }

    private fun postToast(message: String) {
        webView?.let { currentWebView ->
            currentWebView.post {
                Toast.makeText(currentWebView.context, message, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun ensureNotificationChannel(notificationManager: NotificationManager, context: Context) {
        notificationManager.createNotificationChannel(
            NotificationChannel(
                DownloadService.CHANNEL_ID,
                context.getString(R.string.download_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ),
        )
    }

    private fun buildProgressNotification(
        context: Context,
        fileName: String,
        progress: Int,
    ) = NotificationCompat.Builder(context, DownloadService.CHANNEL_ID)
        .setContentTitle(context.getString(R.string.download_progress_title, fileName))
        .setContentText("$progress%")
        .setSmallIcon(android.R.drawable.stat_sys_download)
        .setProgress(100, progress, progress == 0)
        .setOngoing(true)
        .setSilent(true)
        .build()

    private fun buildCompletionNotification(
        context: Context,
        downloadId: Int,
        fileName: String,
        contentUri: Uri,
        mimeType: String,
    ): android.app.Notification {
        val openIntent = Intent.createChooser(
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(contentUri, mimeType)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            },
            context.getString(R.string.open),
        ).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            downloadId,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(context, DownloadService.CHANNEL_ID)
            .setContentTitle(context.getString(R.string.download_complete_title))
            .setContentText(context.getString(R.string.download_complete_content, fileName))
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .addAction(android.R.drawable.ic_menu_view, context.getString(R.string.open), pendingIntent)
            .build()
    }

    private fun buildFailureNotification(
        context: Context,
        fileName: String,
    ) = NotificationCompat.Builder(context, DownloadService.CHANNEL_ID)
        .setContentTitle(context.getString(R.string.download_failed_title))
        .setContentText(context.getString(R.string.download_failed_content, fileName))
        .setSmallIcon(android.R.drawable.stat_notify_error)
        .setAutoCancel(true)
        .build()
}

/**
 * The type a chunked save is published with. download.js sends application/octet-stream for a blob
 * without a type, so that generic type, like a blank one, falls back to the guess from the file name.
 */
internal fun chunkedDownloadMimeType(given: String?, fileName: String): String {
    val specific = given?.takeIf { it.isNotBlank() && it != "application/octet-stream" }
    return specific ?: MimeUtil.getMimeFromFileName(fileName) ?: "application/octet-stream"
}

/**
 * Run a save on [this] scope. A save that started runs to its end (it does not suspend) and posts its
 * own result; one cancelled before it started (the WebUI closed first) calls [onNotStarted] instead,
 * so its progress notification does not stay. [onDone] runs in both cases.
 */
internal fun CoroutineScope.launchSave(onNotStarted: () -> Unit, onDone: () -> Unit = {}, save: () -> Unit) {
    var started = false
    launch {
        started = true
        save()
    }.invokeOnCompletion {
        if (!started) onNotStarted()
        onDone()
    }
}
