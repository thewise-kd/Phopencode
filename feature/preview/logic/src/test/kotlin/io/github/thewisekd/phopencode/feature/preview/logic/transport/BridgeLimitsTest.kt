package io.github.thewisekd.phopencode.feature.preview.logic.transport

import io.github.thewisekd.phopencode.feature.preview.logic.contract.BridgeProblem
import io.github.thewisekd.phopencode.feature.preview.logic.contract.PreviewBridge
import io.github.thewisekd.phopencode.feature.preview.logic.contract.PreviewBridgeFactory
import io.github.thewisekd.phopencode.feature.preview.logic.contract.PreviewException
import io.github.thewisekd.phopencode.feature.preview.logic.contract.PreviewFailure
import java.io.InputStream
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.junit.jupiter.api.Timeout

/**
 * The bridge's limits and typed failures: one bad connection, from a client or from the dev server,
 * cannot hang the bridge or grow without bound, and what went wrong on a relayed connection is
 * reported as a [BridgeProblem] without any text.
 */
@Timeout(30)
class BridgeLimitsTest {
    private val seen = CopyOnWriteArrayList<String>()
    private val closers = mutableListOf<AutoCloseable>()

    @AfterTest
    fun tearDown() = closers.reversed().forEach { runCatching { it.close() } }

    private fun <T : AutoCloseable> T.closing(): T = also { closers += it }

    private fun devServer(respond: (head: String, input: InputStream, socket: Socket) -> Unit) = DevServer { socket ->
        val input = socket.getInputStream()
        while (true) {
            val head = readHeadText(input) ?: break
            seen += head
            respond(head, input, socket)
        }
    }.closing()

    private fun Socket.write(text: String) {
        getOutputStream().write(text.toByteArray(Charsets.ISO_8859_1))
        getOutputStream().flush()
    }

    private fun open(tunnel: TestTunnel, limits: BridgeLimits = BridgeLimits()): PreviewBridge =
        LoopbackBridgeFactory(limits = limits).open(tunnel).closing()

    private fun get(bridge: PreviewBridge, cookie: String): Reply = Client(bridge.origin.bridgePort).use { client ->
        client.send("GET / HTTP/1.1\r\nHost: ${bridge.hostHeader()}\r\nCookie: $cookie\r\n\r\n")
        client.reply()
    }

    @Test
    fun `a port nothing listens on is a typed nothing listens problem`() {
        val tunnel = TestTunnel(freePort())
        val bridge = open(tunnel)

        assertEquals(502, get(bridge, bridge.cookie()).status)
        assertEquals(BridgeProblem.NothingListens, bridge.nextProblem())
    }

    @Test
    fun `a tunnel that ended is a tunnel closed problem`() {
        val dev = devServer { _, _, socket -> socket.write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n") }
        val tunnel = TestTunnel(dev.port)
        val bridge = open(tunnel)
        val cookie = bridge.cookie()
        tunnel.lose()

        assertEquals(502, get(bridge, cookie).status)
        assertEquals(BridgeProblem.TunnelClosed, bridge.nextProblem())
    }

    @Test
    fun `a response longer than the limit is refused before it is relayed`() {
        val dev = devServer { _, _, socket -> socket.write("HTTP/1.1 200 OK\r\nContent-Length: 101\r\n\r\n" + "x".repeat(101)) }
        val bridge = open(TestTunnel(dev.port), BridgeLimits(maxResponseBytes = 100))

        assertEquals(502, get(bridge, bridge.cookie()).status)
        assertEquals(BridgeProblem.ResponseTooLarge, bridge.nextProblem())
    }

    @Test
    fun `a chunked response that grows past the limit is cut`() {
        val dev = devServer { _, _, socket ->
            socket.write("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n")
            repeat(20) { socket.write("10\r\n${"y".repeat(16)}\r\n") }
            socket.write("0\r\n\r\n")
        }
        val bridge = open(TestTunnel(dev.port), BridgeLimits(maxResponseBytes = 100))
        val cookie = bridge.cookie()

        Client(bridge.origin.bridgePort).use { client ->
            client.send("GET / HTTP/1.1\r\nHost: ${bridge.hostHeader()}\r\nCookie: $cookie\r\n\r\n")
            assertTrue(readHeadText(client.input)!!.startsWith("HTTP/1.1 200"))
            // Counted as the bytes arrive, so what came before a reset still counts.
            var relayed = 0
            val buffer = ByteArray(1024)
            try {
                while (true) {
                    val read = client.input.read(buffer)
                    if (read < 0) break
                    relayed += (0 until read).count { buffer[it] == 'y'.code.toByte() }
                }
            } catch (_: java.net.SocketException) {
                // The bridge cut the connection; the count so far stands.
            }
            assertTrue(relayed <= 100, "$relayed bytes of body were relayed, more than the limit")
        }
        assertEquals(BridgeProblem.ResponseTooLarge, bridge.nextProblem())
    }

    @Test
    fun `a response that ends before its Content-Length is malformed and closes the client`() {
        val dev = devServer { _, _, socket ->
            socket.write("HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\n" + "x".repeat(10))
            socket.close()
        }
        val bridge = open(TestTunnel(dev.port))
        val cookie = bridge.cookie()
        Client(bridge.origin.bridgePort).use { client ->
            client.send("GET / HTTP/1.1\r\nHost: ${bridge.hostHeader()}\r\nCookie: $cookie\r\n\r\n")
            assertEquals("100", headers(readHeadText(client.input)!!).single { it.first == "Content-Length" }.second)
            // Reads to the end: the bridge closes the connection after the 10 bytes it had.
            assertEquals(10, client.input.readBytes().size)
        }
        assertEquals(BridgeProblem.MalformedResponse, bridge.nextProblem())
    }

    @Test
    fun `a response with too many headers is refused`() {
        val dev = devServer { _, _, socket ->
            socket.write("HTTP/1.1 200 OK\r\n" + (1..11).joinToString("") { "X-$it: v\r\n" } + "Content-Length: 0\r\n\r\n")
        }
        val bridge = open(TestTunnel(dev.port), BridgeLimits(maxHeaders = 10))

        assertEquals(502, get(bridge, bridge.cookie()).status)
        assertEquals(BridgeProblem.TooManyHeaders, bridge.nextProblem())
    }

    @Test
    fun `a response head larger than the limit is refused`() {
        val dev = devServer { _, _, socket ->
            socket.write("HTTP/1.1 200 OK\r\nX-Big: ${"z".repeat(2_000)}\r\nContent-Length: 0\r\n\r\n")
        }
        val bridge = open(TestTunnel(dev.port), BridgeLimits(maxHeadBytes = 1_024))

        assertEquals(502, get(bridge, bridge.cookie()).status)
        assertEquals(BridgeProblem.TooManyHeaders, bridge.nextProblem())
    }

    @Test
    fun `a response that is not HTTP is malformed`() {
        listOf(
            "SSH-2.0-OpenSSH\r\n\r\n",
            "HTTP/1.1 abc OK\r\n\r\n",
            "HTTP/1.1 200 OK\r\nBad Header: x\r\n\r\n",
            "HTTP/1.1 200 OK\r\nContent-Length: 1\r\nContent-Length: 2\r\n\r\n",
            "HTTP/1.1 200 OK\r\nContent-Length: -1\r\n\r\n",
            "HTTP/1.1 101 Switching Protocols\r\n\r\n",
        ).forEach { answer ->
            val dev = devServer { _, _, socket -> socket.write(answer) }
            val bridge = open(TestTunnel(dev.port))

            assertEquals(502, get(bridge, bridge.cookie()).status, answer)
            assertEquals(BridgeProblem.MalformedResponse, bridge.nextProblem(), answer)
        }
    }

    @Test
    fun `malformed or oversized request heads are refused without reaching the tunnel`() {
        val dev = devServer { _, _, socket -> socket.write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n") }
        val tunnel = TestTunnel(dev.port)
        val bridge = open(tunnel, BridgeLimits(maxHeadBytes = 1_024, maxHeaders = 10))
        val cookie = bridge.cookie()
        val host = bridge.hostHeader()
        data class RequestCase(val label: String, val request: String, val expectedStatus: Int)

        val cases = listOf(
            RequestCase("not HTTP", "NOT HTTP\r\n\r\n", 400),
            RequestCase("HTTP/2.0 with cookie", "GET / HTTP/2.0\r\nCookie: $cookie\r\n\r\n", 505),
            RequestCase("HTTP/1.0 with cookie", "GET / HTTP/1.0\r\nCookie: $cookie\r\n\r\n", 505),
            RequestCase("HTTP/1.0 entry target", "GET ${bridge.entryTarget()} HTTP/1.0\r\n\r\n", 505),
            RequestCase("HTTP/1.0 bare request", "GET / HTTP/1.0\r\n\r\n", 505),
            RequestCase("absolute-form target", "GET http://example.com/ HTTP/1.1\r\nHost: $host\r\nCookie: $cookie\r\n\r\n", 400),
            RequestCase("CONNECT method", "CONNECT localhost:22 HTTP/1.1\r\nHost: $host\r\nCookie: $cookie\r\n\r\n", 405),
            RequestCase("obs-fold header", "GET / HTTP/1.1\r\nHost: $host\r\nCookie: $cookie\r\nX-Folded: a\r\n b\r\n\r\n", 400),
            RequestCase("space in header name", "GET / HTTP/1.1\r\nHost: $host\r\nCookie: $cookie\r\nBad Name: a\r\n\r\n", 400),
            RequestCase("NUL in header value", "GET / HTTP/1.1\r\nHost: $host\r\nCookie: $cookie\r\nX: a\u0000b\r\n\r\n", 400),
            RequestCase(
                "Content-Length with Transfer-Encoding",
                "POST / HTTP/1.1\r\nHost: $host\r\nCookie: $cookie\r\nContent-Length: 1\r\nTransfer-Encoding: chunked\r\n\r\n",
                400,
            ),
            RequestCase(
                "conflicting duplicate Content-Length",
                "POST / HTTP/1.1\r\nHost: $host\r\nCookie: $cookie\r\nContent-Length: 1\r\nContent-Length: 2\r\n\r\n",
                400,
            ),
            RequestCase(
                "unsupported Transfer-Encoding gzip",
                "POST / HTTP/1.1\r\nHost: $host\r\nCookie: $cookie\r\nTransfer-Encoding: gzip\r\n\r\n",
                501,
            ),
            RequestCase(
                "oversized header value",
                "GET / HTTP/1.1\r\nHost: $host\r\nCookie: $cookie\r\nX-Big: ${"a".repeat(2_000)}\r\n\r\n",
                431,
            ),
            RequestCase(
                "too many headers",
                "GET / HTTP/1.1\r\nHost: $host\r\nCookie: $cookie\r\n" + (1..11).joinToString("") { "X-$it: v\r\n" } + "\r\n",
                431,
            ),
        )
        cases.forEach { case ->
            Client(bridge.origin.bridgePort).use { client ->
                client.send(case.request)
                assertEquals(case.expectedStatus, client.reply().status, case.label)
                assertTrue(client.isClosedByPeer(), case.label)
            }
        }
        assertEquals(0, tunnel.created.get())
        assertTrue(seen.isEmpty())
    }

    @Test
    fun `a request body longer than the limit is refused`() {
        val dev = devServer { _, _, socket -> socket.write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n") }
        val tunnel = TestTunnel(dev.port)
        val bridge = open(tunnel, BridgeLimits(maxRequestBytes = 10))
        val cookie = bridge.cookie()
        Client(bridge.origin.bridgePort).use { client ->
            client.send("POST / HTTP/1.1\r\nHost: ${bridge.hostHeader()}\r\nCookie: $cookie\r\nContent-Length: 11\r\n\r\n")
            assertEquals(413, client.reply().status)
            assertTrue(client.isClosedByPeer())
        }
        assertEquals(0, tunnel.created.get())
    }

    @Test
    fun `a client that dribbles its head is cut at the head deadline while others are served`() {
        val dev = devServer { _, _, socket -> socket.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok") }
        val bridge = open(TestTunnel(dev.port), BridgeLimits(headTimeoutMillis = 600))
        val cookie = bridge.cookie()

        Client(bridge.origin.bridgePort).use { slow ->
            slow.send("GET / HTTP/1.1\r\nHost: ${bridge.hostHeader()}\r\nCookie: $cookie\r\nX-Slow: ")
            assertEquals("ok", get(bridge, cookie).text, "Another client waited for the slow one")
            val started = System.currentTimeMillis()
            val cut = try {
                while (System.currentTimeMillis() - started < 5_000) {
                    slow.send("a")
                    Thread.sleep(50)
                }
                false
            } catch (_: java.io.IOException) {
                true
            }
            assertTrue(cut, "A slow head was never cut")
        }
        assertEquals("ok", get(bridge, cookie).text)
        assertTrue(seen.none { "X-Slow" in it })
    }

    @Test
    fun `a refused client that trickles bytes is closed within a fixed bound and frees its slot`() {
        val dev = devServer { _, _, socket -> socket.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok") }
        val tunnel = TestTunnel(dev.port)
        val bridge = open(tunnel, BridgeLimits(maxConnections = 1))
        val cookie = bridge.cookie()
        Thread.sleep(200)

        Client(bridge.origin.bridgePort).use { trickler ->
            trickler.send("GET / HTTP/1.1\r\nHost: ${bridge.hostHeader()}\r\n\r\n")
            assertEquals(403, trickler.reply().status)
            val started = System.currentTimeMillis()
            val cut = try {
                // One byte well within any per-read timeout, again and again.
                while (System.currentTimeMillis() - started < 5_000) {
                    trickler.send("a")
                    Thread.sleep(50)
                }
                false
            } catch (_: java.io.IOException) {
                true
            }
            assertTrue(cut, "A refused client held its connection by trickling bytes")
            assertTrue(System.currentTimeMillis() - started < 3_000)
        }
        Thread.sleep(200)
        assertEquals("ok", get(bridge, cookie).text, "The only slot was not freed")
        assertEquals(1, tunnel.created.get())
    }

    @Test
    fun `a client that stops reading a large response is cut within the stall bound and frees its slot`() {
        val big = 32 * 1024 * 1024
        val dev = devServer { head, _, socket ->
            if (head.startsWith("GET /big")) {
                socket.write("HTTP/1.1 200 OK\r\nContent-Length: $big\r\n\r\n")
                val piece = ByteArray(64 * 1024)
                repeat(big / piece.size) { socket.getOutputStream().write(piece) }
            } else {
                socket.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")
            }
        }
        val bridge = open(TestTunnel(dev.port), BridgeLimits(maxConnections = 1, clientWriteStallMillis = 500))
        val cookie = bridge.cookie()
        Thread.sleep(200)

        Socket().use { stuck ->
            stuck.receiveBufferSize = 4 * 1024
            stuck.connect(java.net.InetSocketAddress(LOOPBACK, bridge.origin.bridgePort), 5_000)
            stuck.write("GET /big HTTP/1.1\r\nHost: ${bridge.hostHeader()}\r\nCookie: $cookie\r\n\r\n")
            // Never reads: the bridge's write to it blocks once the buffers on the way are full.
            val started = System.currentTimeMillis()
            var served: String? = null
            while (served == null && System.currentTimeMillis() - started < 10_000) {
                Thread.sleep(200)
                // While the only slot is held, a new connection is closed at once and this fails.
                served = runCatching { get(bridge, cookie).text }.getOrNull()
            }
            assertEquals("ok", served, "The stalled client kept the only slot")
            assertTrue(System.currentTimeMillis() - started < 6_000)
        }
    }

    @Test
    fun `a dev server that stops reading an upload is cut within the stall bound and frees the slot`() {
        val dev = devServer { head, _, socket ->
            if (head.startsWith("POST")) {
                // Takes the head, then never reads nor answers.
                Thread.sleep(25_000)
            } else {
                socket.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")
            }
        }
        val bridge = open(TestTunnel(dev.port), BridgeLimits(maxConnections = 1, clientWriteStallMillis = 500))
        val cookie = bridge.cookie()
        Thread.sleep(200)

        val size = 48 * 1024 * 1024
        Client(bridge.origin.bridgePort).use { uploader ->
            uploader.send("POST /upload HTTP/1.1\r\nHost: ${bridge.hostHeader()}\r\nCookie: $cookie\r\nContent-Length: $size\r\n\r\n")
            val writer = Thread {
                runCatching {
                    val piece = ByteArray(64 * 1024)
                    repeat(size / piece.size) { uploader.socket.getOutputStream().write(piece) }
                }
            }.apply {
                isDaemon = true
                start()
            }
            val started = System.currentTimeMillis()
            var served: String? = null
            while (served == null && System.currentTimeMillis() - started < 15_000) {
                Thread.sleep(200)
                // While the only slot is held, a new connection is closed at once and this fails.
                served = runCatching { get(bridge, cookie).text }.getOrNull()
            }
            assertEquals("ok", served, "The stalled upload kept the only slot")
            assertTrue(System.currentTimeMillis() - started < 10_000)
            uploader.close()
            writer.join(5_000)
        }
    }

    @Test
    fun `an HTTP 1 0 request gets 505 and nothing reaches the tunnel`() {
        val dev = devServer { _, _, socket ->
            socket.write("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n2\r\nok\r\n0\r\n\r\n")
        }
        val tunnel = TestTunnel(dev.port)
        val bridge = open(tunnel)
        val cookie = bridge.cookie()
        Client(bridge.origin.bridgePort).use { client ->
            client.send("GET / HTTP/1.0\r\nHost: ${bridge.hostHeader()}\r\nCookie: $cookie\r\nConnection: keep-alive\r\n\r\n")
            assertEquals(505, client.reply().status)
            assertTrue(client.isClosedByPeer())
        }
        assertEquals(0, tunnel.created.get())
        assertTrue(seen.isEmpty())
    }

    @Test
    fun `connections past the limit are closed at once and served again later`() {
        val dev = devServer { _, _, socket -> socket.write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n") }
        val bridge = open(TestTunnel(dev.port), BridgeLimits(maxConnections = 2, headTimeoutMillis = 2_000))
        val cookie = bridge.cookie()
        val idle = List(2) { Client(bridge.origin.bridgePort) }
        Thread.sleep(200)
        Client(bridge.origin.bridgePort).use { extra ->
            assertTrue(
                try {
                    extra.isClosedByPeer()
                } catch (_: SocketTimeoutException) {
                    false
                },
            )
        }
        idle.forEach { it.close() }
        Thread.sleep(200)
        assertEquals(200, get(bridge, cookie).status)
    }

    @Test
    fun `problems complete when the bridge closes`() {
        val bridge = open(TestTunnel(freePort()))
        bridge.close()
        kotlinx.coroutines.runBlocking {
            kotlinx.coroutines.withTimeout(5_000) { bridge.problems.collect {} }
        }
    }

    @Test
    fun `a bridge that cannot listen fails with a typed error`() {
        val factory: PreviewBridgeFactory = LoopbackBridgeFactory(
            limits = BridgeLimits(),
            listen = { throw java.io.IOException("no") },
        )
        val failure = assertFailsWith<PreviewException> { factory.open(TestTunnel(freePort())) }
        assertEquals(PreviewFailure.BridgeFailed, failure.failure)
    }

    @Test
    fun `every HTTP 1 1 request requires exactly one Host header matching 127 0 0 1 and the bridge port`() {
        val dev = devServer { _, _, socket -> socket.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok") }
        val tunnel = TestTunnel(dev.port)
        val bridge = open(tunnel)
        val cookie = bridge.cookie()
        val port = bridge.origin.bridgePort
        val host = bridge.hostHeader()
        val otherPort = if (port == 65535) port - 1 else port + 1
        val badRequests = listOf(
            "missing Host with cookie" to "GET / HTTP/1.1\r\nCookie: $cookie\r\n\r\n",
            "missing Host on entry target" to "GET ${bridge.entryTarget()} HTTP/1.1\r\n\r\n",
            "wrong Host domain" to "GET / HTTP/1.1\r\nHost: evil.example:$port\r\nCookie: $cookie\r\n\r\n",
            "localhost instead of 127.0.0.1" to "GET / HTTP/1.1\r\nHost: localhost:$port\r\nCookie: $cookie\r\n\r\n",
            "missing port in Host" to "GET / HTTP/1.1\r\nHost: 127.0.0.1\r\nCookie: $cookie\r\n\r\n",
            "wrong port in Host" to "GET / HTTP/1.1\r\nHost: 127.0.0.1:$otherPort\r\nCookie: $cookie\r\n\r\n",
            "duplicate Host header" to "GET / HTTP/1.1\r\nHost: $host\r\nHost: $host\r\nCookie: $cookie\r\n\r\n",
            "comma-separated Host header" to "GET / HTTP/1.1\r\nHost: $host, $host\r\nCookie: $cookie\r\n\r\n",
            "wrong Host on entry target" to "GET ${bridge.entryTarget()} HTTP/1.1\r\nHost: evil.example:$port\r\n\r\n",
        )
        badRequests.forEach { (label, request) ->
            Client(port).use { client ->
                client.send(request)
                assertEquals(400, client.reply().status, label)
                assertTrue(client.isClosedByPeer(), label)
            }
        }
        assertEquals(0, tunnel.created.get())
        assertTrue(seen.isEmpty())

        Client(port).use { client ->
            client.send("GET / HTTP/1.1\r\nhOsT: $host\r\nCookie: $cookie\r\n\r\n")
            val reply = client.reply()
            assertEquals(200, reply.status)
            assertEquals("ok", reply.text)
        }
    }

    @Test
    fun `empty Transfer-Encoding tokens and comma-separated or duplicate Content-Length requests are refused`() {
        val dev = devServer { _, _, socket -> socket.write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n") }
        val tunnel = TestTunnel(dev.port)
        val bridge = open(tunnel)
        val cookie = bridge.cookie()
        val host = bridge.hostHeader()
        val badRequests = listOf(
            "leading empty Transfer-Encoding token" to
                "POST / HTTP/1.1\r\nHost: $host\r\nCookie: $cookie\r\nTransfer-Encoding: , chunked\r\n\r\n0\r\n\r\n",
            "trailing empty Transfer-Encoding token" to
                "POST / HTTP/1.1\r\nHost: $host\r\nCookie: $cookie\r\nTransfer-Encoding: chunked, \r\n\r\n0\r\n\r\n",
            "blank Transfer-Encoding value" to
                "POST / HTTP/1.1\r\nHost: $host\r\nCookie: $cookie\r\nTransfer-Encoding: \r\n\r\n",
            "second blank Transfer-Encoding header" to
                "POST / HTTP/1.1\r\nHost: $host\r\nCookie: $cookie\r\nTransfer-Encoding: chunked\r\nTransfer-Encoding: \r\n\r\n0\r\n\r\n",
            "repeated chunked Transfer-Encoding" to
                "POST / HTTP/1.1\r\nHost: $host\r\nCookie: $cookie\r\nTransfer-Encoding: chunked, chunked\r\n\r\n0\r\n\r\n",
            "non-final chunked Transfer-Encoding" to
                "POST / HTTP/1.1\r\nHost: $host\r\nCookie: $cookie\r\nTransfer-Encoding: chunked, gzip\r\n\r\n0\r\n\r\n",
            "comma-separated Content-Length" to
                "POST / HTTP/1.1\r\nHost: $host\r\nCookie: $cookie\r\nContent-Length: 2, 2\r\n\r\nhi",
            "duplicate identical Content-Length" to
                "POST / HTTP/1.1\r\nHost: $host\r\nCookie: $cookie\r\nContent-Length: 2\r\nContent-Length: 2\r\n\r\nhi",
        )
        badRequests.forEach { (label, request) ->
            Client(bridge.origin.bridgePort).use { client ->
                client.send(request)
                assertEquals(400, client.reply().status, label)
                assertTrue(client.isClosedByPeer(), label)
            }
        }
        assertEquals(0, tunnel.created.get())
        assertTrue(seen.isEmpty())
    }

    @Test
    fun `empty Transfer-Encoding tokens and comma-separated or duplicate Content-Length responses are refused`() {
        val badAnswers = listOf(
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: , chunked\r\n\r\n0\r\n\r\n",
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked, \r\n\r\n0\r\n\r\n",
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: \r\n\r\n",
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked, chunked\r\n\r\n0\r\n\r\n",
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked, gzip\r\n\r\n0\r\n\r\n",
            "HTTP/1.1 200 OK\r\nContent-Length: 2, 2\r\n\r\nok",
            "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nContent-Length: 2\r\n\r\nok",
        )
        badAnswers.forEach { answer ->
            val dev = devServer { _, _, socket -> socket.write(answer) }
            val bridge = open(TestTunnel(dev.port))
            assertEquals(502, get(bridge, bridge.cookie()).status, answer)
            assertEquals(BridgeProblem.MalformedResponse, bridge.nextProblem(), answer)
        }
    }

    @Test
    fun `bodyless HEAD and 204 responses with malformed framing are refused`() {
        data class BodylessCase(val label: String, val method: String, val answer: String)

        val cases = listOf(
            BodylessCase(
                "HEAD duplicate Content-Length",
                "HEAD",
                "HTTP/1.1 200 OK\r\nContent-Length: 1\r\nContent-Length: 2\r\n\r\n",
            ),
            BodylessCase(
                "HEAD Content-Length with Transfer-Encoding",
                "HEAD",
                "HTTP/1.1 200 OK\r\nContent-Length: 5\r\nTransfer-Encoding: chunked\r\n\r\n",
            ),
            BodylessCase(
                "204 duplicate Content-Length",
                "GET",
                "HTTP/1.1 204 No Content\r\nContent-Length: 0\r\nContent-Length: 0\r\n\r\n",
            ),
            BodylessCase(
                "204 empty Transfer-Encoding",
                "GET",
                "HTTP/1.1 204 No Content\r\nTransfer-Encoding: \r\n\r\n",
            ),
            BodylessCase(
                "204 non-final chunked Transfer-Encoding",
                "GET",
                "HTTP/1.1 204 No Content\r\nTransfer-Encoding: chunked, gzip\r\n\r\n",
            ),
        )
        cases.forEach { case ->
            val dev = devServer { _, _, socket -> socket.write(case.answer) }
            val bridge = open(TestTunnel(dev.port))
            val cookie = bridge.cookie()
            Client(bridge.origin.bridgePort).use { client ->
                client.send("${case.method} / HTTP/1.1\r\nHost: ${bridge.hostHeader()}\r\nCookie: $cookie\r\n\r\n")
                assertEquals(502, client.reply(head = case.method == "HEAD").status, case.label)
                assertTrue(client.isClosedByPeer(), case.label)
            }
            assertEquals(BridgeProblem.MalformedResponse, bridge.nextProblem(), case.label)
        }
    }

    @Test
    fun `more than five 1xx informational responses per request fail closed`() {
        val dev = devServer { _, _, socket ->
            repeat(6) { socket.write("HTTP/1.1 100 Continue\r\n\r\n") }
            socket.write("HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\nnever")
        }
        val bridge = open(TestTunnel(dev.port))
        val cookie = bridge.cookie()
        Client(bridge.origin.bridgePort).use { client ->
            client.send("GET / HTTP/1.1\r\nHost: ${bridge.hostHeader()}\r\nCookie: $cookie\r\n\r\n")
            var interim = 0
            var reply = client.reply()
            while (reply.status in 100..199) {
                interim++
                assertTrue(interim <= 5, "More than 5 informational responses were relayed")
                reply = client.reply()
            }
            assertEquals(5, interim)
            assertEquals(502, reply.status)
            assertTrue(client.isClosedByPeer())
        }
        assertEquals(BridgeProblem.MalformedResponse, bridge.nextProblem())
    }

    @Test
    fun `more than five 103 Early Hints responses per request fail closed`() {
        val dev = devServer { _, _, socket ->
            repeat(6) { socket.write("HTTP/1.1 103 Early Hints\r\nLink: </a.css>; rel=preload\r\n\r\n") }
            socket.write("HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\nnever")
        }
        val bridge = open(TestTunnel(dev.port))
        val cookie = bridge.cookie()
        Client(bridge.origin.bridgePort).use { client ->
            client.send("GET / HTTP/1.1\r\nHost: ${bridge.hostHeader()}\r\nCookie: $cookie\r\n\r\n")
            val reply = client.reply()
            assertEquals(502, reply.status)
            assertTrue(client.isClosedByPeer())
        }
        assertEquals(BridgeProblem.MalformedResponse, bridge.nextProblem())
    }

    @Test
    fun `Expect 100-continue counts the bridge's own 100 toward the five informational head limit`() {
        // Four upstream 100s plus the bridge's own 100 = 5 total: allowed.
        val devOk = devServer { head, input, socket ->
            input.readExactly(headers(head).single { it.first.equals("Content-Length", true) }.second.toInt())
            repeat(4) { socket.write("HTTP/1.1 100 Continue\r\n\r\n") }
            socket.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")
        }
        val bridgeOk = open(TestTunnel(devOk.port))
        val cookieOk = bridgeOk.cookie()
        Client(bridgeOk.origin.bridgePort).use { client ->
            client.send(
                "POST / HTTP/1.1\r\nHost: ${bridgeOk.hostHeader()}\r\nCookie: $cookieOk\r\n" +
                    "Expect: 100-continue\r\nContent-Length: 2\r\n\r\n",
            )
            assertEquals(100, client.reply().status)
            client.send("hi")
            var interim = 1
            var reply = client.reply()
            while (reply.status in 100..199) {
                interim++
                reply = client.reply()
            }
            assertEquals(5, interim)
            assertEquals(200, reply.status)
            assertEquals("ok", reply.text)
        }

        // Five upstream 100s plus the bridge's own 100 = 6 total: rejected after 5 informational heads.
        val devTooMany = devServer { head, input, socket ->
            input.readExactly(headers(head).single { it.first.equals("Content-Length", true) }.second.toInt())
            repeat(5) { socket.write("HTTP/1.1 100 Continue\r\n\r\n") }
            socket.write("HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\nnever")
        }
        val bridgeTooMany = open(TestTunnel(devTooMany.port))
        val cookieTooMany = bridgeTooMany.cookie()
        Client(bridgeTooMany.origin.bridgePort).use { client ->
            client.send(
                "POST / HTTP/1.1\r\nHost: ${bridgeTooMany.hostHeader()}\r\nCookie: $cookieTooMany\r\n" +
                    "Expect: 100-continue\r\nContent-Length: 2\r\n\r\n",
            )
            assertEquals(100, client.reply().status)
            client.send("hi")
            var interim = 1
            var reply = client.reply()
            while (reply.status in 100..199) {
                interim++
                assertTrue(interim <= 5, "More than 5 informational responses were relayed")
                reply = client.reply()
            }
            assertEquals(5, interim)
            assertEquals(502, reply.status)
            assertTrue(client.isClosedByPeer())
        }
        assertEquals(BridgeProblem.MalformedResponse, bridgeTooMany.nextProblem())
    }

    @Test
    fun `a 101 Switching Protocols response is refused unless both request and response upgrade to websocket`() {
        data class UpgradeCase(val name: String, val request: (host: String, cookie: String) -> String, val response: String)

        fun webSocketAccept(key: String): String {
            val digest = MessageDigest.getInstance("SHA-1")
                .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray(Charsets.US_ASCII))
            return Base64.getEncoder().encodeToString(digest)
        }

        val validKey = "dGhlIHNhbXBsZSBub25jZQ=="
        val validAccept = "s3pPLMBiTxaQ9kYGzzhZRbK+xOo="
        assertEquals(validAccept, webSocketAccept(validKey))
        val malformedKey = "not-sixteen-bytes"
        val malformedKeyAccept = webSocketAccept(malformedKey)
        val validWsHeaders = "Connection: Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Key: $validKey\r\nSec-WebSocket-Version: 13\r\n"
        val validWsReply = "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $validAccept\r\n\r\n"

        val cases = listOf(
            UpgradeCase(
                name = "non-websocket request upgrade (h2c)",
                request = { host, cookie ->
                    "GET /ws HTTP/1.1\r\nHost: $host\r\nCookie: $cookie\r\nConnection: Upgrade\r\nUpgrade: h2c\r\n" +
                        "Sec-WebSocket-Key: $validKey\r\nSec-WebSocket-Version: 13\r\n\r\n"
                },
                response = validWsReply,
            ),
            UpgradeCase(
                name = "non-GET websocket upgrade",
                request = { host, cookie ->
                    "POST /ws HTTP/1.1\r\nHost: $host\r\nCookie: $cookie\r\n${validWsHeaders}Content-Length: 0\r\n\r\n"
                },
                response = validWsReply,
            ),
            UpgradeCase(
                name = "upstream 101 missing Upgrade header",
                request = { host, cookie ->
                    "GET /ws HTTP/1.1\r\nHost: $host\r\nCookie: $cookie\r\n$validWsHeaders\r\n"
                },
                response = "HTTP/1.1 101 Switching Protocols\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $validAccept\r\n\r\n",
            ),
            UpgradeCase(
                name = "upstream 101 missing Connection Upgrade token",
                request = { host, cookie ->
                    "GET /ws HTTP/1.1\r\nHost: $host\r\nCookie: $cookie\r\n$validWsHeaders\r\n"
                },
                response = "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nSec-WebSocket-Accept: $validAccept\r\n\r\n",
            ),
            UpgradeCase(
                name = "upstream 101 switches to h2c instead of websocket",
                request = { host, cookie ->
                    "GET /ws HTTP/1.1\r\nHost: $host\r\nCookie: $cookie\r\n$validWsHeaders\r\n"
                },
                response = "HTTP/1.1 101 Switching Protocols\r\nUpgrade: h2c\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $validAccept\r\n\r\n",
            ),
            UpgradeCase(
                name = "upstream 101 names extra protocol alongside websocket",
                request = { host, cookie ->
                    "GET /ws HTTP/1.1\r\nHost: $host\r\nCookie: $cookie\r\n$validWsHeaders\r\n"
                },
                response = "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket, h2c\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $validAccept\r\n\r\n",
            ),
            UpgradeCase(
                name = "GET websocket upgrade carrying a request body",
                request = { host, cookie ->
                    "GET /ws HTTP/1.1\r\nHost: $host\r\nCookie: $cookie\r\n${validWsHeaders}Content-Length: 2\r\n\r\nhi"
                },
                response = validWsReply,
            ),
            UpgradeCase(
                name = "request missing Sec-WebSocket-Key",
                request = { host, cookie ->
                    "GET /ws HTTP/1.1\r\nHost: $host\r\nCookie: $cookie\r\nConnection: Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Version: 13\r\n\r\n"
                },
                response = validWsReply,
            ),
            UpgradeCase(
                name = "request with malformed Sec-WebSocket-Key",
                request = { host, cookie ->
                    "GET /ws HTTP/1.1\r\nHost: $host\r\nCookie: $cookie\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n" +
                        "Sec-WebSocket-Key: $malformedKey\r\nSec-WebSocket-Version: 13\r\n\r\n"
                },
                response = "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                    "Sec-WebSocket-Accept: $malformedKeyAccept\r\n\r\n",
            ),
            UpgradeCase(
                name = "request with duplicate Sec-WebSocket-Key",
                request = { host, cookie ->
                    "GET /ws HTTP/1.1\r\nHost: $host\r\nCookie: $cookie\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n" +
                        "Sec-WebSocket-Key: $validKey\r\nSec-WebSocket-Key: $validKey\r\nSec-WebSocket-Version: 13\r\n\r\n"
                },
                response = validWsReply,
            ),
            UpgradeCase(
                name = "request missing Sec-WebSocket-Version",
                request = { host, cookie ->
                    "GET /ws HTTP/1.1\r\nHost: $host\r\nCookie: $cookie\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n" +
                        "Sec-WebSocket-Key: $validKey\r\n\r\n"
                },
                response = validWsReply,
            ),
            UpgradeCase(
                name = "request with wrong Sec-WebSocket-Version",
                request = { host, cookie ->
                    "GET /ws HTTP/1.1\r\nHost: $host\r\nCookie: $cookie\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n" +
                        "Sec-WebSocket-Key: $validKey\r\nSec-WebSocket-Version: 12\r\n\r\n"
                },
                response = validWsReply,
            ),
            UpgradeCase(
                name = "upstream 101 missing Sec-WebSocket-Accept",
                request = { host, cookie ->
                    "GET /ws HTTP/1.1\r\nHost: $host\r\nCookie: $cookie\r\n$validWsHeaders\r\n"
                },
                response = "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n\r\n",
            ),
            UpgradeCase(
                name = "upstream 101 with mismatched Sec-WebSocket-Accept",
                request = { host, cookie ->
                    "GET /ws HTTP/1.1\r\nHost: $host\r\nCookie: $cookie\r\n$validWsHeaders\r\n"
                },
                response = "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                    "Sec-WebSocket-Accept: AAAAAAAAAAAAAAAAAAAAAAAAAAA=\r\n\r\n",
            ),
            UpgradeCase(
                name = "upstream 101 with duplicate Sec-WebSocket-Accept",
                request = { host, cookie ->
                    "GET /ws HTTP/1.1\r\nHost: $host\r\nCookie: $cookie\r\n$validWsHeaders\r\n"
                },
                response = "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                    "Sec-WebSocket-Accept: $validAccept\r\nSec-WebSocket-Accept: $validAccept\r\n\r\n",
            ),
            UpgradeCase(
                name = "upstream HTTP/1.0 101 response",
                request = { host, cookie ->
                    "GET /ws HTTP/1.1\r\nHost: $host\r\nCookie: $cookie\r\n$validWsHeaders\r\n"
                },
                response = "HTTP/1.0 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                    "Sec-WebSocket-Accept: $validAccept\r\n\r\n",
            ),
            UpgradeCase(
                name = "request with conflicting Connection close and upgrade",
                request = { host, cookie ->
                    "GET /ws HTTP/1.1\r\nHost: $host\r\nCookie: $cookie\r\nConnection: close, upgrade\r\nUpgrade: websocket\r\n" +
                        "Sec-WebSocket-Key: $validKey\r\nSec-WebSocket-Version: 13\r\n\r\n"
                },
                response = validWsReply,
            ),
            UpgradeCase(
                name = "upstream 101 with conflicting Connection close and upgrade",
                request = { host, cookie ->
                    "GET /ws HTTP/1.1\r\nHost: $host\r\nCookie: $cookie\r\n$validWsHeaders\r\n"
                },
                response = "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: close, upgrade\r\n" +
                    "Sec-WebSocket-Accept: $validAccept\r\n\r\n",
            ),
        )

        cases.forEach { case ->
            val dev = devServer { _, _, socket -> socket.write(case.response) }
            val bridge = open(TestTunnel(dev.port))
            val cookie = bridge.cookie()
            Client(bridge.origin.bridgePort).use { client ->
                client.send(case.request(bridge.hostHeader(), cookie))
                assertEquals(502, client.reply().status, case.name)
                assertTrue(client.isClosedByPeer(), case.name)
            }
            assertEquals(BridgeProblem.MalformedResponse, bridge.nextProblem(), case.name)
        }
    }

    @Test
    fun `a client that half-closes an upload early still receives an early response from the dev server`() {
        val dev = devServer { _, input, socket ->
            assertEquals("hello", String(input.readExactly(5)))
            // Wait for EOF forwarded from the bridge after the client half-closes output early,
            // then send an early error response.
            assertEquals(-1, input.read())
            socket.write("HTTP/1.1 400 Bad Request\r\nContent-Length: 12\r\nConnection: close\r\n\r\nearly answer")
        }
        val bridge = open(TestTunnel(dev.port))
        val cookie = bridge.cookie()
        Client(bridge.origin.bridgePort).use { client ->
            client.send(
                "POST /upload HTTP/1.1\r\nHost: ${bridge.hostHeader()}\r\nCookie: $cookie\r\n" +
                    "Content-Length: 1000\r\n\r\nhello",
            )
            client.socket.shutdownOutput()
            val reply = client.reply()
            assertEquals(400, reply.status)
            assertEquals("early answer", reply.text)
            assertTrue(client.isClosedByPeer())
        }

        // Even when the dev server answers without Connection: close, the early answer still
        // reaches the client and the bridge closes the half-closed connection afterward.
        val devKeepAlive = devServer { _, input, socket ->
            assertEquals("hello", String(input.readExactly(5)))
            socket.write("HTTP/1.1 413 Content Too Large\r\nContent-Length: 8\r\n\r\ntoo much")
        }
        val bridgeKeepAlive = open(TestTunnel(devKeepAlive.port))
        val cookieKeepAlive = bridgeKeepAlive.cookie()
        Client(bridgeKeepAlive.origin.bridgePort).use { client ->
            client.send(
                "POST /upload HTTP/1.1\r\nHost: ${bridgeKeepAlive.hostHeader()}\r\nCookie: $cookieKeepAlive\r\n" +
                    "Content-Length: 1000\r\n\r\nhello",
            )
            client.socket.shutdownOutput()
            val reply = client.reply()
            assertEquals(413, reply.status)
            assertEquals("too much", reply.text)
            assertTrue(client.isClosedByPeer())
        }
    }

    @Test
    fun `a client that trickles a Content-Length request body is cut at the upload deadline and frees its slot`() {
        val dev = devServer { head, input, socket ->
            if (head.startsWith("POST")) {
                val sink = ByteArray(1024)
                while (input.read(sink) >= 0) {}
            } else {
                socket.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")
            }
        }
        val bridge = open(TestTunnel(dev.port), BridgeLimits(maxConnections = 1, clientIdleMillis = 400))
        lateinit var cookie: String

        Client(bridge.origin.bridgePort).use { trickler ->
            trickler.send("GET ${bridge.entryTarget()} HTTP/1.1\r\nHost: ${bridge.hostHeader()}\r\n\r\n")
            val entry = trickler.reply()
            assertEquals(302, entry.status)
            cookie = entry.header("Set-Cookie")!!.substringBefore(';')

            trickler.send("POST /upload HTTP/1.1\r\nHost: ${bridge.hostHeader()}\r\nCookie: $cookie\r\nContent-Length: 10000\r\n\r\n")
            val started = System.currentTimeMillis()
            var sent = 0
            val cut = try {
                // One byte every 50 ms stays well under the 400 ms per-read idle timeout.
                while (System.currentTimeMillis() - started < 5_000) {
                    trickler.send("a")
                    sent++
                    Thread.sleep(50)
                }
                false
            } catch (_: java.io.IOException) {
                true
            }
            val elapsed = System.currentTimeMillis() - started
            assertTrue(cut, "A trickling Content-Length upload held its slot past the deadline")
            assertTrue(sent >= 8, "Cut after only $sent bytes in ${elapsed}ms instead of total upload deadline")
            assertTrue(elapsed < 5_000, "Upload deadline took ${elapsed}ms")
        }
        var served: String? = null
        val waitStart = System.currentTimeMillis()
        while (served == null && System.currentTimeMillis() - waitStart < 3_000) {
            Thread.sleep(100)
            served = runCatching { get(bridge, cookie).text }.getOrNull()
        }
        assertEquals("ok", served, "The only slot was not freed after upload deadline")
    }

    @Test
    fun `a client that trickles a chunked request body is cut at the upload deadline and frees its slot`() {
        val dev = devServer { head, input, socket ->
            if (head.startsWith("POST")) {
                val sink = ByteArray(1024)
                while (input.read(sink) >= 0) {}
            } else {
                socket.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")
            }
        }
        val bridge = open(TestTunnel(dev.port), BridgeLimits(maxConnections = 1, clientIdleMillis = 400))
        lateinit var cookie: String

        Client(bridge.origin.bridgePort).use { trickler ->
            trickler.send("GET ${bridge.entryTarget()} HTTP/1.1\r\nHost: ${bridge.hostHeader()}\r\n\r\n")
            val entry = trickler.reply()
            assertEquals(302, entry.status)
            cookie = entry.header("Set-Cookie")!!.substringBefore(';')

            trickler.send("POST /upload HTTP/1.1\r\nHost: ${bridge.hostHeader()}\r\nCookie: $cookie\r\nTransfer-Encoding: chunked\r\n\r\n")
            val started = System.currentTimeMillis()
            var sent = 0
            val cut = try {
                while (System.currentTimeMillis() - started < 5_000) {
                    trickler.send("1\r\na\r\n")
                    sent++
                    Thread.sleep(50)
                }
                false
            } catch (_: java.io.IOException) {
                true
            }
            val elapsed = System.currentTimeMillis() - started
            assertTrue(cut, "A trickling chunked upload held its slot past the deadline")
            assertTrue(sent >= 8, "Cut after only $sent chunks in ${elapsed}ms instead of total upload deadline")
            assertTrue(elapsed < 5_000, "Upload deadline took ${elapsed}ms")
        }
        var served: String? = null
        val waitStart = System.currentTimeMillis()
        while (served == null && System.currentTimeMillis() - waitStart < 3_000) {
            Thread.sleep(100)
            served = runCatching { get(bridge, cookie).text }.getOrNull()
        }
        assertEquals("ok", served, "The only slot was not freed after chunked upload deadline")
    }
}
