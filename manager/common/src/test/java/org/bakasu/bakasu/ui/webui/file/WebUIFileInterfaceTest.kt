package org.bakasu.bakasu.ui.webui.file

import android.util.Base64
import android.webkit.JavascriptInterface
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebUIFileInterfaceTest {
    private val dir: File = Files.createTempDirectory("ksu-io-test").toFile()

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    // index.js and index.d.ts call File.toString() through the bridge
    @Test
    fun fileToStringIsExposedToThePage() {
        val method = FileInterface::class.java.getMethod("toString")

        assertTrue(method.isAnnotationPresent(JavascriptInterface::class.java))
    }

    // the page-given length is capped to one chunk instead of allocating it
    @Test
    fun randomAccessReadBytesCapsThePageLength() {
        val content = ByteArray(100) { it.toByte() }
        val file = File(dir, "data.bin").apply { writeBytes(content) }
        val raf = RandomAccessFileInterface()
        val id = raf.open(file.path, "r")

        val read = raf.readBytes(id, Int.MAX_VALUE)

        assertArrayEquals(content, Base64.decode(read, Base64.DEFAULT))
        raf.closeAll()
    }

    // a file without line breaks is read one chunk per readLine call, not whole
    @Test
    fun randomAccessReadLineIsBoundedAndKeepsLineEnds() {
        val chunk = ManagedInputStream.MAX_CHUNK_SIZE
        val text = "a\r\nb\n\u00e9\u20ac\n" + "x".repeat(chunk) + "\n" + "y".repeat(chunk + 10)
        val file = File(dir, "lines.txt").apply { writeText(text, Charsets.UTF_8) }
        val raf = RandomAccessFileInterface()
        val id = raf.open(file.path, "r")

        assertEquals("a", raf.readLine(id))
        assertEquals("b", raf.readLine(id))
        assertEquals("\u00e9\u20ac", raf.readLine(id))
        // a line of exactly one chunk ends at its own line break, with no empty line after it
        assertEquals(chunk, raf.readLine(id)!!.length)
        assertEquals(chunk, raf.readLine(id)!!.length)
        assertEquals("y".repeat(10), raf.readLine(id))
        assertEquals(null, raf.readLine(id))
        raf.closeAll()
    }

    // a line of exactly one chunk that ends in \r\n is one line, with no empty line after it
    @Test
    fun randomAccessReadLineEndsAChunkLongCrlfLine() {
        val chunk = ManagedInputStream.MAX_CHUNK_SIZE
        val file = File(dir, "crlf.txt").apply { writeText("x".repeat(chunk) + "\r\nz", Charsets.UTF_8) }
        val raf = RandomAccessFileInterface()
        val id = raf.open(file.path, "r")

        assertEquals("x".repeat(chunk), raf.readLine(id))
        assertEquals("z", raf.readLine(id))
        assertEquals(null, raf.readLine(id))
        raf.closeAll()
    }

    // a chunk boundary inside a multi-byte character does not split it
    @Test
    fun randomAccessReadLineKeepsCharactersWhole() {
        val chunk = ManagedInputStream.MAX_CHUNK_SIZE
        val file = File(dir, "wide.txt").apply { writeText("x".repeat(chunk - 1) + "\u20ac" + "z", Charsets.UTF_8) }
        val raf = RandomAccessFileInterface()
        val id = raf.open(file.path, "r")

        assertEquals("x".repeat(chunk - 1), raf.readLine(id))
        assertEquals("\u20acz", raf.readLine(id))
        raf.closeAll()
    }

    // each WebUI has its own KsuIO; destroying one leaves the other's streams open
    @Test
    fun destroyingOneKsuIoKeepsTheOthersStreams() {
        val first = KsuIO()
        val second = KsuIO()
        val stream = ManagedInputStream(ByteArrayInputStream(byteArrayOf(7)))
        first.openInputStreams["s"] = stream

        second.destroy()

        assertEquals(stream, first.openInputStreams["s"])
        assertEquals(1, stream.readInto(1))
        first.destroy()
        assertFalse(first.openInputStreams.containsKey("s"))
    }
}
