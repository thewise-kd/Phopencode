package io.github.thewisekd.phopencode.core.api_http.message

import io.github.thewisekd.phopencode.core.api.ApiError
import io.github.thewisekd.phopencode.core.api.ApiException
import io.github.thewisekd.phopencode.core.api.InboxContent
import io.github.thewisekd.phopencode.core.api.Prompt
import io.github.thewisekd.phopencode.core.api.PromptImage
import io.github.thewisekd.phopencode.core.api_http.base.HttpTransport
import io.github.thewisekd.phopencode.core.api_http.base.TestServer
import io.github.thewisekd.phopencode.core.api_http.base.assertApiError
import io.github.thewisekd.phopencode.core.model.Message
import io.github.thewisekd.phopencode.core.model.SessionId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockResponseBody
import okio.BufferedSink

class AttachmentEchoTest {
    private val session = SessionId("ses_echo")

    @Test
    fun `four maximum images echoed without shrinking survive prompt and inbox`() = runTest {
        val images = List(4) { PromptImage(ByteArray(4 * 1024 * 1024), "image/png", "$it.png") }
        TestServer().use { t ->
            // This server puts the actual Base64 from each request URI into payload.files[].data.
            t.server.dispatcher = MessageServer().apply { givenSession(session) }
            val api = HttpMessageApi(t.transport)
            val item = api.prompt(session, Prompt("hi", images = images))
            assertTrue(t.server.takeRequest().body!!.size > HttpTransport.DEFAULT_MAX_RESPONSE_BYTES)
            assertEquals(InboxContent.User("hi", images.map { it.name }), item.content)
            assertEquals(item, api.inbox(session).single())
            assertEquals(2, t.server.requestCount)
        }
    }

    @Test
    fun `chunked history discounts only file data and keeps quoted text and paths`() = runTest {
        val data = "A".repeat(32 * 1024)
        val page = """{"data":[{"id":"m","type":"user","text":"\"files\":[{\"data\":\"keep\"}]",
            "files":[{"name":"one","data" : "$data"},{"data":"$data","source":{"uri":"two"}}]}]}"""
        TestServer(maxResponseBytes = 256).use { t ->
            t.server.enqueue(MockResponse.Builder().chunkedBody(page, 113).build())
            val api = HttpMessageApi(t.transport)
            val user = assertIs<Message.User>(api.list(session).items.single())
            assertEquals(""""files":[{"data":"keep"}]""", user.text)
            assertEquals(listOf("one", "two"), user.files)

            val nested = """{"data":[{"id":"m","type":"user","text":"","metadata":{"files":[{"data":"$data"}]}}]}"""
            t.enqueue(body = nested)
            val error = assertFailsWith<ApiException> { api.list(session) }
            assertEquals(ApiError.MalformedResponse, error.error)
            assertTrue(error.responseTooLarge)
        }
    }

    @Test
    fun `the inbox still enforces its byte cap on everything except the echo`() = runTest {
        fun inbox(data: String) = """{"data":[{"id":"m","type":"user","payload":{"text":"ç","files":[{"data":"$data","name":"x"}]}}]}"""
        val body = inbox("+/8=".repeat(2048))
        val retained = inbox("").encodeToByteArray().size.toLong()
        TestServer(maxResponseBytes = retained).use { t ->
            val api = HttpMessageApi(t.transport)
            t.enqueue(body = body)
            assertEquals(InboxContent.User("ç", listOf("x")), api.inbox(session).single().content)
            t.enqueue(body = "$body ")
            val failure = assertFailsWith<ApiException> { api.inbox(session) }
            assertTrue(failure.responseTooLarge)
        }
    }

    @Test
    fun `discarded data also has a hard limit without Content-Length`() = runTest {
        TestServer().use { t ->
            val response = object : MockResponseBody {
                override val contentLength = -1L

                override fun writeTo(sink: BufferedSink) {
                    sink.writeUtf8("""{"data":[{"id":"m","type":"user","payload":{"text":"","files":[{"data":"""")
                    val block = ByteArray(8192) { 'A'.code.toByte() }
                    repeat(10_000) { sink.write(block) }
                    sink.writeUtf8("""","name":"one"}]}}]}""")
                }
            }
            t.server.enqueue(MockResponse.Builder().body(response).build())
            val error = assertFailsWith<ApiException> { HttpMessageApi(t.transport).inbox(session) }
            assertEquals(ApiError.MalformedResponse, error.error)
            assertTrue(error.responseTooLarge)
        }
    }

    @Test
    fun `a malformed escape in ignored attachment data still fails decoding`() = runTest {
        TestServer().use { t ->
            t.enqueue(body = """{"data":[{"id":"m","type":"user","payload":{"text":"","files":[{"data":"a\q"}]}}]}""")
            assertApiError(ApiError.MalformedResponse) { HttpMessageApi(t.transport).inbox(session) }
        }
    }
}
