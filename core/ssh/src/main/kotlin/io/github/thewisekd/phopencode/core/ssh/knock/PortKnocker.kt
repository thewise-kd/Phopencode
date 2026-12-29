package io.github.thewisekd.phopencode.core.ssh.knock

import io.github.thewisekd.phopencode.core.model.PortKnockConfig
import io.github.thewisekd.phopencode.core.model.PortKnockProtocol
import java.io.Closeable
import java.net.ConnectException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/** Send the configured knockd sequence directly to the already resolved SSH address. */
internal object PortKnocker {
    private const val TCP_TIMEOUT_MILLIS = 250

    suspend fun knock(address: InetAddress, config: PortKnockConfig, closing: Boolean = false) {
        val steps = if (closing) config.closeSteps else config.openSteps
        if (steps.isEmpty()) return
        if (address.isAnyLocalAddress || address.isMulticastAddress) throw SocketException()

        for ((index, step) in steps.withIndex()) {
            if (index > 0) delay(config.stepDelayMillis.toLong())
            withContext(Dispatchers.IO) {
                val target = InetSocketAddress(address, step.port)
                when (step.protocol) {
                    PortKnockProtocol.TCP -> Socket(Proxy.NO_PROXY).useCancellable { socket ->
                        try {
                            socket.connect(target, TCP_TIMEOUT_MILLIS)
                        } catch (_: ConnectException) {
                            // knockd needs only the SYN; the port can refuse the connection.
                        } catch (_: SocketTimeoutException) {
                            // A firewall can also silently drop it.
                        }
                    }
                    PortKnockProtocol.UDP -> DatagramSocket().useCancellable { socket ->
                        socket.broadcast = false
                        socket.send(DatagramPacket(ByteArray(0), 0, target))
                    }
                }
            }
        }
        if (!closing) delay(config.postKnockDelayMillis.toLong())
    }

    // Interrupting a thread need not unblock a socket. Close it on cancellation as well as on return.
    private suspend fun <S : Closeable> S.useCancellable(action: (S) -> Unit) = use { socket ->
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { runCatching { socket.close() } }
            if (continuation.isActive) continuation.resumeWith(runCatching { action(socket) })
        }
    }
}
