package org.bakasu.bakasu.data.file

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import java.util.Properties
import org.bakasu.bakasu.R

class ModuleUtils {
    private companion object {
        const val TAG = "ModuleUtils"
    }

    // the marks of a script stay, those of a sign that goes go with it; a joiner stands inside a word and goes alone
    private val notInNames = Regex("[^\\p{L}\\p{M}\\p{N}\\p{Cf}\\s\\-_.@()]\\p{M}*|[\\p{Cf}\\uFE0E\\uFE0F\\u20E3]")

    /**
     * Extracts the module name from a module ZIP file.
     *
     * Resolution order:
     * 1. Attempts to read the `name` field from `module.prop` file
     * 2. Falls back to the ZIP file name
     *
     * @param context Context used to access the [ContentResolver] and fallback string
     * @param uri Uri pointing to the module ZIP file
     * @return The extracted module name, or a fallback name if extraction fails
     */
    fun extractModuleName(context: Context, uri: Uri): String {
        if (uri == Uri.EMPTY) {
            Log.e(TAG, "The supplied URI is empty")
            return context.getString(R.string.unknown_module)
        }

        try {
            val name = withInstallArchive(context, uri) { zip ->
                val entry = zip.getEntry("module.prop") ?: return@withInstallArchive null
                val prop = Properties()
                zip.getInputStream(entry).bufferedReader().use { prop.load(it) }
                prop.getProperty("name")?.replace(notInNames, "")?.trim()
            }
            if (!name.isNullOrBlank()) return name
        } catch (e: Exception) {
            Log.e(TAG, "Error extracting module name: ${e.message}")
        }

        val fallback = uri.lastPathSegment
            ?.substringAfterLast('/')
            ?.removeSuffix(".zip")
            ?.replace(notInNames, "")
            ?.trim()
            ?.ifEmpty { null }
            ?: context.getString(R.string.unknown_module)

        return fallback
    }

    /**
     * Checks whether the given Uri is accessible and readable.
     *
     * This method attempts to open an InputStream from the Uri.
     *
     * @param context Context used to access the [ContentResolver]
     * @param uri The Uri to be checked
     * @return `true` if the Uri can be opened, `false` otherwise
     */
    fun isUriAccessible(context: Context, uri: Uri): Boolean {
        if (uri == Uri.EMPTY) return false

        return try {
            context.contentResolver.openInputStream(uri)?.use {} != null
        } catch (e: Exception) {
            Log.e(TAG, "URI is inaccessible: $uri", e)
            false
        }
    }

    /**
     * Requests persistable read permission for the given Uri.
     *
     * This allows the app to retain access to the Uri across device reboots.
     *
     * @param context Context used to access the [ContentResolver]
     * @param uri The Uri for which persistable permission is requested
     */
    fun takePersistableUriPermission(context: Context, uri: Uri) {
        try {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
            context.contentResolver.takePersistableUriPermission(uri, flags)
            Log.d(TAG, "Persistent permissions for URIs have been obtained: $uri")
        } catch (e: Exception) {
            Log.e(TAG, "Unable to get persistent permissions on URIs: $uri, Error: ${e.message}")
        }
    }

    /**
     * Extracts the module ID from a module ZIP file.
     *
     * This method read the `id` field from `module.prop` file
     *
     * @param context Context used to access the [ContentResolver]
     * @param uri Uri pointing to the module ZIP file
     * @return The module ID if found, or `null` if extraction fails
     */
    fun extractModuleId(context: Context, uri: Uri): String? {
        if (uri == Uri.EMPTY) return null

        return withInstallArchive(context, uri) { zip ->
            val entry = zip.getEntry("module.prop") ?: return@withInstallArchive null
            val prop = Properties()
            zip.getInputStream(entry).use { prop.load(it) }
            prop.getProperty("id")
        }
    }
}
