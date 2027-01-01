package io.github.thewisekd.phopencode.core.api_http.event.stream

import io.github.thewisekd.phopencode.core.api.ApiError
import io.github.thewisekd.phopencode.core.api.ApiException
import io.github.thewisekd.phopencode.core.api_http.base.ApiRequest
import io.github.thewisekd.phopencode.core.api_http.base.AttachmentFilter
import io.github.thewisekd.phopencode.core.api_http.base.AttachmentPath
import io.github.thewisekd.phopencode.core.api_http.base.HttpMethod
import io.github.thewisekd.phopencode.core.api_http.base.HttpTransport
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import okio.Buffer
import okio.BufferedSource
import okio.ByteString.Companion.encodeUtf8

/**
 * Opens `GET /api/event` through [transport], so the stream gets the same auth, logging and
 * [HttpTransport.close] as every other call.
 *
 * Each connection reads its body on [readerDispatcher], one blocking read at a time, and hands
 * items over through a small buffer. Closing a connection cancels its call, which breaks off a read
 * in progress, and waits for the reader to end.
 *
 * @param types The server event types to ask for; empty asks for all. Sent as one `types`
 *   parameter per type, sorted.
 * @param maxEventBytes Largest event accepted, and about the longest line; a larger one counts as
 *   [ApiError.MalformedResponse].
 * @param maxBufferedBytes Largest total UTF-8 bytes of queued items on the SSE channel before the
 *   reader applies backpressure. One valid event still passes when the buffer is empty.
 */
internal class HttpSseConnector(
    private val transport: HttpTransport,
    private val types: Set<String> = emptySet(),
    private val maxEventBytes: Int = SseParser.DEFAULT_MAX_EVENT_BYTES,
    private val maxBufferedBytes: Long = DEFAULT_MAX_BUFFERED_BYTES,
    private val readerDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val measure: (String) -> Long = ::utf8Size,
) : SseConnector {
    private val readers = AtomicInteger()
    private val maxBufferedObserved = AtomicLong(0L)

    init {
        require(maxEventBytes > 0) { "maxEventBytes must be positive" }
        require(maxBufferedBytes > 0L) { "maxBufferedBytes must be positive" }
    }

    /** Readers of connections handed out that have not ended yet, started or not; for tests. */
    val activeReaders: Int
        get() = readers.get()

    /** Peak total UTF-8 bytes queued on an open connection's channel at once; for tests. */
    val bufferedBytesHighWater: Long
        get() = maxBufferedObserved.get()

    override val isClosed: Boolean
        get() = transport.isClosed

    override suspend fun open(): SseConnection {
        val request = transport.toOkHttp(
            ApiRequest(HttpMethod.GET, listOf("api", "event"), query = types.sorted().map { TYPES_PARAMETER to it }),
        ).newBuilder()
            .header("Accept", EVENT_STREAM)
            .header("Cache-Control", "no-cache")
            .build()
        val call = transport.newCall(request)
        val response = try {
            call.await()
        } catch (e: IOException) {
            throw ApiException(transport.errorFor(e))
        }
        try {
            if (transport.isClosed) throw ApiException(ApiError.Closed)
            if (!response.isSuccessful) throw ApiException(transport.errorFor(response))
            val contentType = response.body.contentType()
            if (contentType?.type != "text" || contentType.subtype != "event-stream") {
                throw ApiException(ApiError.MalformedResponse)
            }
            return Connection(call, response)
        } catch (e: Throwable) {
            response.close()
            call.cancel()
            throw e
        }
    }

    private class Queued(val item: SseItem, val bytes: Long) {
        private val released = AtomicBoolean(false)

        fun claimRelease(): Boolean = bytes > 0L && released.compareAndSet(false, true)
    }

    private fun recordHighWater(bytes: Long) {
        maxBufferedObserved.accumulateAndGet(bytes, ::maxOf)
    }

    private inner class Connection(private val call: Call, private val response: Response) : SseConnection {
        private val bufferedBytes = AtomicLong(0L)
        private val spaceFreed = Channel<Unit>(Channel.CONFLATED)
        private val items = Channel<Queued>(BUFFERED_ITEMS, onUndeliveredElement = ::release)
        // Counted from here, not from when the reader gets a thread, so that a connection handed out
        // always has its reader counted. ATOMIC runs read's finally even if transport shutdown
        // cancels the scope before launch or before dispatch. Only the reader closes the response.
        private val reader: Job = readers.incrementAndGet().let {
            transport.streamReaders.launch(readerDispatcher, start = CoroutineStart.ATOMIC) { read() }
        }

        private fun release(queued: Queued) {
            if (queued.claimRelease()) {
                bufferedBytes.addAndGet(-queued.bytes)
                spaceFreed.trySend(Unit)
            }
        }

        private suspend fun awaitBelowLimit() {
            while (bufferedBytes.get() >= maxBufferedBytes) {
                spaceFreed.receive()
            }
        }

        private suspend fun awaitSpaceFor(bytes: Long) {
            while (true) {
                val current = bufferedBytes.get()
                if (current == 0L || current + bytes <= maxBufferedBytes) return
                spaceFreed.receive()
            }
        }

        private suspend fun enqueue(item: SseItem, bytes: Long) {
            if (bytes > 0L) {
                awaitSpaceFor(bytes)
                val queued = Queued(item, bytes)
                val after = bufferedBytes.addAndGet(bytes)
                recordHighWater(after)
                var sent = false
                try {
                    items.send(queued)
                    sent = true
                } finally {
                    if (!sent) release(queued)
                }
            } else {
                items.send(Queued(item, 0L))
            }
        }

        private suspend fun read() {
            try {
                currentCoroutineContext().ensureActive()
                val parser = SseParser(maxEventBytes)
                val sizer = SseItemSizer(measure)
                val source = response.body.source()
                var attachments = AttachmentFilter(AttachmentPath.Event)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    awaitBelowLimit()
                    val line = source.readSseLine(maxEventBytes.toLong() + LINE_OVERHEAD, attachments, parser.firstLine) {
                        items.trySend(Queued(SseLineRead, 0L))
                    } ?: break
                    if (line.isEmpty()) attachments = AttachmentFilter(AttachmentPath.Event)
                    val item = parser.feed(line)
                    if (item != null) {
                        enqueue(item, sizer.bytes(item))
                    } else {
                        // Only a sign of life: if the buffer is full, what is in it tells the same.
                        items.trySend(Queued(SseLineRead, 0L))
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // Errors are not caught by type: a reader must end the stream, never the process.
                items.close(ApiException(transport.errorFor(e)))
            } finally {
                items.close(if (transport.isClosed) ApiException(ApiError.Closed) else null)
                spaceFreed.close()
                try {
                    response.close()
                } finally {
                    readers.decrementAndGet()
                }
            }
        }

        override suspend fun next(): SseItem? {
            val result = items.receiveCatching()
            result.getOrNull()?.let { queued ->
                release(queued)
                return queued.item
            }
            result.exceptionOrNull()?.let { throw ApiException((it as? ApiException)?.error ?: ApiError.Unexpected()) }
            return null
        }

        override suspend fun close() {
            withContext(NonCancellable) {
                call.cancel()
                reader.cancelAndJoin()
                items.cancel()
            }
        }
    }

    companion object {
        private const val TYPES_PARAMETER = "types"
        private const val EVENT_STREAM = "text/event-stream"

        /** Room for `data: ` and a `\r`, so a line holding a largest event still fits. */
        private const val LINE_OVERHEAD: Long = 8

        /** Enough to ride out a burst while the collector is busy, small enough to cost nothing. */
        private const val BUFFERED_ITEMS = 64

        /**
         * Largest total UTF-8 bytes queued on the SSE channel at once: holds two max-size events or
         * a burst of smaller ones without letting 64 large events fill memory.
         */
        const val DEFAULT_MAX_BUFFERED_BYTES: Long = 16L * 1024 * 1024
    }
}

/** Per reader: the parser reuses the same id reference until another id line arrives. */
internal class SseItemSizer(private val measure: (String) -> Long) {
    private var lastId: String? = null
    private var idBytes = 0L

    fun bytes(item: SseItem): Long = when (item) {
        is SseEvent -> {
            if (item.id !== lastId) {
                lastId = item.id
                idBytes = item.id?.let(measure) ?: 0L
            }
            measure(item.data) + (item.type?.let(measure) ?: 0L) + idBytes
        }
        is SseComment -> measure(item.text)
        SseLineRead -> 0L
    }
}

/** The event stream of this transport's server; see [EventStream] and [HttpSseConnector]. */
internal fun HttpTransport.eventStream(
    types: Set<String> = emptySet(),
    policy: ReconnectPolicy = ReconnectPolicy(),
): EventStream = EventStream(HttpSseConnector(this, types), policy)

private val DATA_PREFIX = "data:".encodeUtf8()
private val UTF8_BOM = "\uFEFF".encodeUtf8()

/**
 * Reads one line ending in `\n` or `\r\n`, without its ending; null at the end of the body. Bytes
 * after the last line ending are dropped, as the spec drops an event the body cut off.
 *
 * Calls [onProgress] each time more bytes of a line still unfinished arrive, so that a long line on
 * a slow link is not taken for silence.
 */
private fun BufferedSource.readSseLine(
    limit: Long,
    attachments: AttachmentFilter,
    firstLine: Boolean,
    onProgress: () -> Unit,
): String? {
    val line = Buffer()
    var offset = 0L
    while (request(1)) {
        val end = minOf(buffer.size, 8192L)
        val newline = buffer.indexOf('\n'.code.toByte(), 0, end)
        var count = if (newline == -1L) end else newline
        // Account for the optional BOM even if split across reads. Leave it in the line for
        // SseParser to remove exactly once, and don't count it against the line limit.
        if (firstLine && line.size < UTF8_BOM.size) {
            val bytes = minOf(count, UTF8_BOM.size - line.size)
            line.write(buffer, bytes)
            count -= bytes
            if (line.rangeEquals(0, UTF8_BOM)) offset = UTF8_BOM.size.toLong()
        }
        // Read even a split prefix incrementally so each arrival signals progress. Only data
        // lines contribute JSON; comments, IDs and event names must pass through untouched.
        if (line.size < offset + DATA_PREFIX.size) {
            val prefix = minOf(count, offset + DATA_PREFIX.size - line.size)
            line.write(buffer, prefix)
            count -= prefix
        }
        if (line.rangeEquals(offset, DATA_PREFIX)) attachments.copy(buffer, count, line) else line.write(buffer, count)
        if (line.size - offset > limit || attachments.skipped > AttachmentPath.Event.allowance) {
            throw ApiException(ApiError.MalformedResponse)
        }
        if (newline != -1L) {
            skip(1)
            return line.readUtf8().removeSuffix("\r")
        }
        onProgress()
    }
    return null
}

/** Sends this call; cancelling the caller cancels it, and a reply that comes too late is closed. */
private suspend fun Call.await(): Response = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    enqueue(
        object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                continuation.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                continuation.resume(response) { _, value, _ -> value.close() }
            }
        },
    )
}
