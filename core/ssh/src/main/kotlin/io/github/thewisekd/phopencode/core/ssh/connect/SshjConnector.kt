package io.github.thewisekd.phopencode.core.ssh.connect

import com.hierynomus.sshj.key.KeyAlgorithms
import com.hierynomus.sshj.transport.cipher.BlockCiphers
import com.hierynomus.sshj.transport.cipher.ChachaPolyCiphers
import com.hierynomus.sshj.transport.cipher.GcmCiphers
import com.hierynomus.sshj.transport.kex.DHGroups
import com.hierynomus.sshj.transport.kex.ExtInfoClientFactory
import com.hierynomus.sshj.transport.mac.Macs
import io.github.thewisekd.phopencode.core.model.PortKnockConfig
import io.github.thewisekd.phopencode.core.ssh.api.HostKey
import io.github.thewisekd.phopencode.core.ssh.api.HostKeyDecision
import io.github.thewisekd.phopencode.core.ssh.api.HostKeyVerifier
import io.github.thewisekd.phopencode.core.ssh.api.SshConnectOptions
import io.github.thewisekd.phopencode.core.ssh.api.SshConnector
import io.github.thewisekd.phopencode.core.ssh.api.SshCredential
import io.github.thewisekd.phopencode.core.ssh.api.SshException
import io.github.thewisekd.phopencode.core.ssh.api.SshSession
import io.github.thewisekd.phopencode.core.ssh.api.SshTarget
import io.github.thewisekd.phopencode.core.ssh.knock.PortKnocker
import java.io.EOFException
import java.net.InetAddress
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import net.schmizz.sshj.Config
import net.schmizz.sshj.DefaultConfig
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.common.Buffer
import net.schmizz.sshj.common.DisconnectReason
import net.schmizz.sshj.common.Factory
import net.schmizz.sshj.common.Message
import net.schmizz.sshj.common.SSHPacket
import net.schmizz.sshj.connection.ConnectionException
import net.schmizz.sshj.transport.DisconnectListener
import net.schmizz.sshj.transport.TransportException
import net.schmizz.sshj.transport.cipher.Cipher
import net.schmizz.sshj.transport.kex.Curve25519SHA256
import net.schmizz.sshj.transport.kex.DHGexSHA256
import net.schmizz.sshj.transport.kex.ECDHNistP
import net.schmizz.sshj.userauth.UserAuthException

/**
 * [SshConnector] over sshj.
 *
 * A connect runs in three timed steps with the host key check between them, untimed: TCP and the
 * handshake up to the server's key, then the rest of the handshake, then login. sshj's own waits
 * are switched off while connecting; the time limit is enforced here, by closing the socket.
 *
 * Name resolution and optional opening knocks precede SSH, also within the time limit. The knocks
 * and SSH use the same lookup result. A lookup cannot be interrupted, so one that outlives the
 * limit is abandoned: its thread, from [Dispatchers.IO], stays blocked until the system resolver
 * answers, then ends. It holds no socket, and its answer is ignored.
 *
 * @param resolver For tests; the system resolver otherwise.
 * @param beforeHandOver For tests: runs with the finished session just before it is returned.
 * @param beforeSocketWrite For tests: runs on the writing thread before every write to the
 *   connection's socket; see [TrackingSocketFactory].
 */
class SshjConnector internal constructor(
    private val features: SessionFeatures,
    private val resolver: HostResolver = HostResolver.System,
    private val beforeHandOver: (SshSession) -> Unit = {},
    private val beforeSocketWrite: () -> Unit = {},
) : SshConnector {
    constructor() : this(SshjSessionFeatures)

    override suspend fun connect(
        target: SshTarget,
        credential: SshCredential,
        hostKeyVerifier: HostKeyVerifier,
        options: SshConnectOptions,
    ): SshSession {
        // Set once the session exists. If it never reaches the caller, for example because the
        // caller was cancelled while the result was on its way back, it is closed here.
        val created = AtomicReference<SshSession?>()
        try {
            // On IO, timeouts measure real time even under a test dispatcher.
            return withContext(Dispatchers.IO) {
                val secret = LoginSecret.of(credential, CONFIG)
                try {
                    Attempt(target, secret, hostKeyVerifier, options, created).run().also(beforeHandOver)
                } finally {
                    secret.wipe()
                }
            }
        } catch (failure: Throwable) {
            created.getAndSet(null)?.close()
            throw failure
        }
    }

    private inner class Attempt(
        private val target: SshTarget,
        private val secret: LoginSecret,
        private val verifier: HostKeyVerifier,
        private val options: SshConnectOptions,
        private val created: AtomicReference<SshSession?>,
    ) {
        private val sockets = TrackingSocketFactory(beforeSocketWrite)
        private val gate = HostKeyGate()
        private val budget = Budget(options.connectTimeout)
        private val loginDisconnect = AtomicReference<DisconnectReason?>()
        private val client = SSHClient(CONFIG).apply {
            socketFactory = sockets
            addHostKeyVerifier(gate)
            // Installed before the reader starts; SshjSession takes over after login.
            transport.disconnectListener = DisconnectListener { reason, _ -> loginDisconnect.set(reason) }
            // Zero waits forever; Budget decides when to give up.
            transport.timeoutMs = 0
            connection.timeoutMs = 0
        }

        suspend fun run(): SshSession = coroutineScope {
            try {
                connectAndLogIn()
            } catch (failure: Throwable) {
                abort()
                throw failure
            }
        }

        private suspend fun CoroutineScope.connectAndLogIn(): SshSession {
            val address = budget.timed { lookUp(target.host) } ?: throw SshException.Timeout()
            val knock = options.portKnock
            if (knock != null) {
                budget.timed { knockOpen(address, knock) } ?: throw SshException.Timeout()
            }
            client.connectTimeout = budget.remainingMillis()
            val handshake = blocking { client.connect(address, target.port) }

            val key = budget.timed { presentedKey(handshake) } ?: throw SshException.Timeout()

            if (decide(key) != HostKeyDecision.Accept) throw SshException.HostKeyRejected(key)
            gate.accept(key)

            budget.timed { handshake.await() }
                ?.onFailure { throw networkFailure(it) }
                ?: throw SshException.Timeout()

            val login = blocking { authenticate() }
            budget.timed { login.await() }
                ?.onFailure { throw loginFailure(it) }
                ?: throw SshException.Timeout()

            // Later requests on this connection get a finite wait again.
            val wait = options.connectTimeout.inWholeMilliseconds.coerceIn(1, Int.MAX_VALUE.toLong()).toInt()
            client.transport.timeoutMs = wait
            client.connection.timeoutMs = wait
            // The keep-alive job captures its options; it never needs the secret sequence.
            val sessionOptions = if (knock == null) options else options.copy(portKnock = null)
            val session = SshjSession(client, sockets, sessionOptions, features).also(created::set)
            return if (knock != null && knock.closeSteps.isNotEmpty()) {
                CloseKnockSession(session, address, knock)
            } else {
                session
            }
        }

        private suspend fun knockOpen(address: InetAddress, config: PortKnockConfig) {
            try {
                PortKnocker.knock(address, config)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                throw networkFailure(failure)
            }
        }

        private fun authenticate() {
            try {
                client.auth(target.username, secret.method)
            } catch (first: UserAuthException) {
                val fallback = secret.fallback
                if (fallback == null || !canFallBackToKeyboardInteractive(first)) throw first
                // The first refusal says nothing about the fallback. Let loginFailure classify
                // the new failure, including a disconnect before the first challenge.
                client.auth(target.username, fallback)
            }
        }

        private fun canFallBackToKeyboardInteractive(failure: UserAuthException): Boolean =
            loginRefused(failure) &&
                !failure.hasInChain<TransportException>() &&
                client.isConnected &&
                loginDisconnect.get() == null &&
                !client.userAuth.hadPartialSuccess() &&
                KEYBOARD_INTERACTIVE in client.userAuth.allowedMethods

        /**
         * Runs the lookup outside this attempt's scope, so that giving up does not wait for it: a
         * blocked lookup ignores cancellation. See the class comment for what stays behind.
         */
        private suspend fun lookUp(host: String): InetAddress {
            val lookup = LOOKUPS.async { resolver.resolve(host) }
            return try {
                lookup.await()
            } catch (cancelled: CancellationException) {
                lookup.cancel()
                throw cancelled
            } catch (failure: Exception) {
                throw networkFailure(failure)
            }
        }

        /** The verifier's time is the user's, so the budget pauses. A throwing verifier rejects. */
        private suspend fun decide(key: HostKey): HostKeyDecision = try {
            verifier.verify(target, key)
        } catch (cancelled: CancellationException) {
            if (!currentCoroutineContext().isActive) throw cancelled
            HostKeyDecision.Reject
        } catch (_: Exception) {
            HostKeyDecision.Reject
        }

        /**
         * Unblocks every sshj call in flight: the handshake thread, the reader, a login. It must be
         * `die`, not `disconnect`: `disconnect` marks the transport closed without failing the
         * key exchange or the login a thread is waiting for, and with sshj's waits switched off
         * that thread would wait forever.
         */
        private fun abort() {
            gate.reject()
            runCatching { client.transport.die(TransportException(DisconnectReason.BY_APPLICATION, "Connect abandoned")) }
            sockets.closeAll()
        }

        /** The server's key, or the failure of a handshake that ended before showing one. */
        private suspend fun presentedKey(handshake: Deferred<Result<Unit>>): HostKey =
            select {
                gate.presented.onAwait { it }
                handshake.onAwait { throw networkFailure(it.exceptionOrNull()) }
            }

        private fun CoroutineScope.blocking(block: () -> Unit): Deferred<Result<Unit>> =
            async { runCatching(block) }

        private fun networkFailure(failure: Throwable?): SshException =
            if (failure.hasInChain<SocketTimeoutException>()) {
                SshException.Timeout(RedactedFailure.of(failure))
            } else {
                SshException.ConnectionFailed(RedactedFailure.of(failure))
            }

        /** See [loginRefused]. A login the network cut is a connection failure, which a reconnect may try again. */
        private fun loginFailure(failure: Throwable): SshException =
            if (loginRefused(failure, loginDisconnect.get())) {
                SshException.AuthenticationFailed(RedactedFailure.of(failure))
            } else {
                networkFailure(failure)
            }
    }

    /** The connect timeout, spent only while this class itself waits on the network. */
    private class Budget(private val total: Duration) {
        private var spent = Duration.ZERO

        fun remainingMillis(): Int =
            (total - spent).inWholeMilliseconds.coerceIn(1, Int.MAX_VALUE.toLong()).toInt()

        suspend fun <T> timed(block: suspend () -> T): T? {
            val started = TimeSource.Monotonic.markNow()
            try {
                return withTimeoutOrNull(total - spent) { block() }
            } finally {
                spent += started.elapsedNow()
            }
        }
    }

    internal companion object {
        private const val KEYBOARD_INTERACTIVE = "keyboard-interactive"

        /** Building a config looks up every algorithm, so it is done once. sshj only reads it. */
        internal val CONFIG: Config by lazy { HardenedConfig() }

        /** Host lookups, which no connect waits for once its time is up. */
        private val LOOKUPS = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("ssh-host-lookup"))

        private inline fun <reified T : Throwable> Throwable?.hasInChain(): Boolean =
            generateSequence(this) { it.cause }.take(16).any { it is T }
    }
}

/** Retain the pinned address and sequence, never the login attempt. */
private class CloseKnockSession(
    session: SshSession,
    private val address: InetAddress,
    private val config: PortKnockConfig,
) : SshSession by session {
    override suspend fun knockClose() {
        withContext(Dispatchers.IO) {
            withTimeoutOrNull(3.seconds) {
                try {
                    PortKnocker.knock(address, config, closing = true)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // A failed close sequence must not prevent disconnect.
                }
            }
        }
    }
}

/**
 * Hardened sshj algorithm configuration:
 * - Ciphers: AEAD first (`chacha20-poly1305@openssh.com`, `aes*-gcm@openssh.com`), then AES-CTR;
 *   excludes RC4 (`arcfour*`), 64-bit block ciphers (`3des-*`, `blowfish-*`, `cast128-*`, `idea-*`)
 *   and all CBC ciphers.
 * - MACs: SHA-2 EtM first (`hmac-sha2-*-etm@openssh.com`), then SHA-2; excludes MD5, SHA-1, 96-bit
 *   and RIPEMD-160 MACs.
 * - KEX: Curve25519, NIST ECDH, >=2048-bit SHA-2 DH groups, DH-GEX-SHA256, plus `ext-info-c`
 *   (RFC 8308 `server-sig-algs`); excludes 1024-bit and SHA-1 KEX.
 * - Host keys: Ed25519, ECDSA SHA-2, RSA SHA-2; excludes `ssh-dss`, SHA-1 `ssh-rsa` and unvalidated
 *   `*-cert-v01@openssh.com` certificates.
 */
private class HardenedConfig : DefaultConfig() {
    override fun initKeyExchangeFactories() {
        setKeyExchangeFactories(
            Curve25519SHA256.Factory(),
            Curve25519SHA256.FactoryLibSsh(),
            ECDHNistP.Factory521(),
            ECDHNistP.Factory384(),
            ECDHNistP.Factory256(),
            DHGroups.Group16SHA512(),
            DHGroups.Group18SHA512(),
            DHGroups.Group14SHA256(),
            DHGroups.Group15SHA512(),
            DHGroups.Group17SHA512(),
            object : DHGexSHA256.Factory() {
                override fun create() = SizedDHGexSHA256()
            },
            ExtInfoClientFactory(),
        )
    }

    override fun initKeyAlgorithms() {
        keyAlgorithms = listOf(
            KeyAlgorithms.EdDSA25519(),
            KeyAlgorithms.ECDSASHANistp521(),
            KeyAlgorithms.ECDSASHANistp384(),
            KeyAlgorithms.ECDSASHANistp256(),
            KeyAlgorithms.RSASHA512(),
            KeyAlgorithms.RSASHA256(),
        )
    }

    override fun getDefaultCipherFactories(): MutableList<Factory.Named<Cipher>> = mutableListOf(
        ChachaPolyCiphers.CHACHA_POLY_OPENSSH(),
        GcmCiphers.AES256GCM(),
        GcmCiphers.AES128GCM(),
        BlockCiphers.AES256CTR(),
        BlockCiphers.AES192CTR(),
        BlockCiphers.AES128CTR(),
    )

    override fun initMACFactories() {
        setMACFactories(
            Macs.HMACSHA2256Etm(),
            Macs.HMACSHA2512Etm(),
            Macs.HMACSHA2256(),
            Macs.HMACSHA2512(),
        )
    }
}

/** Enforce the group size on the server's selection, not just the client's GEX request. */
private class SizedDHGexSHA256 : DHGexSHA256() {
    override fun next(msg: Message, buf: SSHPacket): Boolean {
        if (msg == Message.KEXDH_31) {
            // RFC 4419 SSH_MSG_KEX_DH_GEX_GROUP starts with the modulus. Leave the whole
            // packet, including that field, for sshj to process once the size check passes.
            val start = buf.rpos()
            val modulus = try {
                buf.readMPInt()
            } catch (failure: Buffer.BufferException) {
                throw TransportException(DisconnectReason.KEY_EXCHANGE_FAILED, failure)
            } finally {
                buf.rpos(start)
            }
            if (modulus.signum() <= 0 || modulus.bitLength() < 2048) {
                throw TransportException(DisconnectReason.KEY_EXCHANGE_FAILED, "Unsupported DH group size")
            }
        }
        return super.next(msg, buf)
    }
}

/**
 * Whether [failure], from sshj's `auth`, is the server refusing the login. A disconnect counts
 * only with an explicit refusal reason, never just because the transport stopped.
 *
 * sshj reports a connection that ends during the login as a [UserAuthException] too, with the
 * transport's death in its cause chain (a [TransportException], or the socket's failure): that is
 * no refusal. A plain refusal is a [UserAuthException] with no such cause. But a server that refuses
 * and then disconnects at once (a limit of tries) may have its disconnect overwrite the refusal
 * sshj had already received, since sshj's promise lets a later error replace a delivered result;
 * the failure can then carry the server's disconnect. If a retry instead fails writing to the
 * closed socket, only the reader's [disconnectReason] may still identify that refusal.
 */
internal fun loginRefused(failure: Throwable, disconnectReason: DisconnectReason? = null): Boolean {
    if (disconnectReason in REFUSAL_REASONS) return true
    val chain = generateSequence<Throwable>(failure) { it.cause }.take(16).toList()
    if (chain.any { it is TransportException && it.disconnectReason in REFUSAL_REASONS }) return true
    if (failure !is UserAuthException) return false
    return chain.none {
        it is TransportException || it is ConnectionException || it is SocketException ||
            it is SocketTimeoutException || it is EOFException
    }
}

/** The reasons of a server's disconnect that mean it refused the login. */
private val REFUSAL_REASONS = setOf(
    DisconnectReason.NO_MORE_AUTH_METHODS_AVAILABLE,
    DisconnectReason.ILLEGAL_USER_NAME,
)
