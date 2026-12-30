package io.github.thewisekd.phopencode.core.api_http.base

import io.github.thewisekd.phopencode.core.api.ApiError
import io.github.thewisekd.phopencode.core.api.ApiException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.builtins.serializer
import mockwebserver3.MockResponse
import mockwebserver3.MockResponseBody
import mockwebserver3.MockWebServer
import mockwebserver3.SocketEffect
import okhttp3.Call
import okhttp3.Dispatcher
import okhttp3.MediaType
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.BufferedSink
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer

/** A body still arriving when the transport closes ends the call with Closed, error body or not. */
class BodyReadTest {
    private val info = ApiRequest(HttpMethod.GET, listOf("api", "info"))

    /** Headers at once, then the body at 64 bytes a second: reading it takes far longer than the test. */
    private fun slow(status: Int): MockResponse = MockResponse.Builder()
        .code(status)
        .body("""{"message":"${"x".repeat(10_000)}"}""")
        .throttleBody(64, 1, TimeUnit.SECONDS)
        .build()

    private suspend fun TestServer.closeWhileReading(status: Int): ApiError = withContext(Dispatchers.IO) {
        server.enqueue(slow(status))
        val call = async { assertFailsWith<ApiException> { transport.execute(info) } }
        server.takeRequest(5, TimeUnit.SECONDS)
        delay(300) // The headers are in; the body is being read.
        transport.close()
        val failure = withTimeout(5_000) { call.await() }
        assertNull(failure.cause)
        assertTrue(failure.requestEnqueued, "status $status")
        failure.error
    }

    @Test
    fun `closing while an error body is read gives Closed`() = runTest {
        for (status in listOf(400, 404, 409, 500)) {
            TestServer().use { t -> assertEquals(ApiError.Closed, t.closeWhileReading(status), "status $status") }
        }
    }

    @Test
    fun `closing while a reply body is read gives Closed`() = runTest {
        TestServer().use { t -> assertEquals(ApiError.Closed, t.closeWhileReading(200)) }
    }

    @Test
    fun `cancelling the coroutine while an error body is read stays a CancellationException`() = runTest {
        TestServer().use { t ->
            withContext(Dispatchers.IO) {
                t.server.enqueue(slow(500))
                var thrown: Throwable? = null
                val call = async(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        t.transport.receive(info, String.serializer())
                    } catch (e: Throwable) {
                        thrown = e
                        throw e
                    }
                }
                t.server.takeRequest(5, TimeUnit.SECONDS)
                delay(300)
                call.cancel()
                withTimeout(5_000) { call.join() }
                assertIs<CancellationException>(thrown)
            }
        }
    }

    @Test
    fun `an error body that breaks off on an open transport keeps the status error`() = runTest {
        TestServer().use { t ->
            t.server.enqueue(
                MockResponse.Builder()
                    .code(409)
                    .body("""{"message":"${"x".repeat(100_000)}"}""")
                    .onResponseBody(SocketEffect.CloseSocket())
                    .build(),
            )
            assertEquals(ApiError.Conflict(null), apiError { t.transport.execute(info) })
        }
    }

    private class TestFatalError : Error("synthetic error")

    private fun chunkedBody(payload: String): MockResponse = MockResponse.Builder()
        .code(200)
        .chunkedBody(payload, 17)
        .build()

    @Test
    fun `2xx bodies at the response byte cap succeed and one byte over fails as MalformedResponse`() = runTest {
        val cap = 128L
        val exact = "a".repeat(cap.toInt())
        val over = "a".repeat(cap.toInt() + 1)
        TestServer(maxResponseBytes = cap).use { t ->
            // Fixed Content-Length at cap passes; one byte over fails.
            t.enqueue(status = 200, body = exact)
            assertEquals(exact, t.transport.execute(info).body.decodeToString())
            t.enqueue(status = 200, body = over)
            val fixed = assertFailsWith<ApiException> { t.transport.execute(info) }
            assertEquals(ApiError.MalformedResponse, fixed.error)
            assertTrue(fixed.responseTooLarge)

            // Chunked (unknown Content-Length) at cap passes; one byte over fails.
            t.server.enqueue(chunkedBody(exact))
            assertEquals(exact, t.transport.execute(info).body.decodeToString())
            t.server.enqueue(chunkedBody(over))
            val chunked = assertFailsWith<ApiException> { t.transport.execute(info) }
            assertEquals(ApiError.MalformedResponse, chunked.error)
            assertTrue(chunked.responseTooLarge)
        }
    }

    @Test
    fun `an unbounded streaming 2xx body fails fast as MalformedResponse instead of filling memory`() = runTest {
        val cap = 1024L
        val bytesWritten = java.util.concurrent.atomic.AtomicLong()
        TestServer(maxResponseBytes = cap).use { t ->
            t.server.enqueue(
                MockResponse.Builder()
                    .code(200)
                    .body(
                        object : MockResponseBody {
                            override val contentLength: Long = -1L

                            override fun writeTo(sink: BufferedSink) {
                                val chunk = ByteArray(4096) { 'x'.code.toByte() }
                                // Would write 400 MiB if unbounded; cancellation stops it early.
                                repeat(100_000) {
                                    sink.write(chunk)
                                    sink.flush()
                                    bytesWritten.addAndGet(chunk.size.toLong())
                                }
                            }
                        },
                    )
                    .build(),
            )
            val error = withContext(Dispatchers.IO) {
                withTimeout(5_000) { apiError { t.transport.execute(info) } }
            }
            assertEquals(ApiError.MalformedResponse, error)
            assertTrue(bytesWritten.get() < 10L * 1024 * 1024, "stream was not aborted early: ${bytesWritten.get()} bytes")
        }
    }

    @Test
    fun `the default transport accepts 16 MiB and aborts a response one byte over`() = runTest {
        val cap = 16L * 1024 * 1024
        assertEquals(cap, HttpTransport.DEFAULT_MAX_RESPONSE_BYTES)
        fun body(size: Long) = object : MockResponseBody {
            override val contentLength = size

            override fun writeTo(sink: BufferedSink) {
                val chunk = ByteArray(8192)
                repeat((size / chunk.size).toInt()) { sink.write(chunk) }
                sink.write(chunk, 0, (size % chunk.size).toInt())
            }
        }

        MockWebServer().use { server ->
            server.start()
            val call = AtomicReference<Call>()
            val transport = HttpTransport(server.url("/"), BasicCredentials(TEST_PASSWORD)) {
                addInterceptor { chain ->
                    call.set(chain.call())
                    chain.proceed(chain.request())
                }
            }
            transport.use {
                server.enqueue(MockResponse.Builder().body(body(cap)).build())
                assertEquals(cap, transport.execute(info).body.size.toLong())

                server.enqueue(MockResponse.Builder().body(body(cap + 1)).build())
                val failure = assertFailsWith<ApiException> { transport.execute(info) }
                assertEquals(ApiError.MalformedResponse, failure.error)
                assertTrue(failure.responseTooLarge)
                assertTrue(call.get().isCanceled(), "the size cap must abort the call")
            }
        }
    }

    @Test
    fun `normal EOF must match the length declared by a replacement body`() = runTest {
        for (declared in listOf(1L, 10L)) {
            TestServer {
                addInterceptor { chain ->
                    val response = chain.proceed(chain.request())
                    val body = response.body.source().asResponseBody(contentLength = declared)
                    response.newBuilder().body(body).build()
                }
            }.use { t ->
                t.enqueue(body = "[]")
                assertEquals(ApiError.Network, apiError { t.transport.execute(info) }, "declared $declared")
            }
        }
    }

    @Test
    fun `ReplyCallback does not swallow Error subclasses thrown while reading a response`() = runTest {
        val boom = TestFatalError()
        val uncaught = AtomicReference<Throwable?>()
        val sawUncaught = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "test-error-callback").apply {
                uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, throwable ->
                    uncaught.set(throwable)
                    sawUncaught.countDown()
                }
            }
        }
        try {
            TestServer(
                configure = {
                    dispatcher(Dispatcher(executor))
                    addInterceptor { chain ->
                        val response = chain.proceed(chain.request())
                        val throwingBody = object : ResponseBody() {
                            override fun contentType(): MediaType? = response.body.contentType()

                            override fun contentLength(): Long = -1L

                            override fun source(): BufferedSource = object : Source {
                                override fun read(sink: Buffer, byteCount: Long): Long = throw boom

                                override fun timeout(): Timeout = Timeout.NONE

                                override fun close() = response.body.close()
                            }.buffer()
                        }
                        response.newBuilder().body(throwingBody).build()
                    }
                },
            ).use { t ->
                t.enqueue(status = 200, body = "{}")
                val thrown = withContext(Dispatchers.IO) {
                    withTimeout(5_000) {
                        assertFailsWith<TestFatalError> { t.transport.execute(info) }
                    }
                }
                assertSame(boom, thrown)
                assertTrue(sawUncaught.await(5, TimeUnit.SECONDS), "Error should not be swallowed on callback thread")
                assertSame(boom, uncaught.get())
            }
        } finally {
            executor.shutdownNow()
        }
    }
}
