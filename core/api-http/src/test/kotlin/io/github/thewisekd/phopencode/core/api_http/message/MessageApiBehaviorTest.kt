package io.github.thewisekd.phopencode.core.api_http.message

import io.github.thewisekd.phopencode.core.api.ApiError
import io.github.thewisekd.phopencode.core.api.ApiException
import io.github.thewisekd.phopencode.core.api.InboxContent
import io.github.thewisekd.phopencode.core.api.InboxItem
import io.github.thewisekd.phopencode.core.api.Prompt
import io.github.thewisekd.phopencode.core.api.PromptDelivery
import io.github.thewisekd.phopencode.core.api.PromptImage
import io.github.thewisekd.phopencode.core.api_http.base.ApiRequest
import io.github.thewisekd.phopencode.core.api_http.base.HttpMethod
import io.github.thewisekd.phopencode.core.api_http.base.TestServer
import io.github.thewisekd.phopencode.core.api_http.base.assertApiError
import io.github.thewisekd.phopencode.core.api_http.base.fixture
import io.github.thewisekd.phopencode.core.model.AssistantBlock
import io.github.thewisekd.phopencode.core.model.FileDiff
import io.github.thewisekd.phopencode.core.model.Message
import io.github.thewisekd.phopencode.core.model.MessageId
import io.github.thewisekd.phopencode.core.model.ModelRef
import io.github.thewisekd.phopencode.core.model.SessionId
import io.github.thewisekd.phopencode.core.model.SessionOutcome
import io.github.thewisekd.phopencode.core.model.ToolContent
import io.github.thewisekd.phopencode.core.model.ToolStatus
import io.github.thewisekd.phopencode.core.model.VcsFile
import io.github.thewisekd.phopencode.core.model.VcsFileStatus
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.SocketEffect

class MessageApiBehaviorTest {
    private val session = SessionId("ses_1")

    @Test
    fun `images are bounded by MIME size and count before encoding`() {
        val limit = 4 * 1024 * 1024
        val image = PromptImage(ByteArray(limit), "image/png", "test.png")
        val four = Prompt("", images = List(4) { image })
        assertEquals(4, four.images.size)
        assertFailsWith<IllegalArgumentException> { four.copy(images = four.images + image) }
        assertFailsWith<IllegalArgumentException> { PromptImage(ByteArray(limit + 1), "image/png", "x") }
        assertFailsWith<IllegalArgumentException> { PromptImage(byteArrayOf(), "image/png", "x") }
        for (mime in listOf("text/plain", "image/gif", "image/svg+xml", "image/png;base64", "image/jpg")) {
            assertFailsWith<IllegalArgumentException> { PromptImage(byteArrayOf(1), mime, "x") }
        }
        assertFailsWith<IllegalArgumentException> { Prompt("", files = listOf("DATA:image/gif;base64,AA==")) }
    }

    @Test
    fun `a mutable list cannot smuggle a fifth image onto the wire`() = runTest {
        val image = PromptImage(byteArrayOf(1), "image/png", "test.png")
        val images = MutableList(4) { image }
        val prompt = Prompt("", images = images)
        images += image
        TestServer().use { t ->
            t.enqueue(body = Recordings.prompts.first().responseBody)
            assertFailsWith<IllegalArgumentException> { HttpMessageApi(t.transport).prompt(session, prompt) }
            assertEquals(0, t.server.requestCount)
        }
    }

    @Test
    fun `images follow paths as named data URLs with standard padded base64`() = runTest {
        val prompt = Prompt(
            "hi", listOf("src/a.kt"), listOf("plan"), listOf("report"), PromptDelivery.Queue, resume = false,
            images = listOf(
                PromptImage(byteArrayOf(-5, -1), "image/jpeg", "a.jpg"),
                PromptImage(byteArrayOf(1), "image/webp", "b.webp"),
            ),
        )
        TestServer().use { t ->
            t.enqueue(body = Recordings.prompts.first().responseBody)
            HttpMessageApi(t.transport).prompt(session, prompt)
            val request = t.server.takeRequest()
            assertEquals("POST", request.method)
            assertEquals("/api/session/ses_1/prompt", request.target)
            assertEquals(
                """{"text":"hi","files":[{"uri":"src/a.kt"},{"uri":"data:image/jpeg;base64,+/8=","name":"a.jpg"},""" +
                    """{"uri":"data:image/webp;base64,AQ==","name":"b.webp"}],"agents":[{"name":"plan"}],""" +
                    """"skills":[{"id":"report"}],"delivery":"queue","resume":false}""",
                request.body!!.utf8(),
            )
        }
    }

    @Test
    fun `image-only prompt keeps the name but no image data in the inbox or logs`() = runTest {
        val bytes = "private".encodeToByteArray()
        val image = PromptImage(bytes, "image/png", "private.png")
        val prompt = Prompt("", images = listOf(image))
        val uri = "data:image/png;base64,cHJpdmF0ZQ=="
        TestServer().use { t ->
            t.enqueue(
                body = """{"data":{"id":"msg_1","type":"user","payload":{"text":"","files":[
                    {"data":"cHJpdmF0ZQ==","mime":"image/png","source":{"type":"inline"},"name":"private.png"}]}}}""",
            )
            val item = HttpMessageApi(t.transport).prompt(session, prompt)
            assertEquals("""{"text":"","files":[{"uri":"$uri","name":"private.png"}]}""", t.server.takeRequest().body!!.utf8())
            assertEquals(InboxContent.User("", listOf("private.png")), item.content)
            assertEquals(1, t.logger.lines.size)
            val printed = "$image $prompt ${t.logger.lines}"
            for (secret in listOf("private", "base64", "cHJpdmF0ZQ==", bytes.contentToString())) {
                assertFalse(printed.contains(secret))
            }
        }
        image.clear()
        assertTrue(bytes.all { it == 0.toByte() })
    }

    @Test
    fun `an echoed data URL never becomes an attachment path`() = runTest {
        val uri = "data:image/png;base64,cHJpdmF0ZQ=="
        val item = listOne(
            """{"id":"m","type":"user","text":"","files":[{"source":{"type":"uri","uri":"$uri"},"name":"pic.png"},
                {"uri":"$uri"}]}""",
        )
        assertEquals(listOf("pic.png"), assertIs<Message.User>(item).files)
    }

    private suspend fun listOne(json: String): Message = TestServer().use { t ->
        t.enqueue(body = """{"data":[$json],"cursor":{}}""")
        HttpMessageApi(t.transport).list(session).items.single()
    }

    @Test
    fun `a recorded prompt answer becomes the inbox item`() = runTest {
        TestServer().use { t ->
            t.enqueue(body = fixture("delivery/http/02-prompt.json"))
            val item = HttpMessageApi(t.transport).prompt(session, Prompt("Begin."))
            assertEquals(
                InboxItem(
                    id = MessageId("msg_00000000000000000000000063"),
                    sessionId = SessionId("ses_00000000000000000000000020"),
                    createdAt = Instant.fromEpochMilliseconds(1700000033991),
                    content = InboxContent.User("Begin."),
                    delivery = PromptDelivery.Steer,
                ),
                item,
            )
            assertEquals("/api/session/ses_1/prompt", t.server.takeRequest().target)
        }
    }

    @Test
    fun `every recorded prompt answer decodes, with its delivery`() = runTest {
        for (exchange in Recordings.prompts) {
            TestServer().use { t ->
                t.enqueue(body = exchange.responseBody)
                val item = HttpMessageApi(t.transport).prompt(SessionId(exchange.sessionId), Prompt("x"))
                assertEquals(SessionId(exchange.sessionId), item.sessionId, "$exchange")
                assertTrue(item.content is InboxContent.User, "$exchange")
                assertTrue(item.delivery != null, "$exchange")
            }
        }
    }

    @Test
    fun `inbox answers keep attachments, other types and unknown deliveries`() = runTest {
        val body = """{"data":{"id":"msg_1","sessionID":"ses_1","time":{"created":1},"type":"user","payload":{
            "text":"t","files":[{"data":"aGk=","mime":"text/plain","source":{"type":"uri","uri":"src/a.kt"}},
            {"data":"aGk=","mime":"text/plain","source":{"type":"inline"},"name":"pasted.txt"}],
            "agents":[{"name":"plan"}],"skills":[{"id":"report","name":"Report"}]},"delivery":"later"}}"""
        TestServer().use { t ->
            t.enqueue(body = body)
            t.enqueue(body = """{"data":{"id":"msg_2","sessionID":"ses_1","time":{"created":1},"type":"move","payload":{},"delivery":"queue"}}""")
            t.enqueue(body = """{"data":{"id":"msg_3","sessionID":"ses_1","time":{"created":1},"type":"synthetic","payload":{"text":"s"},"delivery":"queue"}}""")
            val api = HttpMessageApi(t.transport)

            val user = api.prompt(session, Prompt("t"))
            assertEquals(InboxContent.User("t", listOf("src/a.kt", "pasted.txt"), listOf("plan"), listOf("report")), user.content)
            assertNull(user.delivery)
            assertEquals(InboxContent.Unknown("move"), api.prompt(session, Prompt("t")).content)
            assertEquals(InboxContent.Synthetic("s"), api.prompt(session, Prompt("t")).content)
        }
    }

    @Test
    fun `server errors map to typed errors`() = runTest {
        TestServer().use { t ->
            t.enqueue(status = 404, body = fixture("startup/http/03-unknown-session.json"))
            assertApiError(ApiError.NotFound) { HttpMessageApi(t.transport).prompt(session, Prompt("hello")) }
            t.enqueue(status = 409, body = """{"_tag":"SessionBusyError","message":"Session is busy"}""")
            assertApiError(ApiError.Conflict("Session is busy")) { HttpMessageApi(t.transport).commitRevert(session) }
        }
    }

    @Test
    fun `a body that does not fit is MalformedResponse`() = runTest {
        TestServer().use { t ->
            val api = HttpMessageApi(t.transport)
            t.enqueue(body = """{"data":{"not":"a list"}}""")
            assertApiError(ApiError.MalformedResponse) { api.list(session) }
            t.enqueue(body = """{"data":[{"type":"user","text":"no id"}]}""")
            assertApiError(ApiError.MalformedResponse) { api.list(session) }
            t.enqueue(body = """{"data":{"id":"msg_1","type":"user","payload":{}}}""")
            assertApiError(ApiError.MalformedResponse) { api.prompt(session, Prompt("x")) }
            t.enqueue(body = """{"data":{"snapshot":"s"}}""")
            assertApiError(ApiError.MalformedResponse) { api.stageRevert(session, MessageId("msg_1")) }
            t.enqueue(body = """{"data":[{"file":"a"}]}""")
            assertApiError(ApiError.MalformedResponse) { api.turnDiff(session) }
        }
    }

    @Test
    fun `unknown message types, blocks and tool states stay visible as unknown`() = runTest {
        val unknown = listOne("""{"id":"msg_1","time":{"created":5},"type":"hologram","glow":true}""")
        assertEquals(Message.Unknown(MessageId("msg_1"), session, Instant.fromEpochMilliseconds(5), "hologram"), unknown)

        val assistant = assertIs<Message.Assistant>(
            listOne(
                """{"id":"msg_2","time":{"created":1},"type":"assistant","agent":"build","model":{"id":"m","providerID":"p"},
                "content":[{"type":"image","url":"x"},{"type":"tool","id":"c1","name":"x","state":{"status":"paused","input":{}},"time":{"created":1}},
                {"type":"tool","id":"c2","name":"x","state":{"status":"streaming","input":"{\"pa"},"time":{"created":1}},
                {"type":"tool","id":"c3","name":"x","state":{"status":"running","input":{},"metadata":{}},"time":{"created":1}},
                {"type":"tool","id":"c4","name":"x","state":{"status":"completed","input":{},"content":[{"type":"file","uri":"file:///a.png","mime":"image/png","name":"a.png"},{"type":"audio"}]},"time":{"created":1}}]}""",
            ),
        )
        assertEquals(AssistantBlock.Unknown("image"), assistant.blocks[0])
        val tools = assistant.blocks.drop(1).map { it as AssistantBlock.Tool }
        assertEquals(ToolStatus.Unknown("paused"), tools[0].status)
        assertEquals(ToolStatus.Streaming, tools[1].status)
        assertEquals(io.github.thewisekd.phopencode.core.model.DataValue.Text("{\"pa"), tools[1].input)
        assertEquals(ToolStatus.Running, tools[2].status)
        assertEquals(
            listOf(ToolContent.File("file:///a.png", "image/png", "a.png"), ToolContent.Unknown("audio")),
            tools[3].content,
        )
    }

    @Test
    fun `a known type whose shape changed is kept as unknown rather than failing the page`() = runTest {
        val odd = listOne("""{"id":"msg_1","time":{"created":1},"type":"user","text":{"rich":true}}""")
        assertEquals(Message.Unknown(MessageId("msg_1"), session, Instant.fromEpochMilliseconds(1), "user"), odd)

        val oddTime = listOne("""{"id":"msg_2","time":{"created":"yesterday"},"type":"user","text":"hi"}""")
        assertEquals(Message.User(MessageId("msg_2"), session, null, "hi"), oddTime)
    }

    @Test
    fun `the remaining message types decode`() = runTest {
        val t0 = Instant.fromEpochMilliseconds(1)
        assertEquals(
            Message.System(MessageId("m"), session, t0, "rules"),
            listOne("""{"id":"m","time":{"created":1},"type":"system","text":"rules"}"""),
        )
        assertEquals(
            Message.SkillInvoked(MessageId("m"), session, t0, "Report"),
            listOne("""{"id":"m","time":{"created":1},"type":"skill","skill":"report","name":"Report","text":"body"}"""),
        )
        assertEquals(
            Message.LocationSwitched(MessageId("m"), session, t0, "/srv/other"),
            listOne("""{"id":"m","time":{"created":1},"type":"location-switched","location":{"directory":"/srv/other"}}"""),
        )
        assertEquals(
            Message.ModelSwitched(MessageId("m"), session, t0, ModelRef("p", "b", "high"), ModelRef("p", "a")),
            listOne(
                """{"id":"m","time":{"created":1},"type":"model-switched","model":{"id":"b","providerID":"p","variant":"high"},
                "previous":{"id":"a","providerID":"p"}}""",
            ),
        )
        assertEquals(
            Message.Idle(MessageId("m"), session, t0, SessionOutcome.Unknown("paused")),
            listOne("""{"id":"m","time":{"created":1},"type":"idle","outcome":"paused"}"""),
        )
        assertEquals(
            Message.User(MessageId("m"), session, t0, "hi", listOf("notes.txt"), listOf("plan"), listOf("report")),
            listOne(
                """{"id":"m","time":{"created":1},"type":"user","text":"hi",
                "files":[{"data":"aGk=","mime":"text/plain","source":{"type":"uri","uri":"notes.txt"}}],
                "agents":[{"name":"plan"}],"skills":[{"id":"report","name":"Report"}]}""",
            ),
        )
    }

    @Test
    fun `costs keep their exact decimal text, and a missing cost is not free`() = runTest {
        val exact = assertIs<Message.Assistant>(
            listOne(
                """{"id":"m","time":{"created":1},"type":"assistant","agent":"a","model":{"id":"m","providerID":"p"},"content":[],
                "cost":0.1000000000000000055511151231257827,"tokens":{"input":12345678901234567890123,"output":1,"reasoning":0,"cache":{"read":0,"write":0}}}""",
            ),
        )
        assertEquals("0.1000000000000000055511151231257827", exact.usage!!.cost.toString())
        assertEquals("12345678901234567890123".toBigInteger(), exact.usage!!.input)

        val noCost = assertIs<Message.Assistant>(
            listOne(
                """{"id":"m","time":{"created":1},"type":"assistant","agent":"a","model":{"id":"m","providerID":"p"},"content":[],
                "tokens":{"input":3,"output":1,"reasoning":0,"cache":{"read":0,"write":0}}}""",
            ),
        )
        assertNull(noCost.usage!!.cost)
        assertTrue(noCost.usage!!.hasMissingCost)

        val absurd = assertIs<Message.Assistant>(
            listOne(
                """{"id":"m","time":{"created":1},"type":"assistant","agent":"a","model":{"id":"m","providerID":"p"},"content":[],
                "cost":1e999999999,"tokens":{"input":1e999999999,"output":-1,"reasoning":0,"cache":{"read":0,"write":0}}}""",
            ),
        )
        assertNull(absurd.usage, "counters that are not plain non-negative integers are not a report")
    }

    @Test
    fun `a turn diff and a staged revert map every field`() = runTest {
        TestServer().use { t ->
            val api = HttpMessageApi(t.transport)
            t.enqueue(
                body = """{"data":[{"file":"a.bin","patch":"","additions":0,"deletions":0,"status":"deleted"},
                {"file":"b","patch":"p","additions":1,"deletions":2,"status":"renamed","more":true},
                {"file":"c","patch":"p","additions":1,"deletions":0,"status":"copied"}]}""",
            )
            assertEquals(
                listOf(
                    FileDiff(VcsFile("a.bin", VcsFileStatus.Deleted, 0, 0), ""),
                    FileDiff(VcsFile("b", VcsFileStatus.Renamed, 1, 2), "p"),
                    FileDiff(VcsFile("c", VcsFileStatus.Unknown("copied"), 1, 0), "p"),
                ),
                api.turnDiff(session, from = MessageId("msg_1"), to = MessageId("msg_2"), context = 3),
            )
            assertEquals("/api/session/ses_1/diff?from=msg_1&to=msg_2&context=3", t.server.takeRequest().target)

            t.enqueue(body = fixture("diff-revert/http/14-revert-stage-files.json"))
            val revert = api.stageRevert(session, MessageId("msg_00000000000000000000000081"), files = true)
            assertEquals("000000000000000000000000000000000000000b", revert.snapshot)
            assertEquals(VcsFile("tracked.txt", VcsFileStatus.Modified, 0, 1), revert.files.single().file)
            assertTrue(revert.files.single().patch!!.contains("-gamma"))
        }
    }

    @Test
    fun `nothing a user typed reaches the log`() = runTest {
        TestServer().use { t ->
            t.enqueue(body = fixture("delivery/http/02-prompt.json"))
            t.enqueue(status = 204)
            val api = HttpMessageApi(t.transport)
            api.prompt(session, Prompt("secret prompt text", files = listOf("private/path.txt")))
            api.command(session, "review", "secret command text")
            val lines = t.logger.lines.joinToString("\n")
            assertEquals(2, t.logger.lines.size)
            assertFalse(lines.contains("secret"))
            assertFalse(lines.contains("private"))
            assertFalse(lines.contains("Begin."))
        }
    }

    @Test
    fun `text and image prompts each use a fresh connection while inbox GETs reuse theirs`() = runTest {
        TestServer().use { t ->
            val inbox = """{"data":[]}"""
            t.enqueue(body = inbox)
            repeat(2) { t.enqueue(body = Recordings.prompts.first().responseBody) }
            t.enqueue(body = inbox)

            val api = HttpMessageApi(t.transport)
            api.inbox(session)
            api.prompt(session, Prompt("hello"))
            val image = PromptImage(byteArrayOf(1), "image/png", "test.png")
            api.prompt(session, Prompt("", images = listOf(image)))
            api.inbox(session)

            val getConnection = t.server.takeRequest().connectionIndex
            val textConnection = t.server.takeRequest().connectionIndex
            val imageConnection = t.server.takeRequest().connectionIndex
            assertNotEquals(getConnection, textConnection)
            assertNotEquals(getConnection, imageConnection)
            assertNotEquals(textConnection, imageConnection)
            assertEquals(getConnection, t.server.takeRequest().connectionIndex)
        }
    }

    @Test
    fun `a prompt on a closed transport was never enqueued`() = runTest {
        TestServer().use { t ->
            val api = HttpMessageApi(t.transport)
            t.transport.close()
            val failure = assertFailsWith<ApiException> { api.prompt(session, Prompt("hello")) }
            assertEquals(ApiError.Closed, failure.error)
            assertFalse(failure.requestEnqueued)
            assertNull(failure.cause)
            assertEquals(0, t.server.requestCount)
        }
    }

    @Test
    fun `closing after the server reads a prompt reports that it was enqueued`() = runTest {
        TestServer().use { t ->
            t.server.enqueue(MockResponse.Builder().headersDelay(30, TimeUnit.SECONDS).build())
            val failure = withContext(Dispatchers.IO) {
                val call = async {
                    assertFailsWith<ApiException> { HttpMessageApi(t.transport).prompt(session, Prompt("hello")) }
                }
                val request = t.server.takeRequest(5, TimeUnit.SECONDS)
                assertEquals("/api/session/ses_1/prompt", request?.target)
                assertEquals("""{"text":"hello"}""", request?.body?.utf8())
                t.transport.close()
                withTimeout(5_000) { call.await() }
            }
            assertEquals(ApiError.Closed, failure.error)
            assertTrue(failure.requestEnqueued)
            assertNull(failure.cause)
            assertEquals(1, t.server.requestCount)
        }
    }

    /** Prime the pool, then read the next request in full and close its socket without answering. */
    private suspend fun TestServer.dropAfterReading() {
        enqueue(body = "{}")
        server.enqueue(MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build())
        enqueue(status = 204)
        transport.execute(ApiRequest(HttpMethod.GET, listOf("api", "info")))
    }

    @Test
    fun `calls that start work or change history are sent at most once`() = runTest {
        val once: Map<String, suspend HttpMessageApi.() -> Unit> = mapOf(
            "prompt" to { prompt(session, Prompt("hello")) },
            "image" to { prompt(session, Prompt("", images = listOf(PromptImage(byteArrayOf(1), "image/png", "x.png")))) },
            "command" to { command(session, "review") },
            "stageRevert" to { stageRevert(session, MessageId("msg_1")) },
            "commitRevert" to { commitRevert(session) },
            "cancelRevert" to { cancelRevert(session) },
        )
        for ((name, call) in once) {
            TestServer().use { t ->
                t.dropAfterReading()
                assertApiError(ApiError.Network) { HttpMessageApi(t.transport).call() }
                assertEquals(2, t.server.requestCount, name)
            }
        }
    }

    @Test
    fun `switching agent or model sets a value, so it may be resent`() = runTest {
        val repeatable: Map<String, suspend HttpMessageApi.() -> Unit> = mapOf(
            "switchAgent" to { switchAgent(session, "plan") },
            "switchModel" to { switchModel(session, ModelRef("p", "m")) },
        )
        for ((name, call) in repeatable) {
            TestServer().use { t ->
                t.dropAfterReading()
                HttpMessageApi(t.transport).call()
                assertEquals(3, t.server.requestCount, name)
            }
        }
    }

    @Test
    fun `IDs that could change the route are refused before sending`() = runTest {
        TestServer().use { t ->
            val api = HttpMessageApi(t.transport)
            assertIs<ApiError.BadRequest>(
                io.github.thewisekd.phopencode.core.api_http.base.apiError { api.prompt(SessionId(".."), Prompt("x")) },
            )
            assertIs<ApiError.BadRequest>(
                io.github.thewisekd.phopencode.core.api_http.base.apiError { api.list(SessionId("")) },
            )
            assertEquals(0, t.server.requestCount)
        }
    }
}
