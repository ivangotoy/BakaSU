package org.bakasu.bakasu.data.download

import java.io.ByteArrayOutputStream
import java.io.InputStream
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Test

class CopyDownloadTest {
    // a cancel that lands while the last read returns end of stream must not let the download complete
    @Test
    fun cancelDuringLastReadDoesNotComplete() = runBlocking {
        var completed = false
        lateinit var job: Job
        job = launch(start = CoroutineStart.LAZY) {
            val source = object : InputStream() {
                override fun read(): Int = -1

                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    job.cancel()
                    return -1
                }
            }
            copyDownload(source, ByteArrayOutputStream()) {}
            completed = true
        }
        job.start()
        job.join()
        assertFalse(completed)
    }
}
