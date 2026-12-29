package io.github.thewisekd.phopencode.core.ssh.knock

import io.github.thewisekd.phopencode.core.model.PortKnockConfig
import io.github.thewisekd.phopencode.core.model.PortKnockProtocol.TCP
import io.github.thewisekd.phopencode.core.model.PortKnockProtocol.UDP
import io.github.thewisekd.phopencode.core.model.PortKnockStep
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout

@OptIn(ExperimentalCoroutinesApi::class)
class PortKnockerTest {
    // Resolving the name again would send the knocks to a different loopback IP.
    private val address = InetAddress.getByAddress("127.0.0.1", byteArrayOf(127, 0, 0, 2))

    @Test
    fun `TCP then empty UDP on the supplied IP with a gap and a final wait`() = runBlocking {
        ServerSocket(0, 2, address).use { tcp ->
            DatagramSocket(0, address).use { udp ->
                val stream = PortKnockStep(tcp.localPort, TCP)
                val packet = PortKnockStep(udp.localPort, UDP)
                val config = PortKnockConfig(
                    listOf(stream, packet), stepDelayMillis = 400, postKnockDelayMillis = 350,
                )
                val start = TimeSource.Monotonic.markNow()
                val job = launch(Dispatchers.IO) { PortKnocker.knock(address, config) }
                tcp.expectEof()
                // An out-of-order packet would already be queued, even if we read TCP first.
                udp.expectSilence()
                udp.expectEmptyPacket()
                assertTrue(start.elapsedNow() >= 390.milliseconds)
                job.join()
                assertTrue(start.elapsedNow() >= 740.milliseconds)
                tcp.soTimeout = 50
                assertFailsWith<SocketTimeoutException> { tcp.accept().close() }
                udp.expectSilence()
            }
        }
    }

    @Test
    fun `a refused TCP knock still counts as a step and only one gap precedes the last knock`() = runTest {
        DatagramSocket(0, address).use { udp ->
            val closed = ServerSocket(0, 1, address).use { PortKnockStep(it.localPort, TCP) }
            val config = PortKnockConfig(
                listOf(closed, PortKnockStep(udp.localPort, UDP)), stepDelayMillis = 75, postKnockDelayMillis = 123,
            )
            PortKnocker.knock(address, config)
            udp.expectEmptyPacket()
            assertEquals(75L + 123, currentTime)
        }
    }

    @Test
    fun `closing sends only the close steps with no final wait and an empty close is a no-op`() = runTest {
        DatagramSocket(0, address).use { open ->
            DatagramSocket(0, address).use { close ->
                val first = PortKnockStep(open.localPort, UDP)
                val last = PortKnockStep(close.localPort, UDP)
                val config = PortKnockConfig(listOf(first), listOf(last, last), 42, 5_000)
                PortKnocker.knock(address, config, closing = true)
                assertEquals(42L, currentTime)
                close.expectEmptyPacket()
                close.expectEmptyPacket()
                PortKnocker.knock(address, PortKnockConfig(listOf(first)), closing = true)
                assertEquals(42L, currentTime)
                open.expectSilence()
                close.expectSilence()
            }
        }
    }

    @Test
    fun `cancellation interrupts both waits and prevents further knocks`() = runBlocking {
        DatagramSocket(0, address).use { udp ->
            val step = PortKnockStep(udp.localPort, UDP)
            for (steps in listOf(listOf(step, step), listOf(step))) {
                val config = PortKnockConfig(steps, stepDelayMillis = 2_000, postKnockDelayMillis = 5_000)
                val job = launch(Dispatchers.IO) { PortKnocker.knock(address, config) }
                udp.expectEmptyPacket()
                withTimeout(1_000) { job.cancelAndJoin() }
                assertTrue(job.isCancelled)
                udp.expectSilence()
            }
        }
    }

    private fun ServerSocket.expectEof() {
        soTimeout = 3_000
        accept().use { socket ->
            assertEquals(address, socket.localAddress)
            socket.soTimeout = 1_000
            assertEquals(-1, socket.getInputStream().read())
        }
    }

    private fun DatagramSocket.expectEmptyPacket() {
        soTimeout = 3_000
        val packet = DatagramPacket(ByteArray(1), 1)
        receive(packet)
        assertEquals(0, packet.length)
        assertTrue(packet.address.isLoopbackAddress)
    }

    private fun DatagramSocket.expectSilence() {
        soTimeout = 50
        assertFailsWith<SocketTimeoutException> { receive(DatagramPacket(ByteArray(1), 1)) }
    }
}
