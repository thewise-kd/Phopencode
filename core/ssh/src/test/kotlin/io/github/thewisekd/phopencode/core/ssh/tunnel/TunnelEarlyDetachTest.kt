package io.github.thewisekd.phopencode.core.ssh.tunnel

import io.github.thewisekd.phopencode.core.ssh.api.SshSession
import io.github.thewisekd.phopencode.core.ssh.connect.SshjSession
import java.net.InetSocketAddress
import java.net.SocketException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Timeout

@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class TunnelEarlyDetachTest {
    private val closeables = mutableListOf<AutoCloseable>()

    private fun <T : AutoCloseable> T.closeLater(): T = also { closeables += it }

    private val server = TunnelSshServer().closeLater()
    private val echo = EchoServer().closeLater()
    private val session: SshSession = runBlocking { connectWithTunnel(server) }.closeLater()

    @AfterTest
    fun tearDown() {
        closeables.asReversed().forEach { runCatching { it.close() } }
    }

    @Test
    fun `cancelling a TunnelChannel before openWithin detaches it from the connection`() {
        val conn = (session as SshjSession).client.connection
        val channel = TunnelChannel(conn, "127.0.0.1", echo.port)
        assertSame(channel, conn.get(channel.id), "Precondition: DirectConnection attaches on construction")

        channel.cancel()

        assertNull(conn.get(channel.id), "Early cancel before CHANNEL_OPEN must detach the channel")
        assertEquals(TunnelChannel.Opening.Cancelled, channel.openWithin(5_000))
        assertNull(conn.get(channel.id))
        assertEquals(0, server.connectsRequested())
        assertTrue(session.connected.value)
    }

    @Test
    fun `early-cancelled channels do not leak or break subsequent tunnel sockets`() {
        val conn = (session as SshjSession).client.connection
        val ids = List(5) {
            TunnelChannel(conn, "127.0.0.1", echo.port).also {
                assertNotNull(conn.get(it.id))
                it.cancel()
            }.id
        }
        ids.forEach { id -> assertNull(conn.get(id), "Channel #$id remained attached after early cancel") }
        assertEquals(0, server.connectsRequested())

        val socket = session.socketFactory().createSocket().closeLater()
        socket.connect(InetSocketAddress(LOOPBACK, echo.port), 5_000)
        socket.getOutputStream().apply { write(42); flush() }
        assertEquals(42, socket.getInputStream().read())
    }

    @Test
    fun `cancelling openWithin before CHANNEL_OPEN is written detaches the channel`() {
        val conn = (session as SshjSession).client.connection
        val enteredSender = CountDownLatch(1)
        val allowSender = CountDownLatch(1)
        lateinit var sender: Thread
        val channel = TunnelChannel(
            conn,
            "127.0.0.1",
            echo.port,
            beforeSend = {
                sender = Thread.currentThread()
                enteredSender.countDown()
                allowSender.await()
            },
        )
        val outcome = arrayOfNulls<TunnelChannel.Opening>(1)
        val opener = thread(isDaemon = true, name = "test-early-open") {
            outcome[0] = channel.openWithin(5_000)
        }
        try {
            assertTrue(enteredSender.await(5, TimeUnit.SECONDS), "Sender thread did not start")
            channel.cancel()
            assertNull(conn.get(channel.id), "Channel must be detached once cancelled before send")
        } finally {
            allowSender.countDown()
        }
        sender.join(5_000)
        assertFalse(sender.isAlive, "Sender did not finish")
        opener.join(5_000)
        assertFalse(opener.isAlive, "Opener did not finish")
        assertEquals(TunnelChannel.Opening.Cancelled, outcome[0])
        // The server must process any earlier CHANNEL_OPEN before replying on this connection.
        assertTrue(runBlocking { session.checkAlive(5.seconds) })
        assertNull(conn.get(channel.id))
        assertEquals(0, server.connectsRequested())
        assertTrue(session.connected.value)
    }

    @Test
    fun `closing TunnelSocket before channel assignment detaches the newly created channel`() {
        val sshjSession = session as SshjSession
        val conn = sshjSession.client.connection
        val createdId = AtomicInteger(-1)
        lateinit var socket: TunnelSocket
        socket = TunnelSocket(
            sshjSession,
            afterChannelCreated = { ch ->
                createdId.set(ch.id)
                assertSame(ch, conn.get(ch.id), "Precondition: channel attached before close race")
                socket.close()
            },
        )
        assertFailsWith<SocketException> {
            socket.connect(InetSocketAddress(LOOPBACK, echo.port), 5_000)
        }
        assertTrue(createdId.get() >= 0)
        assertNull(conn.get(createdId.get()), "TunnelSocket early close must detach its TunnelChannel")
        assertEquals(0, server.connectsRequested())
        assertTrue(session.connected.value)
    }
}
