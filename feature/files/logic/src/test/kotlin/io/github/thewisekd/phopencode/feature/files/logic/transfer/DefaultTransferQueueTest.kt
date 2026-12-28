package io.github.thewisekd.phopencode.feature.files.logic.transfer

import io.github.thewisekd.phopencode.core.model.FileEntryType
import io.github.thewisekd.phopencode.core.model.ServerProfileId
import io.github.thewisekd.phopencode.core.remote.connection.ConnectionState
import io.github.thewisekd.phopencode.feature.files.logic.contract.FileTransfers
import io.github.thewisekd.phopencode.feature.files.logic.contract.FilesException
import io.github.thewisekd.phopencode.feature.files.logic.contract.FilesFailure
import io.github.thewisekd.phopencode.feature.files.logic.contract.LocalDocument
import io.github.thewisekd.phopencode.feature.files.logic.contract.TransferDirection
import io.github.thewisekd.phopencode.feature.files.logic.contract.TransferId
import io.github.thewisekd.phopencode.feature.files.logic.contract.TransferIntent
import io.github.thewisekd.phopencode.feature.files.logic.contract.TransferJob
import io.github.thewisekd.phopencode.feature.files.logic.contract.TransferPresenter
import io.github.thewisekd.phopencode.feature.files.logic.contract.TransferQueue
import io.github.thewisekd.phopencode.feature.files.logic.contract.TransferStatus
import io.github.thewisekd.phopencode.feature.files.logic.service.ConnectionFileService
import io.github.thewisekd.phopencode.feature.files.logic.service.OTHER_PROFILE
import io.github.thewisekd.phopencode.feature.files.logic.service.SERVICE_PROFILE
import io.github.thewisekd.phopencode.feature.files.logic.service.ServiceConnection
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class DefaultTransferQueueTest {
    private fun TestScope.queue(transfers: FakeTransfers): DefaultTransferQueue =
        testQueue(transfers = transfers, scope = backgroundScope, cleanupContext = inline())

    /** Runs the queue's cleanup in place, so that a test sees it at once. */
    private fun TestScope.inline() = UnconfinedTestDispatcher(testScheduler)

    private fun DefaultTransferQueue.job(id: TransferId): TransferJob = jobs.value.single { it.id == id }

    private fun DefaultTransferQueue.status(id: TransferId): TransferStatus = job(id).status

    // Queue

    @Test
    fun `wipe waits for pending removals and running streams before forgetting all jobs`() = runTest {
        val transfers = FakeTransfers()
        val cleanup = TestCoroutineScheduler()
        val queue = testQueue(transfers, backgroundScope, StandardTestDispatcher(cleanup))
        queue.upload(ROOT, ROOT, FakeDocument("done"))
        runCurrent()
        val running = FakeDocument("running")
        val waiting = FakeDocument("waiting")
        transfers.files["$ROOT/running"] = utf8("some data")
        transfers.gate = CompletableDeferred()
        queue.download(ROOT, "$ROOT/running", running)
        queue.download(ROOT, "$ROOT/waiting", waiting)
        runCurrent()
        assertEquals(1, running.openStreams)
        val wipe = launch { queue.clearAll() }
        runCurrent()
        assertTrue(running.deleted)
        assertEquals(0, running.openStreams)
        assertFalse(wipe.isCompleted)
        cleanup.runCurrent()
        wipe.join()
        assertTrue(waiting.deleted)
        assertFalse(queue.documentsInUse.value)
        assertTrue(queue.jobs.value.isEmpty())
    }

    @Test
    fun `nothing reaches the port or the document before the scope runs`() = runTest {
        val transfers = FakeTransfers()
        val queue = queue(transfers)
        val source = FakeDocument("a.txt", utf8("hello"))
        val document = object : LocalDocument by source {
            override val name: String get() = error("synchronous name lookup")
            override val sizeBytes: Long get() = error("synchronous size lookup")
        }

        val id = queue.upload(ROOT, "$ROOT/docs", document)

        assertEquals(
            listOf(
                TransferJob(
                    id = id,
                    direction = TransferDirection.Upload,
                    directory = ROOT,
                    remotePath = "$ROOT/docs",
                    localName = "… ${id.value}",
                    status = TransferStatus.Running,
                    serverProfileId = ServerProfileId("test"),
                    connectionGeneration = 1,
                ),
            ),
            queue.jobs.value,
        )
        assertTrue(transfers.calls.isEmpty())
        assertTrue(source.events.isEmpty())
    }

    @Test
    fun `ids increase and jobs stay oldest first`() = runTest {
        val queue = queue(FakeTransfers())

        val first = queue.upload(ROOT, ROOT, FakeDocument("a"))
        val second = queue.download(ROOT, "$ROOT/b", FakeDocument("b"))
        val third = queue.upload(ROOT, ROOT, FakeDocument("c"))

        assertTrue(first.value < second.value && second.value < third.value)
        assertEquals(listOf(first, second, third), queue.jobs.value.map { it.id })
        assertEquals(
            listOf(TransferDirection.Upload, TransferDirection.Download, TransferDirection.Upload),
            queue.jobs.value.map { it.direction },
        )
    }

    @Test
    fun `runs one job at a time in the order added`() = runTest {
        val transfers = FakeTransfers()
        val gate = CompletableDeferred<Unit>()
        transfers.gate = gate
        val queue = queue(transfers)

        val first = queue.upload(ROOT, ROOT, FakeDocument("a.txt", utf8("first file")))
        val second = queue.upload(ROOT, ROOT, FakeDocument("b.txt", utf8("second")))
        runCurrent()

        assertEquals(TransferStatus.Running, queue.status(first))
        assertEquals(TransferStatus.Queued, queue.status(second))
        assertEquals(listOf("upload"), transfers.calls)

        gate.complete(Unit)
        runCurrent()

        assertEquals(TransferStatus.Done, queue.status(first))
        assertEquals(TransferStatus.Done, queue.status(second))
        assertEquals(listOf("$ROOT/a.txt", "$ROOT/b.txt"), transfers.uploads.map { it.first })
    }

    @Test
    fun `a job added after the others finished runs too`() = runTest {
        val transfers = FakeTransfers()
        val queue = queue(transfers)

        val first = queue.upload(ROOT, ROOT, FakeDocument("a.txt", utf8("1")))
        runCurrent()
        val second = queue.upload(ROOT, ROOT, FakeDocument("b.txt", utf8("2")))
        runCurrent()

        assertEquals(TransferStatus.Done, queue.status(first))
        assertEquals(TransferStatus.Done, queue.status(second))
    }

    // Upload

    @Test
    fun `an upload reports progress and ends done with the file on the server`() = runTest {
        val transfers = FakeTransfers(chunk = 4)
        val gate = CompletableDeferred<Unit>()
        transfers.gate = gate
        val queue = queue(transfers)
        val document = FakeDocument("notlar.md", utf8("0123456789"))

        val id = queue.upload(ROOT, "$ROOT/docs", document)
        runCurrent()

        with(queue.job(id)) {
            assertEquals(TransferStatus.Running, status)
            assertEquals(4, bytesDone)
            assertEquals(10, totalBytes)
            assertEquals(0.4f, fraction)
        }

        gate.complete(Unit)
        runCurrent()

        with(queue.job(id)) {
            assertEquals(TransferStatus.Done, status)
            assertEquals(10, bytesDone)
            assertEquals(1f, fraction)
        }
        assertContentEquals(utf8("0123456789"), transfers.files["$ROOT/docs/notlar.md"])
        assertEquals(listOf("$ROOT/docs/notlar.md" to false), transfers.uploads)
        assertEquals(0, document.openStreams)
        assertTrue(transfers.temporaries.isEmpty())
    }

    @Test
    fun `an upload of unknown size learns it at the end`() = runTest {
        val transfers = FakeTransfers()
        val queue = queue(transfers)
        val document = FakeDocument("a.txt", utf8("abcdef"), sizeBytes = null)

        val id = queue.upload(ROOT, ROOT, document)
        assertNull(queue.job(id).totalBytes)
        runCurrent()

        assertEquals(TransferStatus.Done, queue.status(id))
        assertEquals(6, queue.job(id).bytesDone)
    }

    @Test
    fun `uploads into the root folder without a double slash`() = runTest {
        val transfers = FakeTransfers()
        val queue = queue(transfers)

        val id = queue.upload(ROOT, "/", FakeDocument("a.txt"))
        val trailing = queue.upload(ROOT, "$ROOT/docs/", FakeDocument("b.txt"))
        runCurrent()
        assertEquals("/a.txt", queue.job(id).remotePath)
        assertEquals("$ROOT/docs/b.txt", queue.job(trailing).remotePath)
    }

    @Test
    fun `an upload whose name is not a plain file name fails without a request`() = runTest {
        val transfers = FakeTransfers()
        val queue = queue(transfers)

        val ids = listOf("", ".", "..", "../x", "a/b", "a\u0000b", " ").map {
            queue.upload(ROOT, ROOT, FakeDocument(it, utf8("x")))
        }
        runCurrent()

        ids.forEach {
            assertEquals(TransferStatus.Failed(FilesFailure.PathRejected), queue.status(it))
            assertEquals("… ${it.value}", queue.job(it).localName)
            assertEquals(ROOT, queue.job(it).remotePath)
        }
        assertTrue(transfers.calls.isEmpty())
    }

    @Test
    fun `an existing target waits for the overwrite answer while the next job runs`() = runTest {
        val transfers = FakeTransfers()
        transfers.files["$ROOT/a.txt"] = utf8("old")
        val queue = queue(transfers)

        val waiting = queue.upload(ROOT, ROOT, FakeDocument("a.txt", utf8("new content")))
        val next = queue.upload(ROOT, ROOT, FakeDocument("b.txt", utf8("b")))
        runCurrent()

        with(queue.job(waiting)) {
            assertEquals(TransferStatus.AwaitingOverwrite, status)
            assertEquals(0, bytesDone)
        }
        assertEquals(TransferStatus.Done, queue.status(next))
        assertContentEquals(utf8("old"), transfers.files["$ROOT/a.txt"])
        assertTrue(transfers.temporaries.isEmpty())
    }

    @Test
    fun `answering yes overwrites the file`() = runTest {
        val transfers = FakeTransfers()
        transfers.files["$ROOT/a.txt"] = utf8("old")
        val queue = queue(transfers)
        val document = FakeDocument("a.txt", utf8("new content"))

        val id = queue.upload(ROOT, ROOT, document)
        runCurrent()
        queue.answerOverwrite(id, overwrite = true)
        assertEquals(TransferStatus.Running, queue.status(id))
        assertNull(queue.jobs.value.firstOrNull { it.status == TransferStatus.AwaitingOverwrite })
        runCurrent()

        assertEquals(TransferStatus.Done, queue.status(id))
        assertContentEquals(utf8("new content"), transfers.files["$ROOT/a.txt"])
        assertEquals(listOf("$ROOT/a.txt" to false, "$ROOT/a.txt" to true), transfers.uploads)
        assertEquals(0, document.openStreams)
    }

    @Test
    fun `answering no cancels the job and leaves the file`() = runTest {
        val transfers = FakeTransfers()
        transfers.files["$ROOT/a.txt"] = utf8("old")
        val queue = queue(transfers)

        val id = queue.upload(ROOT, ROOT, FakeDocument("a.txt", utf8("new")))
        runCurrent()
        queue.answerOverwrite(id, overwrite = false)
        runCurrent()

        assertEquals(TransferStatus.Cancelled, queue.status(id))
        assertContentEquals(utf8("old"), transfers.files["$ROOT/a.txt"])
        assertEquals(1, transfers.uploads.size)
    }

    @Test
    fun `an overwrite answer for a job not waiting does nothing`() = runTest {
        val transfers = FakeTransfers()
        val gate = CompletableDeferred<Unit>()
        transfers.gate = gate
        val queue = queue(transfers)

        val id = queue.upload(ROOT, ROOT, FakeDocument("a.txt", utf8("12345678")))
        runCurrent()
        queue.answerOverwrite(id, overwrite = false)
        queue.answerOverwrite(TransferId(999), overwrite = true)

        assertEquals(TransferStatus.Running, queue.status(id))
        gate.complete(Unit)
        runCurrent()
        assertEquals(TransferStatus.Done, queue.status(id))
    }

    @Test
    fun `a cancelled upload leaves the server file unchanged and the next job runs`() = runTest {
        val transfers = FakeTransfers()
        transfers.files["$ROOT/a.txt"] = utf8("old")
        transfers.gate = CompletableDeferred()
        val queue = queue(transfers)
        val document = FakeDocument("a.txt", utf8("much newer content"))

        val id = queue.upload(ROOT, ROOT, document)
        runCurrent()
        queue.answerOverwrite(id, overwrite = true)
        val next = queue.upload(ROOT, ROOT, FakeDocument("b.txt", utf8("b")))
        runCurrent()
        assertEquals(TransferStatus.Running, queue.status(id))
        assertEquals(1, transfers.temporaries.size)

        queue.cancel(id)
        transfers.gate = null
        runCurrent()

        assertEquals(TransferStatus.Cancelled, queue.status(id))
        assertContentEquals(utf8("old"), transfers.files["$ROOT/a.txt"])
        assertTrue(transfers.temporaries.isEmpty())
        assertEquals(0, document.openStreams)
        assertEquals(TransferStatus.Done, queue.status(next))
    }

    @Test
    fun `a cancelled new upload leaves no file on the server`() = runTest {
        val transfers = FakeTransfers()
        transfers.gate = CompletableDeferred()
        val queue = queue(transfers)

        val id = queue.upload(ROOT, ROOT, FakeDocument("a.txt", utf8("content")))
        runCurrent()
        queue.cancel(id)
        runCurrent()

        assertEquals(TransferStatus.Cancelled, queue.status(id))
        assertTrue(transfers.files.isEmpty())
    }

    @Test
    fun `a failed upload leaves the server file unchanged`() = runTest {
        val transfers = FakeTransfers()
        transfers.files["$ROOT/a.txt"] = utf8("old")
        transfers.failMidway = FilesException(FilesFailure.Unreachable)
        val queue = queue(transfers)
        val document = FakeDocument("a.txt", utf8("new content"))

        val id = queue.upload(ROOT, ROOT, document)
        runCurrent()
        queue.answerOverwrite(id, overwrite = true)
        runCurrent()

        assertEquals(TransferStatus.Failed(FilesFailure.Unreachable), queue.status(id))
        assertContentEquals(utf8("old"), transfers.files["$ROOT/a.txt"])
        assertTrue(transfers.temporaries.isEmpty())
        assertEquals(0, document.openStreams)
        assertFalse(document.deleted)
    }

    @Test
    fun `an upload whose document cannot be read fails and the next job runs`() = runTest {
        val transfers = FakeTransfers()
        val queue = queue(transfers)
        val gone = FakeDocument("a.txt", utf8("x")).apply { openFailure = FileNotFoundException("gone") }
        val broken = FakeDocument("b.txt", utf8("x")).apply { openFailure = IOException("broken") }

        val first = queue.upload(ROOT, ROOT, gone)
        val second = queue.upload(ROOT, ROOT, broken)
        val third = queue.upload(ROOT, ROOT, FakeDocument("c.txt", utf8("c")))
        runCurrent()

        assertEquals(TransferStatus.Failed(FilesFailure.NotFound), queue.status(first))
        assertEquals(TransferStatus.Failed(FilesFailure.Unknown), queue.status(second))
        assertEquals(TransferStatus.Done, queue.status(third))
        assertFalse(gone.deleted)
    }

    @Test
    fun `an unexpected exception from the port fails the job as unknown`() = runTest {
        val transfers = FakeTransfers()
        transfers.failMidway = IllegalStateException("boom")
        val queue = queue(transfers)

        val id = queue.upload(ROOT, ROOT, FakeDocument("a.txt", utf8("12345678")))
        runCurrent()

        assertEquals(TransferStatus.Failed(FilesFailure.Unknown), queue.status(id))
        assertTrue(transfers.files.isEmpty())
    }

    // Download

    @Test
    fun `a download reports progress and ends done with the whole file`() = runTest {
        val transfers = FakeTransfers(chunk = 4)
        transfers.files["$ROOT/src/main.kt"] = utf8("fun main() {}")
        val gate = CompletableDeferred<Unit>()
        transfers.gate = gate
        val queue = queue(transfers)
        val document = FakeDocument("main.kt", sizeBytes = null)

        val id = queue.download(ROOT, "src/main.kt", document)
        with(queue.job(id)) {
            assertEquals(TransferDirection.Download, direction)
            assertEquals("src/main.kt", remotePath)
            assertEquals("main.kt", localName)
            assertNull(totalBytes)
        }
        runCurrent()

        with(queue.job(id)) {
            assertEquals(TransferStatus.Running, status)
            assertEquals(4, bytesDone)
            assertEquals(13, totalBytes)
        }

        gate.complete(Unit)
        runCurrent()

        with(queue.job(id)) {
            assertEquals(TransferStatus.Done, status)
            assertEquals(13, bytesDone)
        }
        assertContentEquals(utf8("fun main() {}"), document.content)
        assertFalse(document.deleted)
        assertEquals(0, document.openStreams)
        assertEquals(listOf("stat", "download"), transfers.calls)
    }

    @Test
    fun `a cancelled download deletes the partial local file`() = runTest {
        val transfers = FakeTransfers()
        transfers.files["$ROOT/big.bin"] = utf8("0123456789")
        transfers.gate = CompletableDeferred()
        val queue = queue(transfers)
        val document = FakeDocument("big.bin")

        val id = queue.download(ROOT, "$ROOT/big.bin", document)
        runCurrent()
        assertContentEquals(utf8("0123"), document.content)

        queue.cancel(id)
        runCurrent()

        assertEquals(TransferStatus.Cancelled, queue.status(id))
        assertTrue(document.deleted)
        assertNull(document.content)
        assertEquals(listOf("openOutput", "closeOutput", "delete"), document.events)
        assertContentEquals(utf8("0123456789"), transfers.files["$ROOT/big.bin"])
    }

    @Test
    fun `a failed download deletes the partial local file`() = runTest {
        val transfers = FakeTransfers()
        transfers.files["$ROOT/big.bin"] = utf8("0123456789")
        transfers.failMidway = FilesException(FilesFailure.NotConnected)
        val queue = queue(transfers)
        val document = FakeDocument("big.bin")

        val id = queue.download(ROOT, "$ROOT/big.bin", document)
        runCurrent()

        assertEquals(TransferStatus.Failed(FilesFailure.NotConnected), queue.status(id))
        assertTrue(document.deleted)
        assertEquals(listOf("openOutput", "closeOutput", "delete"), document.events)
    }

    @Test
    fun `a download whose stat fails deletes the picked file and writes nothing`() = runTest {
        val transfers = FakeTransfers()
        transfers.files["$ROOT/a"] = utf8("a")
        transfers.statFailure = FilesFailure.PermissionDenied
        val queue = queue(transfers)
        val document = FakeDocument("a")

        val id = queue.download(ROOT, "$ROOT/a", document)
        runCurrent()

        assertEquals(TransferStatus.Failed(FilesFailure.PermissionDenied), queue.status(id))
        assertEquals(listOf("delete"), document.events)
        assertEquals(listOf("stat"), transfers.calls)
    }

    @Test
    fun `a download of a folder fails without reading`() = runTest {
        val transfers = FakeTransfers()
        transfers.files["$ROOT/src"] = ByteArray(0)
        transfers.statType = FileEntryType.Directory
        val queue = queue(transfers)
        val document = FakeDocument("src")

        val id = queue.download(ROOT, "$ROOT/src", document)
        runCurrent()

        assertEquals(TransferStatus.Failed(FilesFailure.Unsupported), queue.status(id))
        assertTrue(document.deleted)
        assertEquals(listOf("stat"), transfers.calls)
    }

    @Test
    fun `a download whose local file cannot be deleted is emptied instead`() = runTest {
        val transfers = FakeTransfers()
        transfers.files["$ROOT/a"] = utf8("secret data")
        transfers.failMidway = FilesException(FilesFailure.Unreachable)
        val queue = queue(transfers)
        val document = FakeDocument("a").apply { deleteSucceeds = false }

        val id = queue.download(ROOT, "$ROOT/a", document)
        runCurrent()

        assertEquals(TransferStatus.Failed(FilesFailure.Unreachable), queue.status(id))
        assertContentEquals(ByteArray(0), document.content)
        assertEquals(0, document.openStreams)
    }

    @Test
    fun `a download whose local file cannot be opened fails and is removed`() = runTest {
        val transfers = FakeTransfers()
        transfers.files["$ROOT/a"] = utf8("a")
        val queue = queue(transfers)
        val document = FakeDocument("a").apply { openFailure = IOException("no") }

        val id = queue.download(ROOT, "$ROOT/a", document)
        runCurrent()

        assertEquals(TransferStatus.Failed(FilesFailure.Unknown), queue.status(id))
        assertTrue(document.deleted)
    }

    @Test
    fun `an empty download is done at full fraction`() = runTest {
        val transfers = FakeTransfers()
        transfers.files["$ROOT/empty"] = ByteArray(0)
        val queue = queue(transfers)
        val document = FakeDocument("empty")

        val id = queue.download(ROOT, "$ROOT/empty", document)
        runCurrent()

        assertEquals(TransferStatus.Done, queue.status(id))
        assertEquals(1f, queue.job(id).fraction)
        assertContentEquals(ByteArray(0), document.content)
        assertFalse(document.deleted)
    }

    // Cancel

    @Test
    fun `cancelling a queued job never starts it, and a queued download's file goes`() = runTest {
        val transfers = FakeTransfers()
        transfers.files["$ROOT/a"] = utf8("a")
        val gate = CompletableDeferred<Unit>()
        transfers.gate = gate
        val queue = queue(transfers)
        val download = FakeDocument("a")

        val running = queue.upload(ROOT, ROOT, FakeDocument("x.txt", utf8("12345678")))
        val queuedUpload = queue.upload(ROOT, ROOT, FakeDocument("y.txt", utf8("y")))
        val queuedDownload = queue.download(ROOT, "$ROOT/a", download)
        runCurrent()

        queue.cancel(queuedUpload)
        queue.cancel(queuedDownload)
        assertEquals(TransferStatus.Cancelled, queue.status(queuedUpload))
        assertEquals(TransferStatus.Cancelled, queue.status(queuedDownload))
        assertTrue(download.deleted)

        gate.complete(Unit)
        runCurrent()

        assertEquals(TransferStatus.Done, queue.status(running))
        assertEquals(listOf("$ROOT/x.txt"), transfers.uploads.map { it.first })
        assertFalse("download" in transfers.calls)
    }

    @Test
    fun `cancelling a job waiting for the overwrite answer leaves the file`() = runTest {
        val transfers = FakeTransfers()
        transfers.files["$ROOT/a.txt"] = utf8("old")
        val queue = queue(transfers)

        val id = queue.upload(ROOT, ROOT, FakeDocument("a.txt", utf8("new")))
        runCurrent()
        queue.cancel(id)
        runCurrent()

        assertEquals(TransferStatus.Cancelled, queue.status(id))
        assertContentEquals(utf8("old"), transfers.files["$ROOT/a.txt"])
    }

    @Test
    fun `cancelling a finished or unknown job does nothing`() = runTest {
        val transfers = FakeTransfers()
        val queue = queue(transfers)

        val id = queue.upload(ROOT, ROOT, FakeDocument("a.txt", utf8("a")))
        runCurrent()
        queue.cancel(id)
        queue.cancel(TransferId(999))

        assertEquals(TransferStatus.Done, queue.status(id))
        assertContentEquals(utf8("a"), transfers.files["$ROOT/a.txt"])
    }

    @Test
    fun `cancelling all stops every job not finished and removes partial files`() = runTest {
        val transfers = FakeTransfers()
        transfers.files["$ROOT/a"] = utf8("0123456789")
        transfers.files["$ROOT/b.txt"] = utf8("old")
        val queue = queue(transfers)
        val running = FakeDocument("a")
        val queued = FakeDocument("c")

        val done = queue.upload(ROOT, ROOT, FakeDocument("z.txt", utf8("z")))
        runCurrent()
        transfers.gate = CompletableDeferred()
        val first = queue.download(ROOT, "$ROOT/a", running)
        val waiting = queue.upload(ROOT, ROOT, FakeDocument("b.txt", utf8("new")))
        val third = queue.download(ROOT, "$ROOT/a", queued)
        runCurrent()
        assertEquals(TransferStatus.Running, queue.status(first))

        queue.cancelAll()
        runCurrent()

        assertEquals(TransferStatus.Done, queue.status(done))
        listOf(first, waiting, third).forEach { assertEquals(TransferStatus.Cancelled, queue.status(it)) }
        assertTrue(running.deleted)
        assertTrue(queued.deleted)
        assertContentEquals(utf8("old"), transfers.files["$ROOT/b.txt"])
        assertEquals(1, transfers.calls.count { it == "download" })
    }

    @Test
    fun `when the app's scope ends, running and queued jobs end cancelled without partial files`() = runTest {
        val transfers = FakeTransfers()
        transfers.files["$ROOT/a"] = utf8("0123456789")
        transfers.gate = CompletableDeferred()
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val queue = testQueue(transfers, scope, inline())
        val running = FakeDocument("a")

        val first = queue.download(ROOT, "$ROOT/a", running)
        runCurrent()
        scope.cancel()
        runCurrent()

        assertEquals(TransferStatus.Cancelled, queue.status(first))
        assertTrue(running.deleted)

        val late = FakeDocument("late")
        val second = queue.download(ROOT, "$ROOT/a", late)
        runCurrent()

        assertEquals(TransferStatus.Cancelled, queue.status(second))
        assertTrue(late.deleted)
    }

    @Test
    fun `progress after a job ended changes nothing`() = runTest {
        val transfers = FakeTransfers()
        var progress: ((Long) -> Unit)? = null
        val capturing = object : FileTransfers by transfers {
            override suspend fun upload(
                directory: String,
                path: String,
                source: InputStream,
                overwrite: Boolean,
                onProgress: (Long) -> Unit,
            ) {
                progress = onProgress
                transfers.upload(directory, path, source, overwrite, onProgress)
            }
        }
        val queue = testQueue(capturing, backgroundScope, inline())

        val id = queue.upload(ROOT, ROOT, FakeDocument("a.txt", utf8("abcdef")))
        runCurrent()
        progress!!.invoke(2)

        assertEquals(TransferStatus.Done, queue.status(id))
        assertEquals(6, queue.job(id).bytesDone)
    }

    // Closing the local stream

    @Test
    fun `an upload the port finished stays done when the local stream fails to close`() = runTest {
        val transfers = FakeTransfers()
        transfers.files["$ROOT/a.txt"] = utf8("old")
        val queue = queue(transfers)
        val document = FakeDocument("a.txt", utf8("new content")).apply { closeFailure = IOException("close") }

        val id = queue.upload(ROOT, ROOT, document)
        runCurrent()
        queue.answerOverwrite(id, overwrite = true)
        runCurrent()

        assertEquals(TransferStatus.Done, queue.status(id))
        assertEquals(11, queue.job(id).bytesDone)
        assertContentEquals(utf8("new content"), transfers.files["$ROOT/a.txt"])
        assertEquals(0, document.openStreams)
    }

    @Test
    fun `a failed upload whose local stream also fails to close keeps the port's failure`() = runTest {
        val transfers = FakeTransfers()
        transfers.failMidway = FilesException(FilesFailure.Unreachable)
        val queue = queue(transfers)
        val document = FakeDocument("a.txt", utf8("12345678")).apply { closeFailure = IOException("close") }

        val id = queue.upload(ROOT, ROOT, document)
        runCurrent()

        assertEquals(TransferStatus.Failed(FilesFailure.Unreachable), queue.status(id))
        assertTrue(transfers.files.isEmpty())
    }

    @Test
    fun `a download whose local stream fails to close may be incomplete, so it fails and is removed`() = runTest {
        val transfers = FakeTransfers()
        transfers.files["$ROOT/a"] = utf8("0123456789")
        val queue = queue(transfers)
        val document = FakeDocument("a").apply { closeFailure = IOException("flush") }

        val id = queue.download(ROOT, "$ROOT/a", document)
        runCurrent()

        assertEquals(TransferStatus.Failed(FilesFailure.Unknown), queue.status(id))
        assertTrue(document.deleted)
        assertEquals(listOf("openOutput", "closeOutput", "delete"), document.events)
    }

    @Test
    fun `a failed download whose local stream also fails to close keeps the port's failure`() = runTest {
        val transfers = FakeTransfers()
        transfers.files["$ROOT/a"] = utf8("0123456789")
        transfers.failMidway = FilesException(FilesFailure.NotConnected)
        val queue = queue(transfers)
        val document = FakeDocument("a").apply { closeFailure = IOException("flush") }

        val id = queue.download(ROOT, "$ROOT/a", document)
        runCurrent()

        assertEquals(TransferStatus.Failed(FilesFailure.NotConnected), queue.status(id))
        assertTrue(document.deleted)
    }

    // Large backlogs and atomic cancel-all

    @Test
    fun `when the scope ends with a large backlog, every queued job is cancelled without deep recursion`() = runTest {
        val transfers = FakeTransfers()
        transfers.files["$ROOT/a"] = utf8("0123456789")
        transfers.gate = CompletableDeferred()
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val queue = testQueue(transfers, scope, inline())
        val running = FakeDocument("a")
        queue.download(ROOT, "$ROOT/a", running)
        val backlog = List(10_000) { FakeDocument("d$it") }
        backlog.forEach { queue.download(ROOT, "$ROOT/a", it) }
        runCurrent()

        scope.cancel()
        runCurrent()

        assertTrue(queue.jobs.value.all { it.status == TransferStatus.Cancelled })
        assertTrue(running.deleted)
        assertTrue(backlog.all { it.deleted })
        assertEquals(1, transfers.calls.count { it == "download" })
    }

    @Test
    fun `jobs added after the scope ended are cancelled at once`() = runTest {
        val transfers = FakeTransfers()
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val queue = testQueue(transfers, scope, inline())
        scope.cancel()

        val upload = queue.upload(ROOT, ROOT, FakeDocument("a.txt", utf8("a")))
        val document = FakeDocument("b")
        val download = queue.download(ROOT, "$ROOT/b", document)
        runCurrent()

        assertEquals(TransferStatus.Cancelled, queue.status(upload))
        assertEquals(TransferStatus.Cancelled, queue.status(download))
        assertTrue(document.deleted)
        assertTrue(transfers.calls.isEmpty())
    }

    @Test
    fun `cancelling all never lets an older queued retry start when a newer running job stops`() = runTest {
        val transfers = FakeTransfers()
        transfers.files["$ROOT/a.txt"] = utf8("old")
        // Unconfined: a cancelled job ends, and the next one would start and finish, right away.
        val scope = CoroutineScope(backgroundScope.coroutineContext + UnconfinedTestDispatcher(testScheduler))
        val queue = testQueue(transfers, scope, inline())

        val retry = queue.upload(ROOT, ROOT, FakeDocument("a.txt", utf8("new")))
        assertEquals(TransferStatus.AwaitingOverwrite, queue.status(retry))
        transfers.gate = CompletableDeferred()
        val newer = queue.upload(ROOT, ROOT, FakeDocument("b.txt", utf8("12345678")))
        assertEquals(TransferStatus.Running, queue.status(newer))
        queue.answerOverwrite(retry, overwrite = true)
        assertEquals(TransferStatus.Queued, queue.status(retry))
        transfers.gate = null

        queue.cancelAll()
        runCurrent()

        assertEquals(TransferStatus.Cancelled, queue.status(retry))
        assertEquals(TransferStatus.Cancelled, queue.status(newer))
        assertContentEquals(utf8("old"), transfers.files["$ROOT/a.txt"])
        assertFalse("$ROOT/b.txt" in transfers.files)
        assertEquals(listOf("$ROOT/a.txt" to false, "$ROOT/b.txt" to false), transfers.uploads)
    }

    @Test
    fun `when the scope ends with only jobs awaiting an overwrite answer, they end cancelled`() = runTest {
        val transfers = FakeTransfers()
        transfers.files["$ROOT/a.txt"] = utf8("old a")
        transfers.files["$ROOT/b.txt"] = utf8("old b")
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val queue = testQueue(transfers, scope, inline())

        val first = queue.upload(ROOT, ROOT, FakeDocument("a.txt", utf8("new")))
        val second = queue.upload(ROOT, ROOT, FakeDocument("b.txt", utf8("new")))
        runCurrent()
        assertEquals(TransferStatus.AwaitingOverwrite, queue.status(first))
        assertEquals(TransferStatus.AwaitingOverwrite, queue.status(second))

        scope.cancel()
        runCurrent()

        assertEquals(TransferStatus.Cancelled, queue.status(first))
        assertEquals(TransferStatus.Cancelled, queue.status(second))
        assertNull(queue.jobs.value.firstOrNull { !it.status.isFinished })
        assertContentEquals(utf8("old a"), transfers.files["$ROOT/a.txt"])
        assertContentEquals(utf8("old b"), transfers.files["$ROOT/b.txt"])
    }

    @Test
    fun `when the scope ends with only queued jobs that never began, they end cancelled and their files go`() = runTest {
        val transfers = FakeTransfers()
        transfers.files["$ROOT/a"] = utf8("a")
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        // Cleanup on its own dispatcher, as on Dispatchers.IO in the app: it runs when that does.
        val queue = testQueue(transfers, scope, StandardTestDispatcher(testScheduler))
        val documents = List(3) { FakeDocument("d$it") }

        documents.forEach { queue.download(ROOT, "$ROOT/a", it) }
        scope.cancel()
        runCurrent()

        assertTrue(queue.jobs.value.all { it.status == TransferStatus.Cancelled })
        assertTrue(documents.all { it.deleted })
        assertTrue(transfers.calls.isEmpty())
    }

    @Test
    fun `cancelling from the caller's thread hands the file removal to the cleanup dispatcher`() = runTest {
        val transfers = FakeTransfers()
        transfers.files["$ROOT/a"] = utf8("a")
        transfers.gate = CompletableDeferred()
        val queue = testQueue(transfers, backgroundScope, StandardTestDispatcher(testScheduler))
        queue.upload(ROOT, ROOT, FakeDocument("x.txt", utf8("12345678")))
        val document = FakeDocument("a")
        val queued = queue.download(ROOT, "$ROOT/a", document)
        runCurrent()

        queue.cancel(queued)

        assertEquals(TransferStatus.Cancelled, queue.status(queued))
        assertTrue(document.events.isEmpty())

        runCurrent()

        assertTrue(document.deleted)
    }

    @Test
    fun `cancelling all through the interface cancels every job of another queue`() = runTest {
        val cancelled = mutableListOf<Long>()
        val jobs = listOf(
            TransferJob(TransferId(1), TransferDirection.Upload, ROOT, "$ROOT/a", "a", status = TransferStatus.Done),
            TransferJob(TransferId(2), TransferDirection.Upload, ROOT, "$ROOT/b", "b", status = TransferStatus.Running),
            TransferJob(TransferId(3), TransferDirection.Upload, ROOT, "$ROOT/c", "c"),
        )
        val other = object : TransferQueue {
            override val jobs: StateFlow<List<TransferJob>> = MutableStateFlow(jobs)
            override val documentsInUse = MutableStateFlow(false)

            override fun uploadAll(directory: String, folder: String, documents: List<LocalDocument>) = error("not used")

            override fun download(directory: String, path: String, document: LocalDocument) = TransferId(0)

            override fun answerOverwrite(id: TransferId, overwrite: Boolean) = Unit

            override fun cancel(id: TransferId) {
                cancelled += id.value
            }

            override fun clearFinished() = Unit
        }

        other.cancelAll()

        assertEquals(listOf(3L, 2L), cancelled)
    }

    // Clear

    @Test
    fun `clearing removes finished jobs only`() = runTest {
        val transfers = FakeTransfers()
        transfers.files["$ROOT/exists.txt"] = utf8("old")
        val queue = queue(transfers)

        val done = queue.upload(ROOT, ROOT, FakeDocument("a.txt", utf8("a")))
        val failed = queue.upload(ROOT, ROOT, FakeDocument("..", utf8("a")))
        val waiting = queue.upload(ROOT, ROOT, FakeDocument("exists.txt", utf8("new")))
        runCurrent()
        transfers.gate = CompletableDeferred()
        val running = queue.upload(ROOT, ROOT, FakeDocument("r.txt", utf8("12345678")))
        val queued = queue.upload(ROOT, ROOT, FakeDocument("q.txt", utf8("q")))
        val cancelled = queue.upload(ROOT, ROOT, FakeDocument("c.txt", utf8("c")))
        runCurrent()
        queue.cancel(cancelled)

        queue.clearFinished()

        assertEquals(listOf(waiting, running, queued), queue.jobs.value.map { it.id })
        assertFalse(queue.jobs.value.any { it.id == done || it.id == failed })
    }

    // Server profile and connection generation binding

    @Test
    fun `disconnect during final close preserves successful uploads and downloads`() = runTest {
        val states = MutableStateFlow<ConnectionState>(connectedState(ServerProfileId("a"), 1))
        val transfers = FakeTransfers()
        val queue = DefaultTransferQueue(transfers, backgroundScope, inline(), states)
        val source = FakeDocument("a.txt", utf8("data"), sizeBytes = null).apply {
            onClose = { states.value = ConnectionState.Idle }
        }
        val upload = queue.upload(ROOT, ROOT, source)
        runCurrent()
        assertEquals(TransferStatus.Done, queue.status(upload))
        assertEquals(4L, queue.job(upload).totalBytes)
        assertContentEquals(utf8("data"), transfers.files["$ROOT/a.txt"])

        states.value = connectedState(ServerProfileId("a"), 2)
        val target = FakeDocument("target").apply { onClose = { states.value = ConnectionState.Idle } }
        val download = queue.download(ROOT, "$ROOT/a.txt", target)
        runCurrent()
        assertEquals(TransferStatus.Done, queue.status(download))
        assertEquals(4L, queue.job(download).bytesDone)
        assertContentEquals(utf8("data"), target.content)
    }

    @Test
    fun `cancel all retains document grants through queued cleanup even after clearing history`() = runTest {
        val cleanup = TestCoroutineScheduler()
        val transfers = FakeTransfers().apply { gate = CompletableDeferred() }
        val queue = testQueue(transfers, backgroundScope, StandardTestDispatcher(cleanup))
        queue.upload(ROOT, ROOT, FakeDocument("running", utf8("data")))
        val target = FakeDocument("target")
        queue.download(ROOT, "$ROOT/data", object : LocalDocument by target {
            override fun delete(): Boolean {
                assertTrue(queue.documentsInUse.value)
                return target.delete()
            }
        })
        runCurrent()
        queue.cancelAll()
        runCurrent()
        queue.clearFinished()

        assertTrue(queue.jobs.value.isEmpty())
        assertTrue(queue.documentsInUse.value)
        assertFalse(target.deleted)
        cleanup.runCurrent()
        assertTrue(target.deleted)
        assertFalse(queue.documentsInUse.value)
    }

    @Test
    fun `metadata runs in FIFO order and cancel all keeps cancelled rows without querying the tail`() = runTest {
        val transfers = FakeTransfers()
        val queue = queue(transfers)
        val gate = CompletableDeferred<Unit>()
        var lookupCancelled = false
        var accesses = 0
        val slow = object : LocalDocument by FakeDocument("slow", utf8("private")) {
            override val name: String get() { accesses++; return "slow" }
            override val sizeBytes: Long get() { accesses++; return 7L }
            override suspend fun prepareUpload() {
                assertEquals(listOf("$ROOT/first" to false, "$ROOT/second" to false), transfers.uploads)
                try {
                    gate.await()
                } finally {
                    lookupCancelled = true
                }
            }
        }
        var lookups = 0
        val untouched = object : LocalDocument by FakeDocument("last") {
            override suspend fun prepareUpload() { lookups++ }
            override val name: String get() { lookups++; return "last" }
            override val sizeBytes: Long get() { lookups++; return 1L }
        }
        val ids = queue.uploadAll(ROOT, ROOT, listOf(FakeDocument("first"), FakeDocument("second"), slow, untouched))
        assertEquals(ids, queue.jobs.value.map { it.id })
        assertEquals(TransferStatus.Queued, queue.status(ids.last()))
        assertTrue(queue.documentsInUse.value)
        assertTrue(transfers.calls.isEmpty())
        runCurrent()
        assertEquals(TransferStatus.Running, queue.status(ids[2]))
        assertEquals(0, accesses)
        queue.cancelAll()
        runCurrent()
        assertTrue(lookupCancelled)
        assertEquals(0, accesses)
        assertEquals(TransferStatus.Done, queue.status(ids[0]))
        assertEquals(TransferStatus.Done, queue.status(ids[1]))
        assertEquals(TransferStatus.Cancelled, queue.status(ids[2]))
        assertEquals(TransferStatus.Cancelled, queue.status(ids[3]))
        assertEquals(0, lookups)
        assertFalse(queue.documentsInUse.value)

        val fresh = queue.upload(ROOT, ROOT, FakeDocument("fresh", utf8("ok")))
        runCurrent()
        assertEquals(TransferStatus.Done, queue.status(fresh))
        gate.complete(Unit)
        runCurrent()
        assertEquals(listOf("$ROOT/first", "$ROOT/second", "$ROOT/fresh"), transfers.uploads.map { it.first })
    }

    @Test
    fun `cancel a queued download during a slow upload query deletes immediately without consulting metadata`() = runTest {
        val cleanup = TestCoroutineScheduler()
        val transfers = FakeTransfers()
        val queue = testQueue(transfers, backgroundScope, StandardTestDispatcher(cleanup))
        val gate = CompletableDeferred<Unit>()
        val waiting = queue.upload(ROOT, ROOT, object : LocalDocument by FakeDocument("slow") {
            override suspend fun prepareUpload() = gate.await()
        })
        runCurrent()
        val target = FakeDocument("target")
        val slow = object : LocalDocument by target {
            override val name: String get() = error("downloads do not need metadata")
            override val sizeBytes: Long get() = error("downloads do not need metadata")
        }
        val id = queue.download(ROOT, "$ROOT/data", slow)
        assertEquals(TransferStatus.Queued, queue.status(id))
        queue.cancel(id)
        assertEquals(TransferStatus.Cancelled, queue.status(id))
        assertTrue(transfers.calls.isEmpty())
        assertTrue(queue.documentsInUse.value)
        assertFalse(target.deleted)
        cleanup.runCurrent()
        assertEquals(TransferStatus.Running, queue.status(waiting))
        assertEquals(listOf("delete"), target.events)
        queue.cancel(waiting)
        runCurrent()
        cleanup.runCurrent()
        assertEquals(listOf("delete"), target.events)
        assertFalse(queue.documentsInUse.value)
    }

    @Test
    fun `provider metadata lookup does not lock out cancellation`() = runTest {
        val queue = queue(FakeTransfers())
        lateinit var running: TransferId
        lateinit var queued: TransferId
        fun cancelFromAnotherThread(id: TransferId) {
            val cancelled = FutureTask { queue.cancel(id) }
            thread(isDaemon = true) { cancelled.run() }
            cancelled.get(3, TimeUnit.SECONDS)
        }
        val document = object : LocalDocument by FakeDocument("three") {
            override val name: String get() {
                cancelFromAnotherThread(queued)
                return "three"
            }
            override val sizeBytes: Long get() {
                cancelFromAnotherThread(running)
                return 0L
            }
        }
        running = queue.upload(ROOT, ROOT, document)
        queued = queue.upload(ROOT, ROOT, FakeDocument("two"))
        runCurrent()
        assertEquals(TransferStatus.Cancelled, queue.status(queued))
        assertEquals(TransferStatus.Cancelled, queue.status(running))
    }

    @Test
    fun `switching servers cancels the active lookup and skips the entire stale tail`() = runTest {
        val states = MutableStateFlow<ConnectionState>(connectedState(ServerProfileId("a"), 1))
        val transfers = FakeTransfers()
        val queue = DefaultTransferQueue(transfers, backgroundScope, inline(), states)
        val gate = CompletableDeferred<Unit>()
        var lookups = 0
        var stopped = false
        val document = object : LocalDocument by FakeDocument("from-a") {
            override suspend fun prepareUpload() {
                lookups++
                try {
                    gate.await()
                } finally {
                    stopped = true
                }
            }
        }
        queue.uploadAll(ROOT, ROOT, listOf(document, document))
        runCurrent()
        assertEquals(1, lookups)
        states.value = connectedState(ServerProfileId("b"), 2)
        val fresh = queue.upload(ROOT, ROOT, FakeDocument("from-b"))
        runCurrent()
        assertEquals(TransferStatus.Done, queue.status(fresh))
        assertTrue(stopped, "the old query must be cancelled before its provider returns")
        gate.complete(Unit)
        runCurrent()
        assertEquals(1, lookups)
        assertEquals(listOf("$ROOT/from-b" to false), transfers.uploads)
        assertEquals(listOf(fresh), queue.jobs.value.map { it.id })
        assertFalse(queue.documentsInUse.value)
    }

    @Test
    fun `one picker selection never rebinds later documents after a switch during metadata lookup`() = runTest {
        val states = MutableStateFlow<ConnectionState>(connectedState(ServerProfileId("a"), 1))
        val transfers = FakeTransfers()
        val queue = DefaultTransferQueue(transfers, backgroundScope, inline(), states)
        val presenter = DefaultTransferPresenter(ROOT, ROOT, queue, backgroundScope)
        val first = object : LocalDocument by FakeDocument("first") {
            override val name: String get() {
                states.value = connectedState(ServerProfileId("b"), 2)
                return "first"
            }
        }
        var queries = 0
        val stale = FakeDocument("second", utf8("for-a"))
        val second = object : LocalDocument by stale {
            override suspend fun prepareUpload() { queries++ }
            override val name: String get() { queries++; return "second" }
            override val sizeBytes: Long get() { queries++; return 1L }
        }
        presenter.onIntent(TransferIntent.Upload(listOf(first, second)))
        runCurrent()
        val switched = states.value as ConnectionState.Connected
        assertEquals(ServerProfileId("b"), switched.server.profileId)
        assertEquals(2L, switched.generation)
        assertTrue(stale.events.isEmpty())
        assertTrue(transfers.calls.isEmpty())
        assertEquals(0, queries)
        assertTrue(queue.jobs.value.isEmpty())
        assertFalse(queue.documentsInUse.value)
    }

    @Test
    fun `a replacement generation hides the old queue before the observer runs and cleans unstarted downloads`() = runTest {
        val server = ServerProfileId("server-a")
        val states = MutableStateFlow<ConnectionState>(connectedState(server, 1))
        val transfers = FakeTransfers()
        val queue = DefaultTransferQueue(transfers, backgroundScope, inline(), states)
        val old = FakeDocument("a.txt")
        queue.download(ROOT, "$ROOT/a.txt", old)

        states.value = connectedState(server, 2)
        assertTrue(queue.jobs.value.isEmpty())
        val next = queue.upload(ROOT, ROOT, FakeDocument("b.txt", utf8("ok")))
        assertEquals(listOf(next), queue.jobs.value.map { it.id })
        runCurrent()

        assertEquals(listOf("delete"), old.events)
        assertEquals(listOf("upload"), transfers.calls)
        assertEquals(TransferStatus.Done, queue.status(next))
    }

    @Test
    fun `a switch while the provider resolves the upload name cannot send bytes to the new server`() = runTest {
        val states = MutableStateFlow<ConnectionState>(connectedState(ServerProfileId("a"), 1))
        val transfers = FakeTransfers()
        val queue = DefaultTransferQueue(transfers, backgroundScope, inline(), states)
        val document = object : LocalDocument by FakeDocument("a.txt", utf8("private-a")) {
            override val name: String
                get() {
                    states.value = connectedState(ServerProfileId("b"), 2)
                    return "a.txt"
                }
        }
        queue.upload(ROOT, ROOT, document)
        runCurrent()

        assertTrue(queue.jobs.value.isEmpty())
        assertTrue(transfers.calls.isEmpty())
    }

    @Test
    fun `jobs are tagged with the standing server profile and connection generation`() = runTest {
        val serverA = ServerProfileId("server-a")
        val states = MutableStateFlow<ConnectionState>(connectedState(serverA, generation = 3))
        val transfers = FakeTransfers().apply { files["$ROOT/dl.txt"] = utf8("data") }
        val queue = DefaultTransferQueue(transfers, backgroundScope, inline(), connectionState = states)

        val up = queue.upload(ROOT, ROOT, FakeDocument("up.txt", utf8("hi")))
        val down = queue.download(ROOT, "$ROOT/dl.txt", FakeDocument("dl.txt"))
        runCurrent()

        with(queue.job(up)) {
            assertEquals(serverA, serverProfileId)
            assertEquals(3L, connectionGeneration)
            assertEquals(TransferStatus.Done, status)
        }
        with(queue.job(down)) {
            assertEquals(serverA, serverProfileId)
            assertEquals(3L, connectionGeneration)
            assertEquals(TransferStatus.Done, status)
        }
    }

    @Test
    fun `queuing while not connected fails as not connected and removes picked download file`() = runTest {
        val states = MutableStateFlow<ConnectionState>(ConnectionState.Idle)
        val transfers = FakeTransfers()
        val queue = DefaultTransferQueue(transfers, backgroundScope, inline(), connectionState = states)
        val downloadDoc = FakeDocument("dl.txt")

        val up = queue.upload(ROOT, ROOT, FakeDocument("up.txt", utf8("hi")))
        val down = queue.download(ROOT, "$ROOT/dl.txt", downloadDoc)
        runCurrent()

        assertEquals(TransferStatus.Failed(FilesFailure.NotConnected), queue.status(up))
        assertEquals(TransferStatus.Failed(FilesFailure.NotConnected), queue.status(down))
        assertNull(queue.job(up).serverProfileId)
        assertNull(queue.job(up).connectionGeneration)
        assertTrue(downloadDoc.deleted)
        assertTrue(transfers.calls.isEmpty())
    }

    @Test
    fun `switching from server A to server B never runs or displays server A jobs`() = runTest {
        val serverA = ServerProfileId("server-a")
        val serverB = ServerProfileId("server-b")
        val states = MutableStateFlow<ConnectionState>(connectedState(serverA, generation = 1))
        val transfers = FakeTransfers().apply {
            files["$ROOT/exists.txt"] = utf8("old-a")
            files["$ROOT/dl.bin"] = utf8("0123456789")
        }
        val queue = DefaultTransferQueue(transfers, backgroundScope, inline(), connectionState = states)

        // Done job and AwaitingOverwrite job on Server A.
        queue.upload(ROOT, ROOT, FakeDocument("done.txt", utf8("d")))
        val awaiting = queue.upload(ROOT, ROOT, FakeDocument("exists.txt", utf8("new-a")))
        runCurrent()
        assertEquals(TransferStatus.AwaitingOverwrite, queue.status(awaiting))

        // Running download, queued upload, and queued download on Server A.
        val gate = CompletableDeferred<Unit>()
        transfers.gate = gate
        val runningDoc = FakeDocument("running.bin")
        val queuedDownDoc = FakeDocument("queued.bin")
        queue.download(ROOT, "$ROOT/dl.bin", runningDoc)
        queue.upload(ROOT, ROOT, FakeDocument("queued.txt", utf8("q")))
        queue.download(ROOT, "$ROOT/dl.bin", queuedDownDoc)
        runCurrent()
        val callsBeforeSwitch = transfers.calls.size

        // Switch directly to Server B (gen 2).
        transfers.gate = null
        states.value = connectedState(serverB, generation = 2)
        runCurrent()

        assertTrue(queue.jobs.value.isEmpty(), "Server B must not display any Server A job")
        assertTrue(runningDoc.deleted, "running Server A download partial must be cleaned up")
        assertTrue(queuedDownDoc.deleted, "queued Server A download partial must be cleaned up")
        assertEquals(callsBeforeSwitch, transfers.calls.size, "no Server A queued job may start on Server B")
        assertFalse("$ROOT/queued.txt" in transfers.files)

        // Answering the stale Server A overwrite prompt does nothing on Server B.
        queue.answerOverwrite(awaiting, overwrite = true)
        runCurrent()
        assertTrue(queue.jobs.value.isEmpty())
        assertEquals(callsBeforeSwitch, transfers.calls.size)
        assertContentEquals(utf8("old-a"), transfers.files["$ROOT/exists.txt"])

        // A new job on Server B is tagged with Server B and runs cleanly.
        val onB = queue.upload(ROOT, ROOT, FakeDocument("from-b.txt", utf8("b")))
        runCurrent()
        assertEquals(listOf(onB), queue.jobs.value.map { it.id })
        assertEquals(serverB, queue.job(onB).serverProfileId)
        assertEquals(2L, queue.job(onB).connectionGeneration)
        assertEquals(TransferStatus.Done, queue.status(onB))
    }

    @Test
    fun `answering overwrite synchronously after a server switch never runs against the new server`() = runTest {
        val serverA = ServerProfileId("server-a")
        val serverB = ServerProfileId("server-b")
        val states = MutableStateFlow<ConnectionState>(connectedState(serverA, generation = 1))
        val transfers = FakeTransfers().apply { files["$ROOT/exists.txt"] = utf8("old") }
        val queue = DefaultTransferQueue(transfers, backgroundScope, inline(), connectionState = states)

        val awaiting = queue.upload(ROOT, ROOT, FakeDocument("exists.txt", utf8("new")))
        runCurrent()
        assertEquals(TransferStatus.AwaitingOverwrite, queue.status(awaiting))

        // Switch to Server B and answer BEFORE the collector coroutine runs.
        states.value = connectedState(serverB, generation = 2)
        assertTrue(queue.jobs.value.isEmpty())
        queue.answerOverwrite(awaiting, overwrite = true)
        runCurrent()

        assertTrue(queue.jobs.value.isEmpty())
        assertEquals(1, transfers.uploads.size, "must not upload again against Server B")
        assertContentEquals(utf8("old"), transfers.files["$ROOT/exists.txt"])
    }

    @Test
    fun `disconnecting fails stale-generation jobs and reconnecting on a new generation never runs them`() = runTest {
        val serverA = ServerProfileId("server-a")
        val states = MutableStateFlow<ConnectionState>(connectedState(serverA, generation = 1))
        val transfers = FakeTransfers().apply {
            files["$ROOT/exists.txt"] = utf8("old")
            files["$ROOT/dl.bin"] = utf8("0123456789")
        }
        val queue = DefaultTransferQueue(transfers, backgroundScope, inline(), connectionState = states)

        val awaiting = queue.upload(ROOT, ROOT, FakeDocument("exists.txt", utf8("new")))
        runCurrent()
        assertEquals(TransferStatus.AwaitingOverwrite, queue.status(awaiting))

        transfers.gate = CompletableDeferred()
        val runningDoc = FakeDocument("dl.bin")
        val running = queue.download(ROOT, "$ROOT/dl.bin", runningDoc)
        val queued = queue.upload(ROOT, ROOT, FakeDocument("next.txt", utf8("n")))
        runCurrent()

        // Disconnect (Idle).
        transfers.gate = null
        states.value = ConnectionState.Idle
        runCurrent()

        assertEquals(TransferStatus.Failed(FilesFailure.NotConnected), queue.status(awaiting))
        assertEquals(TransferStatus.Failed(FilesFailure.NotConnected), queue.status(running))
        assertEquals(TransferStatus.Failed(FilesFailure.NotConnected), queue.status(queued))
        assertTrue(runningDoc.deleted)

        // Reconnect same profile on generation 2: gen-1 jobs do not run, new gen-2 job does.
        states.value = connectedState(serverA, generation = 2)
        runCurrent()
        queue.answerOverwrite(awaiting, overwrite = true)
        runCurrent()
        assertFalse("$ROOT/next.txt" in transfers.files)
        assertContentEquals(utf8("old"), transfers.files["$ROOT/exists.txt"])

        val gen2 = queue.upload(ROOT, ROOT, FakeDocument("gen2.txt", utf8("2")))
        runCurrent()
        assertEquals(serverA, queue.job(gen2).serverProfileId)
        assertEquals(2L, queue.job(gen2).connectionGeneration)
        assertEquals(TransferStatus.Done, queue.status(gen2))

        // Connecting Server B later clears Server A's finished history too.
        states.value = connectedState(ServerProfileId("server-b"), generation = 3)
        runCurrent()
        assertTrue(queue.jobs.value.isEmpty())
    }

    @Test
    fun `a stale queue snapshot cannot authorize an overwrite or download on another connection`() = runTest {
        val connection = ServiceConnection(backgroundScope)
        connection.connect()
        runCurrent()
        val first = connection.sessions.last().files
        first.addDirectory(ROOT)
        first.addFile("$ROOT/a.txt", utf8("old-a"))
        // The manager can switch between the queue's last check and withConnection. Keep the
        // queue's view on A to force the port to enforce the binding itself.
        val snapshot = MutableStateFlow(connection.manager.state.value)
        val queue = DefaultTransferQueue(ConnectionFileService(connection.manager), backgroundScope, inline(), snapshot)
        val upload = queue.upload(ROOT, ROOT, FakeDocument("a.txt", utf8("private-a")))
        runCurrent()
        assertEquals(TransferStatus.AwaitingOverwrite, queue.status(upload))

        connection.connect(OTHER_PROFILE)
        runCurrent()
        val second = connection.sessions.last().files
        second.addDirectory(ROOT)
        second.addFile("$ROOT/a.txt", utf8("old-b"))
        val opens = connection.sftpOpens.size
        queue.answerOverwrite(upload, overwrite = true)
        val document = FakeDocument("a.txt")
        val download = queue.download(ROOT, "$ROOT/a.txt", document)
        runCurrent()

        assertEquals(TransferStatus.Failed(FilesFailure.NotConnected), queue.status(upload))
        assertEquals(TransferStatus.Failed(FilesFailure.NotConnected), queue.status(download))
        assertEquals(listOf("delete"), document.events)
        assertEquals(opens, connection.sftpOpens.size)
        assertContentEquals(utf8("old-b"), second.content("$ROOT/a.txt"))
    }

    @Test
    fun `after a successful stat the byte transfer still checks the enqueue pin`() = runTest {
        val managerScope = CoroutineScope(backgroundScope.coroutineContext + UnconfinedTestDispatcher(testScheduler))
        val connection = ServiceConnection(managerScope)
        connection.connect()
        runCurrent()
        connection.sessions.last().files.apply {
            addDirectory(ROOT)
            addFile("$ROOT/a.txt", utf8("from-a"))
        }
        val snapshot = MutableStateFlow(connection.manager.state.value)
        val queue = DefaultTransferQueue(ConnectionFileService(connection.manager), backgroundScope, inline(), snapshot)
        val target = FakeDocument("target")
        val switching = object : LocalDocument by target {
            override fun openOutput(): java.io.OutputStream {
                connection.manager.connect(OTHER_PROFILE)
                val active = connection.manager.state.value as ConnectionState.Connected
                assertEquals(OTHER_PROFILE.id, active.server.profileId)
                connection.sessions.last().files.apply {
                    addDirectory(ROOT)
                    addFile("$ROOT/a.txt", utf8("from-b"))
                }
                return target.openOutput()
            }
        }
        val download = queue.download(ROOT, "$ROOT/a.txt", switching)
        runCurrent()
        assertEquals(TransferStatus.Failed(FilesFailure.NotConnected), queue.status(download))
        assertEquals(listOf("openOutput", "closeOutput", "delete"), target.events)
        assertEquals(listOf(connection.sessions.first()), connection.sftpOpens)
    }

    @Test
    fun `a stuck SFTP open is hidden on the new server before the old runner unwinds`() = runTest {
        val connection = ServiceConnection(backgroundScope)
        connection.connect()
        runCurrent()
        val queue = DefaultTransferQueue(ConnectionFileService(connection.manager), backgroundScope, inline(), connection.manager.state)
        val presenter: TransferPresenter = DefaultTransferPresenter(ROOT, ROOT, queue, backgroundScope)
        val gate = CompletableDeferred<Unit>()
        connection.sftpGate = gate
        val document = FakeDocument("data.txt")
        queue.download(ROOT, "$ROOT/data.txt", document)
        runCurrent()
        assertEquals(TransferStatus.Running, presenter.state.value.jobs.single().status)

        try {
            connection.connect(OTHER_PROFILE)
            runCurrent()
            assertTrue(presenter.state.value.jobs.isEmpty())
            assertTrue(queue.documentsInUse.value)
        } finally {
            gate.complete(Unit)
            runCurrent()
        }
        assertEquals(listOf("delete"), document.events)
        assertFalse(queue.documentsInUse.value)
    }

    @Test
    fun `switching servers end to end with ConnectionFileService never touches server B`() = runTest {
        val connection = ServiceConnection(backgroundScope)
        connection.connect(SERVICE_PROFILE)
        runCurrent()
        val serverAFiles = connection.sessions.last().files
        serverAFiles.addDirectory(ROOT)
        serverAFiles.addFile("$ROOT/exists.txt", utf8("server-a-old"))

        val service = ConnectionFileService(connection.manager)
        val queue = DefaultTransferQueue(service, backgroundScope, inline(), connectionState = connection.manager.state)

        // AwaitingOverwrite on Server A.
        val awaiting = queue.upload(ROOT, ROOT, FakeDocument("exists.txt", utf8("for-a")))
        runCurrent()
        assertEquals(TransferStatus.AwaitingOverwrite, queue.status(awaiting))

        // Queue another upload on Server A while SFTP open is gated so it's mid-flight on Server A.
        val gate = CompletableDeferred<Unit>()
        connection.sftpGate = gate
        queue.upload(ROOT, ROOT, FakeDocument("queued-a.txt", utf8("secret-for-a")))
        queue.upload(ROOT, ROOT, FakeDocument("second-a.txt", utf8("secret-for-a-2")))
        runCurrent()

        // Switch to Server B while Server A's transfer is in flight.
        connection.sftpGate = null
        connection.connect(OTHER_PROFILE)
        runCurrent()
        val serverBFiles = connection.sessions.last().files
        serverBFiles.addDirectory(ROOT)
        serverBFiles.addFile("$ROOT/exists.txt", utf8("server-b-untouched"))
        gate.complete(Unit)
        runCurrent()

        assertTrue(queue.jobs.value.isEmpty())
        assertFalse(serverBFiles.exists("$ROOT/queued-a.txt"))
        assertFalse(serverBFiles.exists("$ROOT/second-a.txt"))
        assertContentEquals(utf8("server-b-untouched"), serverBFiles.content("$ROOT/exists.txt"))

        // A fresh upload on Server B works and writes only to Server B.
        val onB = queue.upload(ROOT, ROOT, FakeDocument("b-only.txt", utf8("hello-b")))
        runCurrent()
        assertEquals(TransferStatus.Done, queue.status(onB))
        assertEquals(OTHER_PROFILE.id, queue.job(onB).serverProfileId)
        assertContentEquals(utf8("hello-b"), serverBFiles.content("$ROOT/b-only.txt"))
        assertFalse(serverAFiles.exists("$ROOT/b-only.txt"))
    }
}
