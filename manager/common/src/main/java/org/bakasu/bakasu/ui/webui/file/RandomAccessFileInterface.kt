package org.bakasu.bakasu.ui.webui.file

import android.util.Base64
import android.util.Log
import android.webkit.JavascriptInterface
import com.topjohnwu.superuser.io.SuRandomAccessFile
import java.util.concurrent.ConcurrentHashMap

class RandomAccessFileInterface {
    companion object {
        private const val MAX_OPEN_FILES = 30
    }

    private val openFiles = ConcurrentHashMap<String, SuRandomAccessFile>()

    @JavascriptInterface
    fun open(path: String, mode: String): String = runCatching {
        if (openFiles.size >= MAX_OPEN_FILES) {
            Log.w(TAG, "RandomAccessFile open rejected: too many open files")
            return ""
        }
        val raf = SuRandomAccessFile.open(path, mode)
        val id = java.util.UUID.randomUUID().toString()
        openFiles[id] = raf
        id
    }.onFailure { Log.e(TAG, "RandomAccessFile open failed", it) }.getOrElse { "" }

    @JavascriptInterface
    fun read(id: String): Int = runCatching {
        val raf = openFiles[id] ?: return -1
        synchronized(raf) { raf.read() }
    }.onFailure { Log.e(TAG, "RandomAccessFile read() failed", it) }.getOrElse { -1 }

    @JavascriptInterface
    fun readBytes(id: String, len: Int): String = runCatching {
        val raf = openFiles[id] ?: return ""
        // len comes from the page: read at most one chunk per call, as FileInputStream does
        val buffer = ByteArray(len.coerceIn(0, ManagedInputStream.MAX_CHUNK_SIZE))
        val bytesRead = synchronized(raf) { raf.read(buffer) }
        if (bytesRead > 0) {
            Base64.encodeToString(buffer, 0, bytesRead, Base64.NO_WRAP)
        } else {
            ""
        }
    }.onFailure { Log.e(TAG, "RandomAccessFile readBytes failed", it) }.getOrElse { "" }

    @JavascriptInterface
    fun readBoolean(id: String): Boolean = runCatching {
        val raf = openFiles[id] ?: return false
        synchronized(raf) { raf.readBoolean() }
    }.onFailure { Log.e(TAG, "RandomAccessFile readBoolean failed", it) }.getOrElse { false }

    @JavascriptInterface
    fun readByte(id: String): Byte = runCatching {
        val raf = openFiles[id] ?: return 0
        synchronized(raf) { raf.readByte() }
    }.onFailure { Log.e(TAG, "RandomAccessFile readByte failed", it) }.getOrElse { 0 }

    @JavascriptInterface
    fun readInt(id: String): Int = runCatching {
        val raf = openFiles[id] ?: return 0
        synchronized(raf) { raf.readInt() }
    }.onFailure { Log.e(TAG, "RandomAccessFile readInt failed", it) }.getOrElse { 0 }

    @JavascriptInterface
    fun readLong(id: String): Long = runCatching {
        val raf = openFiles[id] ?: return 0L
        synchronized(raf) { raf.readLong() }
    }.onFailure { Log.e(TAG, "RandomAccessFile readLong failed", it) }.getOrElse { 0L }

    @JavascriptInterface
    fun readShort(id: String): Short = runCatching {
        val raf = openFiles[id] ?: return 0.toShort()
        synchronized(raf) { raf.readShort() }
    }.onFailure { Log.e(TAG, "RandomAccessFile readShort failed", it) }.getOrElse { 0.toShort() }

    @JavascriptInterface
    fun readFloat(id: String): Float = runCatching {
        val raf = openFiles[id] ?: return 0f
        synchronized(raf) { raf.readFloat() }
    }.onFailure { Log.e(TAG, "RandomAccessFile readFloat failed", it) }.getOrElse { 0f }

    @JavascriptInterface
    fun readDouble(id: String): Double = runCatching {
        val raf = openFiles[id] ?: return 0.0
        synchronized(raf) { raf.readDouble() }
    }.onFailure { Log.e(TAG, "RandomAccessFile readDouble failed", it) }.getOrElse { 0.0 }

    @JavascriptInterface
    fun readUTF(id: String): String = runCatching {
        val raf = openFiles[id] ?: return ""
        synchronized(raf) { raf.readUTF() }
    }.onFailure { Log.e(TAG, "RandomAccessFile readUTF failed", it) }.getOrElse { "" }

    @JavascriptInterface
    fun readLine(id: String): String? = runCatching {
        val raf = openFiles[id] ?: return null
        synchronized(raf) { readLineCapped(raf) }
    }.onFailure { Log.e(TAG, "RandomAccessFile readLine failed", it) }.getOrNull()

    /**
     * A line as libsu's root file readLine returns it (ends at \n, a \r before it is dropped, UTF-8,
     * null at EOF), but at most one chunk per call like readBytes: a file without line breaks is
     * not read whole into one string. One read call per line keeps the root (shell) path at one
     * round trip instead of one per byte.
     */
    private fun readLineCapped(raf: SuRandomAccessFile): String? {
        val max = ManagedInputStream.MAX_CHUNK_SIZE
        val start = raf.getFilePointer()
        // two bytes more than a chunk: a chunk-long line still ends at its own \n or \r\n
        val buf = ByteArray(max + 2)
        var n = 0
        while (n < buf.size) {
            val r = raf.read(buf, n, buf.size - n)
            if (r <= 0) break
            n += r
        }
        if (n == 0) return null
        val newline = (0 until n).firstOrNull { buf[it] == '\n'.code.toByte() }
            ?.takeIf { it <= max || buf[max] == '\r'.code.toByte() }
        val (end, next) = if (newline != null) {
            newline to newline + 1
        } else {
            val cut = utf8Boundary(buf, minOf(n, max))
            cut to cut
        }
        raf.seek(start + next)
        val len = if (newline != null && end > 0 && buf[end - 1] == '\r'.code.toByte()) end - 1 else end
        return String(buf, 0, len, Charsets.UTF_8)
    }

    /** [n], moved back so that a multi-byte UTF-8 character at the end of the chunk is not split */
    private fun utf8Boundary(buf: ByteArray, n: Int): Int {
        var lead = n - 1
        while (lead > 0 && (buf[lead].toInt() and 0xC0) == 0x80) lead--
        val b = buf[lead].toInt() and 0xFF
        val size = when {
            b < 0x80 -> 1
            b >= 0xF0 -> 4
            b >= 0xE0 -> 3
            b >= 0xC0 -> 2
            else -> 1
        }
        return if (lead > 0 && lead + size > n) lead else n
    }

    @JavascriptInterface
    fun write(id: String, b: Int): Unit = runCatching {
        val raf = openFiles[id] ?: return
        synchronized(raf) { raf.write(b) }
    }.onFailure { Log.e(TAG, "RandomAccessFile write failed", it) }.getOrDefault(Unit)

    @JavascriptInterface
    fun writeBase64(id: String, data: String): Unit = runCatching {
        val raf = openFiles[id] ?: return
        val bytes = Base64.decode(data, Base64.NO_WRAP)
        synchronized(raf) { raf.write(bytes) }
    }.onFailure { Log.e(TAG, "RandomAccessFile writeBase64 failed", it) }.getOrDefault(Unit)

    @JavascriptInterface
    fun writeBoolean(id: String, v: Boolean): Unit = runCatching {
        val raf = openFiles[id] ?: return
        synchronized(raf) { raf.writeBoolean(v) }
    }.onFailure { Log.e(TAG, "RandomAccessFile writeBoolean failed", it) }.getOrDefault(Unit)

    @JavascriptInterface
    fun writeByte(id: String, v: Int): Unit = runCatching {
        val raf = openFiles[id] ?: return
        synchronized(raf) { raf.writeByte(v) }
    }.onFailure { Log.e(TAG, "RandomAccessFile writeByte failed", it) }.getOrDefault(Unit)

    @JavascriptInterface
    fun writeInt(id: String, v: Int): Unit = runCatching {
        val raf = openFiles[id] ?: return
        synchronized(raf) { raf.writeInt(v) }
    }.onFailure { Log.e(TAG, "RandomAccessFile writeInt failed", it) }.getOrDefault(Unit)

    @JavascriptInterface
    fun writeLong(id: String, v: Long): Unit = runCatching {
        val raf = openFiles[id] ?: return
        synchronized(raf) { raf.writeLong(v) }
    }.onFailure { Log.e(TAG, "RandomAccessFile writeLong failed", it) }.getOrDefault(Unit)

    @JavascriptInterface
    fun writeShort(id: String, v: Int): Unit = runCatching {
        val raf = openFiles[id] ?: return
        synchronized(raf) { raf.writeShort(v) }
    }.onFailure { Log.e(TAG, "RandomAccessFile writeShort failed", it) }.getOrDefault(Unit)

    @JavascriptInterface
    fun writeFloat(id: String, v: Float): Unit = runCatching {
        val raf = openFiles[id] ?: return
        synchronized(raf) { raf.writeFloat(v) }
    }.onFailure { Log.e(TAG, "RandomAccessFile writeFloat failed", it) }.getOrDefault(Unit)

    @JavascriptInterface
    fun writeDouble(id: String, v: Double): Unit = runCatching {
        val raf = openFiles[id] ?: return
        synchronized(raf) { raf.writeDouble(v) }
    }.onFailure { Log.e(TAG, "RandomAccessFile writeDouble failed", it) }.getOrDefault(Unit)

    @JavascriptInterface
    fun writeUTF(id: String, str: String): Unit = runCatching {
        val raf = openFiles[id] ?: return
        synchronized(raf) { raf.writeUTF(str) }
    }.onFailure { Log.e(TAG, "RandomAccessFile writeUTF failed", it) }.getOrDefault(Unit)

    @JavascriptInterface
    fun seek(id: String, pos: Long): Boolean = runCatching {
        val raf = openFiles[id] ?: return false
        synchronized(raf) { raf.seek(pos) }
        true
    }.onFailure { Log.e(TAG, "RandomAccessFile seek failed", it) }.getOrElse { false }

    @JavascriptInterface
    fun getFilePointer(id: String): Long = runCatching {
        val raf = openFiles[id] ?: return -1L
        synchronized(raf) { raf.getFilePointer() }
    }.onFailure { Log.e(TAG, "RandomAccessFile getFilePointer failed", it) }.getOrElse { -1L }

    @JavascriptInterface
    fun length(id: String): Long = runCatching {
        val raf = openFiles[id] ?: return -1L
        synchronized(raf) { raf.length() }
    }.onFailure { Log.e(TAG, "RandomAccessFile length failed", it) }.getOrElse { -1L }

    @JavascriptInterface
    fun setLength(id: String, newLength: Long): Boolean = runCatching {
        val raf = openFiles[id] ?: return false
        synchronized(raf) { raf.setLength(newLength) }
        true
    }.onFailure { Log.e(TAG, "RandomAccessFile setLength failed", it) }.getOrElse { false }

    @JavascriptInterface
    fun close(id: String): Boolean {
        val raf = openFiles.remove(id) ?: return false
        return runCatching {
            synchronized(raf) { raf.close() }
            true
        }.onFailure { Log.e(TAG, "RandomAccessFile close failed", it) }.getOrElse { false }
    }

    fun closeAll() {
        openFiles.forEach { (id, raf) ->
            runCatching {
                synchronized(raf) { raf.close() }
            }.onFailure { Log.e(TAG, "closeAll failed for $id", it) }
        }
        openFiles.clear()
    }
}
