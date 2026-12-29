package org.bakasu.bakasu.data.download

import android.app.Application
import org.bakasu.bakasu.domain.model.DownloadStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadRepositoryTest {
    private val repository = DownloadRepository(Application())
    private val url = "https://example.org/module.zip"

    private fun enqueue() = repository.enqueue(url, "module.zip")
    private fun state(id: Int) = repository.downloads.value.getValue(id)

    @Test
    fun firstProgressTurnsWaitingDownloadIntoRunningOne() {
        val id = enqueue()
        assertEquals(DownloadStatus.PENDING, state(id).status)

        repository.updateProgress(id, 50, 512L, 1024L)

        assertEquals(DownloadStatus.DOWNLOADING, state(id).status)
        assertEquals(50, state(id).progress)
        assertEquals(512L, state(id).downloadedBytes)
        assertEquals(1024L, state(id).totalBytes)
    }

    @Test
    fun requestForWaitingOrRunningDownloadJoinsIt() {
        val id = enqueue()
        assertEquals(id, enqueue())

        repository.updateProgress(id, 0)

        assertEquals(id, enqueue())
        assertEquals(1, repository.downloads.value.size)
    }

    // a download that is over must not swallow the next try
    @Test
    fun requestAfterFailureOrCompletionStartsNewDownload() {
        val failed = enqueue()
        repository.markFailed(failed, "Cancelled")
        val completed = enqueue()
        repository.updateProgress(completed, 100)
        repository.markCompleted(completed, "file:///module.zip")
        val next = enqueue()

        assertNotEquals(failed, completed)
        assertNotEquals(completed, next)
        assertEquals(DownloadStatus.FAILED, state(failed).status)
        assertEquals("Cancelled", state(failed).error)
        assertEquals(DownloadStatus.COMPLETED, state(completed).status)
        assertEquals("file:///module.zip", state(completed).resultUri)
        assertEquals(DownloadStatus.PENDING, state(next).status)
    }

    // the writing thread may still report after the entry has left the list
    @Test
    fun lateReportsDoNotBringRemovedDownloadBack() {
        val id = enqueue()
        repository.removeRecord(id)

        repository.updateProgress(id, 50)
        repository.markCompleted(id, "file:///module.zip")
        repository.markFailed(id, "Cancelled")

        assertTrue(repository.downloads.value.isEmpty())
    }
}
