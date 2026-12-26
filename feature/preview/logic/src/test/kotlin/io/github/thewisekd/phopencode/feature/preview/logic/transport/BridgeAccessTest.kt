package io.github.thewisekd.phopencode.feature.preview.logic.transport

import io.github.thewisekd.phopencode.feature.preview.logic.contract.PreviewBridge
import io.github.thewisekd.phopencode.feature.preview.logic.contract.PreviewOrigin
import java.io.IOException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Timeout

/**
 * Who can use the bridge (D9, option (b)): it listens on `127.0.0.1` only, on a random port, while
 * it is open; every connection must present the per-session secret, or gets 403 and is closed
 * before anything reaches the tunnel.
 */
@Timeout(30)
class BridgeAccessTest {
    private val seen = CopyOnWriteArrayList<String>()
    private val dev = DevServer(echoHandler(seen))
    private val tunnel = TestTunnel(dev.port)
    private val factory = LoopbackBridgeFactory()
    private val bridges = mutableListOf<PreviewBridge>()

    private fun open(): PreviewBridge = factory.open(tunnel).also { bridges += it }

    @AfterTest
    fun tearDown() {
        bridges.forEach { it.close() }
        dev.close()
    }

    /** The entry URL's path and query, as the WebView sends them. */
    private fun entryTarget(bridge: PreviewBridge) = bridge.entry.url.removePrefix(bridge.origin.url)

    private fun secretOf(bridge: PreviewBridge): String = entryTarget(bridge).substringAfter("=")

    /** Loads the entry URL and returns the `name=value` the bridge set as its cookie. */
    private fun cookieOf(bridge: PreviewBridge): String = Client(bridge.origin.bridgePort).use { client ->
        client.send("GET ${entryTarget(bridge)} HTTP/1.1\r\nHost: ${bridge.hostHeader()}\r\n\r\n")
        val reply = client.reply()
        assertEquals(302, reply.status)
        reply.header("Set-Cookie")!!.substringBefore(';')
    }

    private fun assertRefused(client: Client) {
        val reply = client.reply()
        assertEquals(403, reply.status)
        assertTrue(client.isClosedByPeer(), "A refused connection stays open")
    }

    private fun assertNothingReachedTheTunnel() {
        assertEquals(0, tunnel.created.get(), "A socket was made on the tunnel")
        assertEquals(0, dev.accepted.get(), "The dev server was reached")
        assertTrue(seen.isEmpty())
    }

    @Test
    fun `the bridge listens on 127 0 0 1 only, on a port the system chose`() {
        val bridge = open() as LoopbackBridge
        val bound = bridge.boundAddress

        assertEquals("127.0.0.1", bound.address.hostAddress)
        assertTrue(bound.address is Inet4Address && bound.address.isLoopbackAddress)
        assertFalse(bound.address.isAnyLocalAddress)
        assertEquals(bridge.origin, PreviewOrigin(bound.port))
        assertEquals("127.0.0.1", PreviewOrigin.HOST)
    }

    @Test
    fun `the bridge cannot be reached on any other address of the phone`() {
        val bridge = open()
        val others = NetworkInterface.networkInterfaces().toList()
            .flatMap { it.inetAddresses.toList() }
            .filter { !it.isLoopbackAddress && !it.isLinkLocalAddress }
        others.forEach { address ->
            assertFailsWith<IOException>("Reachable on $address") {
                Socket().use { it.connect(InetSocketAddress(address, bridge.origin.bridgePort), 1_000) }
            }
        }
    }

    @Test
    fun `the entry URL is on the origin and carries at least 128 random bits once`() {
        val bridge = open()
        val entry = bridge.entry

        assertTrue(entry.url.startsWith("http://127.0.0.1:${bridge.origin.bridgePort}/?"))
        val secret = secretOf(bridge)
        val bits = Base64.getUrlDecoder().decode(secret).size * 8
        assertTrue(bits >= PreviewBridge.MIN_SECRET_BITS, "Only $bits bits")
        assertEquals(1, Regex(Regex.escape(secret)).findAll(entry.url).count())
    }

    @Test
    fun `the secret never prints`() {
        val bridge = open()
        val secret = secretOf(bridge)

        listOf(bridge, bridge.entry, bridge.origin, factory).forEach {
            assertFalse(secret in it.toString(), "$it shows the secret")
        }
    }

    @Test
    fun `a connection without the secret gets 403 and is closed before anything reaches the tunnel`() {
        val bridge = open()
        Client(bridge.origin.bridgePort).use { client ->
            client.send("GET / HTTP/1.1\r\nHost: 127.0.0.1:${bridge.origin.bridgePort}\r\n\r\n")
            assertRefused(client)
        }
        assertNothingReachedTheTunnel()
    }

    @Test
    fun `a HEAD without the secret gets the 403 head with its Content-Length and no body`() {
        val bridge = open()
        Client(bridge.origin.bridgePort).use { client ->
            client.send("HEAD / HTTP/1.1\r\nHost: ${bridge.hostHeader()}\r\n\r\n")
            val reply = client.reply(head = true)
            assertEquals(403, reply.status)
            assertEquals("Forbidden".length.toString(), reply.header("Content-Length"))
            assertEquals(-1, client.input.read(), "A body followed the head")
        }
        assertNothingReachedTheTunnel()
    }

    @Test
    fun `a wrong secret in the cookie gets 403`() {
        val bridge = open()
        val name = cookieOf(bridge).substringBefore('=')
        val wrong = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32))
        Client(bridge.origin.bridgePort).use { client ->
            client.send("GET / HTTP/1.1\r\nHost: ${bridge.hostHeader()}\r\nCookie: $name=$wrong\r\n\r\n")
            assertRefused(client)
        }
        assertNothingReachedTheTunnel()
    }

    @Test
    fun `a wrong secret in the URL gets 403`() {
        val bridge = open()
        val target = entryTarget(bridge)
        val wrong = target.dropLast(1) + (if (target.last() == 'A') 'B' else 'A')
        listOf(wrong, target.substringBefore('=') + "=", target + "x", target.dropLast(1)).forEach { attempt ->
            Client(bridge.origin.bridgePort).use { client ->
                client.send("GET $attempt HTTP/1.1\r\nHost: ${bridge.hostHeader()}\r\n\r\n")
                assertRefused(client)
            }
        }
        assertNothingReachedTheTunnel()
    }

    @Test
    fun `the secret of another bridge gets 403`() {
        val first = open()
        val second = open()
        val cookie = cookieOf(first).substringAfter('=')
        val name = cookieOf(second).substringBefore('=')
        Client(second.origin.bridgePort).use { client ->
            client.send("GET ${entryTarget(first)} HTTP/1.1\r\nHost: ${second.hostHeader()}\r\n\r\n")
            assertRefused(client)
        }
        Client(second.origin.bridgePort).use { client ->
            client.send("GET / HTTP/1.1\r\nHost: ${second.hostHeader()}\r\nCookie: $name=$cookie\r\n\r\n")
            assertRefused(client)
        }
        assertNothingReachedTheTunnel()
    }

    @Test
    fun `a connection that sends nothing is closed without reaching the tunnel`() {
        val bridge = factory(headTimeoutMillis = 300).open(tunnel).also { bridges += it }
        Client(bridge.origin.bridgePort).use { client ->
            assertTrue(client.isClosedByPeer())
        }
        assertNothingReachedTheTunnel()
    }

    @Test
    fun `the first URL sets the secret in an HttpOnly SameSite Strict cookie and drops it from the address`() {
        val bridge = open()
        val reply = Client(bridge.origin.bridgePort).use { client ->
            client.send("GET ${entryTarget(bridge).replace("/?", "/app?x=1&")} HTTP/1.1\r\nHost: ${bridge.hostHeader()}\r\n\r\n")
            client.reply()
        }

        assertEquals(302, reply.status)
        assertEquals("/app?x=1", reply.header("Location"))
        val cookie = reply.header("Set-Cookie")!!
        val attributes = cookie.split(';').map { it.trim() }
        assertEquals(secretOf(bridge), attributes[0].substringAfter('='))
        assertContains(attributes, "HttpOnly")
        assertContains(attributes, "SameSite=Strict")
        assertContains(attributes, "Path=/")
        assertEquals("no-store", reply.header("Cache-Control"))
        assertNothingReachedTheTunnel()
    }

    @Test
    fun `a HEAD to the entry URL gets the redirect head with no body and the connection goes on`() {
        val bridge = open()
        Client(bridge.origin.bridgePort).use { client ->
            client.send("HEAD ${entryTarget(bridge)} HTTP/1.1\r\nHost: ${bridge.hostHeader()}\r\n\r\n")
            val reply = client.reply(head = true)
            assertEquals(302, reply.status)
            assertEquals("/", reply.header("Location"))
            val cookie = reply.header("Set-Cookie")!!.substringBefore(';')
            assertTrue(reply.header("Set-Cookie")!!.contains("HttpOnly"))
            // A body after the head would be read here as the start of the next response.
            client.send("GET /next HTTP/1.1\r\nHost: ${bridge.hostHeader()}\r\nCookie: $cookie\r\n\r\n")
            val next = client.reply()
            assertEquals(200, next.status)
            assertEquals("hello", next.text)
        }
        assertEquals(1, seen.size)
    }

    @Test
    fun `with the cookie the request is relayed and neither the cookie nor the secret reaches the dev server`() {
        val bridge = open()
        val cookie = cookieOf(bridge)
        val secret = secretOf(bridge)
        val reply = Client(bridge.origin.bridgePort).use { client ->
            client.send("GET /a HTTP/1.1\r\nHost: ${bridge.hostHeader()}\r\nCookie: theme=dark; $cookie; lang=tr\r\n\r\n")
            client.reply()
        }

        assertEquals(200, reply.status)
        assertEquals("hello", reply.text)
        val head = seen.single()
        assertFalse(secret in head, "The secret reached the dev server")
        assertFalse(cookie.substringBefore('=') in head)
        assertEquals("theme=dark; lang=tr", headers(head).single { it.first.equals("Cookie", true) }.second)
    }

    @Test
    fun `cookies of other live bridges never reach the dev server`() {
        val first = open()
        val second = open()
        val own = cookieOf(first)
        val other = cookieOf(second)
        Client(first.origin.bridgePort).use { client ->
            // Cookies are not scoped by port: the WebView sends both bridges' cookies to each.
            client.send("GET / HTTP/1.1\r\nHost: ${first.hostHeader()}\r\nCookie: $own; $other; PHOPENCODE_BRIDGE_1=x; theme=dark\r\n\r\n")
            assertEquals(200, client.reply().status)
        }

        val head = seen.single()
        assertFalse(secretOf(second) in head, "Another bridge's secret reached the dev server")
        assertFalse(other.substringBefore('=') in head)
        assertEquals("theme=dark", headers(head).single { it.first.equals("Cookie", true) }.second)
    }

    @Test
    fun `with the cookie every request on a connection is checked`() {
        val bridge = open()
        val cookie = cookieOf(bridge)
        Client(bridge.origin.bridgePort).use { client ->
            client.send("GET /1 HTTP/1.1\r\nHost: ${bridge.hostHeader()}\r\nCookie: $cookie\r\n\r\n")
            assertEquals(200, client.reply().status)
            client.send("GET /2 HTTP/1.1\r\nHost: ${bridge.hostHeader()}\r\n\r\n")
            assertRefused(client)
        }
        assertEquals(1, seen.size)
    }

    /**
     * What the bridge guarantees after close, checked on its own sockets rather than by connecting
     * to the freed port, which another process may already have taken: the server socket is closed
     * and accepts nothing, the accept thread has ended, and nothing reached the tunnel.
     */
    @Test
    fun `a connection after close is refused`() {
        var server: ServerSocket? = null
        val threads = CopyOnWriteArrayList<Thread>()
        val bridge = LoopbackBridgeFactory(
            limits = BridgeLimits(),
            listen = { ServerSocket(0, 16, LOOPBACK).also { server = it } },
            startThread = { name, body -> thread(isDaemon = true, name = name, block = body).also { threads += it } },
        ).open(tunnel).also { bridges += it }
        val listening = server!!
        val cookie = cookieOf(bridge)
        assertEquals(listening.localPort, bridge.origin.bridgePort)
        val accept = threads.single()
        assertTrue(accept.isAlive, "The bridge was not accepting before close")

        bridge.close()
        bridge.close()

        assertTrue(listening.isClosed, "The server socket is still open")
        assertFailsWith<SocketException> { listening.accept() }
        accept.join(5_000)
        assertFalse(accept.isAlive, "The bridge still accepts connections")
        assertTrue(cookie.isNotEmpty())
        assertNothingReachedTheTunnel()
    }

    @Test
    fun `close ends open connections and the problems`() {
        val bridge = open()
        val cookie = cookieOf(bridge)
        Client(bridge.origin.bridgePort).use { client ->
            client.send("GET / HTTP/1.1\r\nHost: ${bridge.hostHeader()}\r\nCookie: $cookie\r\n\r\n")
            assertEquals(200, client.reply().status)
            bridge.close()
            assertTrue(
                try {
                    client.isClosedByPeer()
                } catch (_: SocketTimeoutException) {
                    false
                },
            )
        }
        runBlocking { withTimeout(5_000) { bridge.problems.toList() } }
        assertFalse(tunnel.end.value != null, "Closing the bridge closed the tunnel")
    }

    @Test
    fun `a second preview gets a new port and a new secret`() {
        val first = open()
        val second = open()

        assertNotEquals(first.origin.bridgePort, second.origin.bridgePort)
        assertNotEquals(secretOf(first), secretOf(second))
    }

    @Test
    fun `CONNECT and non-origin-form targets carrying the entry secret are rejected before enter runs`() {
        data class TargetCase(val label: String, val request: String, val expectedStatus: Int)

        val bridge = open()
        val secret = secretOf(bridge)
        val host = bridge.hostHeader()
        val cases = listOf(
            TargetCase("CONNECT authority-form", "CONNECT evil.example:443?${BridgeSecret.PARAM}=$secret HTTP/1.1\r\nHost: $host\r\n\r\n", 405),
            TargetCase("GET absolute-form", "GET http://evil.example/?${BridgeSecret.PARAM}=$secret HTTP/1.1\r\nHost: $host\r\n\r\n", 400),
            TargetCase("GET bare host target", "GET evil.example/?${BridgeSecret.PARAM}=$secret HTTP/1.1\r\nHost: $host\r\n\r\n", 400),
            TargetCase("OPTIONS asterisk with query", "OPTIONS *?${BridgeSecret.PARAM}=$secret HTTP/1.1\r\nHost: $host\r\n\r\n", 400),
        )
        cases.forEach { case ->
            Client(bridge.origin.bridgePort).use { client ->
                client.send(case.request)
                val reply = client.reply()
                assertEquals(case.expectedStatus, reply.status, case.label)
                assertNull(reply.header("Location"), case.label)
                assertNull(reply.header("Set-Cookie"), case.label)
                assertTrue(client.isClosedByPeer(), case.label)
            }
        }
        assertNothingReachedTheTunnel()
    }

    @Test
    fun `entry targets starting with double slash or slash-backslash are rejected instead of issuing an open redirect`() {
        val bridge = open()
        val secret = secretOf(bridge)
        val host = bridge.hostHeader()
        val targets = listOf(
            "double-slash with path" to "//evil.example/?${BridgeSecret.PARAM}=$secret",
            "double-slash without trailing slash" to "//evil.example?${BridgeSecret.PARAM}=$secret",
            "slash-backslash with path" to "/\\evil.example/?${BridgeSecret.PARAM}=$secret",
            "slash-backslash without trailing slash" to "/\\evil.example?${BridgeSecret.PARAM}=$secret",
        )
        listOf("GET", "HEAD").forEach { method ->
            targets.forEach { (label, target) ->
                Client(bridge.origin.bridgePort).use { client ->
                    client.send("$method $target HTTP/1.1\r\nHost: $host\r\n\r\n")
                    val reply = client.reply(head = method == "HEAD")
                    assertEquals(400, reply.status, "$method $label")
                    assertNull(reply.header("Location"), "$method $label")
                    assertNull(reply.header("Set-Cookie"), "$method $label")
                    assertTrue(client.isClosedByPeer(), "$method $label")
                }
            }
        }
        assertNothingReachedTheTunnel()
    }

    @Test
    fun `non-GET and non-HEAD requests carrying the entry secret do not trigger enter and never leak the secret`() {
        val bridge = open()
        val secret = secretOf(bridge)
        val cookie = cookieOf(bridge)
        val host = bridge.hostHeader()
        val requests = listOf(
            "POST without cookie" to "POST /submit?${BridgeSecret.PARAM}=$secret HTTP/1.1\r\nHost: $host\r\nContent-Length: 0\r\n\r\n",
            "PUT without cookie" to "PUT /item?${BridgeSecret.PARAM}=$secret HTTP/1.1\r\nHost: $host\r\nContent-Length: 0\r\n\r\n",
            "DELETE without cookie" to "DELETE /item?${BridgeSecret.PARAM}=$secret HTTP/1.1\r\nHost: $host\r\n\r\n",
            "POST with cookie and URL secret" to
                "POST /submit?${BridgeSecret.PARAM}=$secret HTTP/1.1\r\nHost: $host\r\nCookie: $cookie\r\nContent-Length: 0\r\n\r\n",
        )
        requests.forEach { (label, request) ->
            Client(bridge.origin.bridgePort).use { client ->
                client.send(request)
                val reply = client.reply()
                assertEquals(403, reply.status, label)
                assertNull(reply.header("Location"), label)
                assertNull(reply.header("Set-Cookie"), label)
                assertTrue(client.isClosedByPeer(), label)
            }
        }
        assertNothingReachedTheTunnel()
    }

    @Test
    fun `a valid entry GET with malformed framing is rejected without issuing Location or Set-Cookie`() {
        val bridge = open()
        val secret = secretOf(bridge)
        val host = bridge.hostHeader()
        val requests = listOf(
            "duplicate Content-Length" to
                "GET /?${BridgeSecret.PARAM}=$secret HTTP/1.1\r\nHost: $host\r\nContent-Length: 0\r\nContent-Length: 0\r\n\r\n",
            "empty Transfer-Encoding" to
                "GET /?${BridgeSecret.PARAM}=$secret HTTP/1.1\r\nHost: $host\r\nTransfer-Encoding: \r\n\r\n",
            "Content-Length with Transfer-Encoding" to
                "GET /?${BridgeSecret.PARAM}=$secret HTTP/1.1\r\nHost: $host\r\nContent-Length: 0\r\nTransfer-Encoding: chunked\r\n\r\n",
        )
        requests.forEach { (label, request) ->
            Client(bridge.origin.bridgePort).use { client ->
                client.send(request)
                val reply = client.reply()
                assertEquals(400, reply.status, label)
                assertNull(reply.header("Location"), label)
                assertNull(reply.header("Set-Cookie"), label)
                assertTrue(client.isClosedByPeer(), label)
            }
        }
        assertNothingReachedTheTunnel()
    }

    @Test
    fun `a cookie-authenticated request carrying a dummy phopencode_secret query parameter is forwarded normally`() {
        val bridge = open()
        val cookie = cookieOf(bridge)
        val host = bridge.hostHeader()
        Client(bridge.origin.bridgePort).use { client ->
            client.send("GET /page?${BridgeSecret.PARAM}=dummy&a=1 HTTP/1.1\r\nHost: $host\r\nCookie: $cookie\r\n\r\n")
            val getReply = client.reply()
            assertEquals(200, getReply.status)
            assertEquals("hello", getReply.text)
            assertNull(getReply.header("Location"))

            client.send("POST /api?${BridgeSecret.PARAM}=dummy HTTP/1.1\r\nHost: $host\r\nCookie: $cookie\r\nContent-Length: 0\r\n\r\n")
            val postReply = client.reply()
            assertEquals(200, postReply.status)
            assertEquals("hello", postReply.text)
            assertNull(postReply.header("Location"))
        }
        assertEquals(2, seen.size)
        assertTrue(seen[0].startsWith("GET /page?${BridgeSecret.PARAM}=dummy&a=1 HTTP/1.1\r\n"))
        assertTrue(seen[1].startsWith("POST /api?${BridgeSecret.PARAM}=dummy HTTP/1.1\r\n"))
    }

    @Test
    fun `a cookie-authenticated GET carrying the real secret in the URL still runs enter and never forwards the secret`() {
        val bridge = open()
        val cookie = cookieOf(bridge)
        val secret = secretOf(bridge)
        val host = bridge.hostHeader()
        val reply = Client(bridge.origin.bridgePort).use { client ->
            client.send("GET /app?${BridgeSecret.PARAM}=$secret&k=v HTTP/1.1\r\nHost: $host\r\nCookie: $cookie\r\n\r\n")
            client.reply()
        }
        assertEquals(302, reply.status)
        assertEquals("/app?k=v", reply.header("Location"))
        assertNothingReachedTheTunnel()
    }

    private fun factory(headTimeoutMillis: Long) =
        LoopbackBridgeFactory(limits = BridgeLimits(headTimeoutMillis = headTimeoutMillis))
}
