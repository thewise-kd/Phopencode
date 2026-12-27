package io.github.thewisekd.phopencode.core.ssh.connect

import io.github.thewisekd.phopencode.core.ssh.api.RemoteExec
import io.github.thewisekd.phopencode.core.ssh.api.SftpClient
import io.github.thewisekd.phopencode.core.ssh.api.SshConnectOptions
import io.github.thewisekd.phopencode.core.ssh.api.SshException
import io.github.thewisekd.phopencode.core.ssh.api.SshSession
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.SocketFactory
import kotlin.concurrent.thread
import kotlin.time.Duration
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import net.schmizz.concurrent.Promise
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.common.SSHPacket
import net.schmizz.sshj.connection.ConnectionException
import net.schmizz.sshj.transport.DisconnectListener

/**
 * A logged-in sshj connection. It runs its own keep-alive rather than sshj's, whose interval has
 * whole-second steps: every interval it sends `keepalive@openssh.com` with a reply requested, and
 * after [SshConnectOptions.keepAliveMaxMissed] ticks in a row with a request unanswered or unsent,
 * the connection counts as lost, within interval × (keepAliveMaxMissed + 1) of the last reply.
 * A lost connection releases itself; [close] after that is a no-op.
 *
 * No close here writes to the connection on its caller's thread: sshj encrypts a packet before it
 * writes it, and a write the platform refuses on that thread (Android's main thread) after that
 * would leave the connection out of step with the server. [close] and [release] hand every channel
 * close to a thread of their own; see also [GuardedSocket].
 */
internal class SshjSession(
    internal val client: SSHClient,
    private val sockets: TrackingSocketFactory,
    options: SshConnectOptions,
    private val features: SessionFeatures,
) : SshSession {
    private val state = MutableStateFlow(true)
    private val closed = AtomicBoolean()
    private val resources = LinkedHashSet<AutoCloseable>()

    /** Guarded by [resources]: one latch per [release] whose close has not finished yet. */
    private val releasing = HashSet<CountDownLatch>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("ssh-session"))

    override val connected: StateFlow<Boolean> = state.asStateFlow()

    override val exec: RemoteExec = features.exec(this)

    private val keepAlive: Job?

    init {
        client.transport.disconnectListener = DisconnectListener { _, _ -> lost() }
        keepAlive = options.keepAliveInterval?.let { interval ->
            scope.launch { keepAlive(interval, options.keepAliveMaxMissed) }
        }
        // The connection may have ended before the listener was in place.
        if (!client.transport.isRunning) lost()
    }

    internal val keepAliveRunning: Boolean get() = keepAlive?.isActive == true

    /** How long [close] waits, in all, for channel closes; tests shorten it. */
    @Volatile
    internal var closeBudgetMillis: Long = CLOSE_BUDGET_MILLIS

    override suspend fun openSftp(root: String): SftpClient = features.openSftp(this, root)

    override fun socketFactory(): SocketFactory = features.socketFactory(this)

    override fun openLoopbackTunnel(port: Int): SshSession.LoopbackTunnel {
        require(port in PORTS) { "Port is out of range" }
        return features.openLoopbackTunnel(this, port)
    }

    /**
     * Sends `keepalive@openssh.com` with a reply requested, as [keepAlive] does, and waits for the
     * reply on real time. An answer is a reply either way, success or failure: a server that
     * refuses the request still answered.
     *
     * The verdict is the session's, not the caller's: the send, the wait and the decision run in
     * the session's own scope on IO threads, since a send blocks on a peer that reads nothing and
     * the caller may be the main thread. They end within [timeout] whatever the caller does: no
     * answer by then counts the session as lost, which releases it, and that release closes the
     * socket under a send still blocked. A caller that goes away only stops waiting for the
     * verdict; a session that answers stays up.
     */
    override suspend fun checkAlive(timeout: Duration): Boolean {
        require(timeout.isPositive() && timeout.isFinite()) { "Timeout must be positive and finite" }
        if (closed.get() || !state.value) return false
        val verdict = scope.async { judge(timeout) }
        return try {
            verdict.await()
        } catch (cancelled: CancellationException) {
            // The caller's own cancellation passes and leaves the verdict running; the session's
            // scope ending under it means the session was closed or lost.
            currentCoroutineContext().ensureActive()
            false
        }
    }

    /** Runs in [scope]: true when the server answered within [timeout]; otherwise the session is lost. */
    private suspend fun judge(timeout: Duration): Boolean {
        // Not a child of this coroutine: a send blocked for good would hold the verdict back.
        val reply = scope.async { probe(timeout) }
        // On IO, a dispatcher without a clock of its own, so the timeout runs on real time.
        val answered = withTimeoutOrNull(timeout) { reply.await() } == true
        if (answered && !closed.get() && state.value) return true
        reply.cancel()
        lost()
        return false
    }

    /** True when the server replied to a keep-alive within [timeout]; blocks its thread. */
    private fun probe(timeout: Duration): Boolean {
        val promise = try {
            client.connection.sendGlobalRequest(KEEP_ALIVE_REQUEST, true, ByteArray(0))
        } catch (_: Exception) {
            // The transport is gone.
            return false
        }
        return try {
            promise.tryRetrieve(timeout.inWholeMilliseconds.coerceAtLeast(1), TimeUnit.MILLISECONDS) != null
        } catch (failure: ConnectionException) {
            // sshj delivers the server's refusal as this message, with no cause; the end of the
            // transport arrives as some other failure.
            failure.cause == null && failure.message?.startsWith(REFUSED_PREFIX) == true
        }
    }

    /** @throws SshException.Disconnected once the session is closed or lost. */
    internal fun requireConnected() {
        if (closed.get() || !state.value) throw SshException.Disconnected()
    }

    /**
     * Closes [resource] with the session. Returns false, after closing it, when the session is
     * already closed.
     */
    internal fun track(resource: AutoCloseable): Boolean {
        val added = synchronized(resources) { !closed.get() && resources.add(resource) }
        // On this thread, so the resource is closed when this returns: the SFTP and command opens
        // call this on an IO thread, and a tunnel socket's close writes nothing on its caller's.
        if (!added) closeQuietly(resource)
        return added
    }

    internal fun untrack(resource: AutoCloseable) {
        synchronized(resources) { resources.remove(resource) }
    }

    /**
     * Untracks [resource], a channel of this session, and closes it on a thread of its own; returns
     * at once. Closing a channel writes to the connection, and waits for the server's answer.
     *
     * The close stays visible to the session until it has finished: [close] waits for it before
     * the goodbye, so a closed session has no channel close still under way.
     */
    internal fun release(resource: AutoCloseable) {
        val done = CountDownLatch(1)
        // One step with the snapshot in [close]: the resource is either still tracked there, or
        // its release is pending.
        synchronized(resources) {
            resources.remove(resource)
            releasing += done
        }
        thread(isDaemon = true, name = CLOSER_THREAD) {
            try {
                closeQuietly(resource)
            } finally {
                synchronized(resources) { releasing -= done }
                done.countDown()
            }
        }
    }

    /**
     * Closes every tracked channel, newest first, and waits for every [release] still under way;
     * then the connection. Returns once that is done, as before; only the writes run elsewhere:
     * the channels close on one thread, which this one waits for, and the goodbye on another, see
     * below. The channel closes get [closeBudgetMillis] in all: a close blocked on a peer that
     * reads nothing would never end, and closing the socket afterwards breaks it.
     */
    override fun close() {
        state.value = false
        if (!closed.compareAndSet(false, true)) return
        scope.cancel()
        val (open, pending) = synchronized(resources) {
            (resources.toList() to releasing.toList()).also { resources.clear() }
        }
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(closeBudgetMillis)
        val remaining = { TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()).coerceAtLeast(1) }
        try {
            if (open.isNotEmpty()) {
                thread(isDaemon = true, name = CLOSER_THREAD) { open.asReversed().forEach(::closeQuietly) }
                    .join(remaining())
            }
            pending.forEach { it.await(remaining(), TimeUnit.MILLISECONDS) }
            // The polite goodbye writes to the socket, and a write blocks while the peer reads
            // nothing. So it gets its own thread and a short grace period; closing the socket
            // then breaks any blocked write, which also ends that thread.
            val goodbye = thread(isDaemon = true, name = "phopencode-ssh-disconnect") { runCatching { client.disconnect() } }
            goodbye.join(DISCONNECT_GRACE_MILLIS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            sockets.closeAll()
        }
    }

    override fun toString(): String = "SshjSession(connected=${state.value})"

    /** Called on sshj's threads, so the release runs elsewhere. */
    private fun lost() {
        state.value = false
        if (!closed.get()) Dispatchers.IO.asExecutor().execute(::close)
    }

    /**
     * Each tick at which a request is still unanswered, or still not even sent, counts as missed;
     * a tick with everything answered resets the count. The send runs off this loop, because a
     * write blocks on a peer that reads nothing, and a blocked loop would never count. At most one
     * send is in flight; close() breaks it by closing the socket.
     */
    private suspend fun keepAlive(interval: Duration, maxMissed: Int) {
        val unanswered = ArrayDeque<Promise<SSHPacket, ConnectionException>>()
        var sending: Deferred<Result<Promise<SSHPacket, ConnectionException>>>? = null
        var missed = 0
        while (scope.isActive) {
            delay(interval)
            val done = sending?.takeIf { it.isCompleted }
            if (done != null) {
                // Completed, so await returns at once. A failed send means the transport is gone.
                unanswered.addLast(done.await().getOrNull() ?: break)
                sending = null
            }
            while (unanswered.firstOrNull()?.isFulfilled == true) unanswered.removeFirst()
            missed = if (unanswered.isEmpty() && sending == null) 0 else missed + 1
            if (missed >= maxMissed) break
            if (sending == null) {
                sending = scope.async {
                    runCatching { client.connection.sendGlobalRequest(KEEP_ALIVE_REQUEST, true, ByteArray(0)) }
                }
            }
        }
        lost()
    }

    private fun closeQuietly(resource: AutoCloseable) {
        runCatching { resource.close() }
    }

    private companion object {
        const val KEEP_ALIVE_REQUEST = "keepalive@openssh.com"

        /** How sshj words a global request the server answered with a failure. */
        const val REFUSED_PREFIX = "Global request ["
        const val DISCONNECT_GRACE_MILLIS = 500L

        /** Above a process close's own bound (RemoteProcess: 5 s and three short interrupts). */
        const val CLOSE_BUDGET_MILLIS = 7_000L
        const val CLOSER_THREAD = "phopencode-ssh-close"
        val PORTS = 1..65535
    }
}
