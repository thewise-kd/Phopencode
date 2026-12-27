package io.github.thewisekd.phopencode.core.ssh.connect

import io.github.thewisekd.phopencode.core.ssh.api.HostKeyDecision
import io.github.thewisekd.phopencode.core.ssh.api.HostKeyVerifier
import io.github.thewisekd.phopencode.core.ssh.api.SshException
import io.github.thewisekd.phopencode.core.ssh.api.SshTarget
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import net.schmizz.sshj.userauth.UserAuthException
import org.apache.sshd.common.SshConstants
import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.common.util.buffer.Buffer
import org.apache.sshd.core.CoreModuleProperties
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.keyboard.InteractiveChallenge
import org.apache.sshd.server.auth.keyboard.KeyboardInteractiveAuthenticator
import org.apache.sshd.server.auth.keyboard.UserAuthKeyboardInteractive
import org.apache.sshd.server.auth.keyboard.UserAuthKeyboardInteractiveFactory
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.apache.sshd.server.auth.password.UserAuthPasswordFactory
import org.apache.sshd.server.session.ServerSession
import org.junit.jupiter.api.Timeout

@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class KeyboardInteractiveAuthTest {
    private val connector = SshjConnector()
    private val closeables = mutableListOf<AutoCloseable>()

    private fun <T : AutoCloseable> T.closeLater(): T = also { closeables += it }

    @AfterTest
    fun tearDown() {
        closeables.asReversed().forEach { runCatching { it.close() } }
    }

    private fun test(body: suspend () -> Unit) = runBlocking { withTimeout(30.seconds) { body() } }

    private fun kbdServer(
        authenticator: KeyboardInteractiveAuthenticator,
        passwordAuthenticator: PasswordAuthenticator? = null,
        authMethods: String? = null,
        customKbdFactory: UserAuthKeyboardInteractiveFactory? = null,
    ): SshServer = SshServer.setUpDefaultServer().apply {
        host = "127.0.0.1"
        port = 0
        keyPairProvider = KeyPairProvider.wrap(TestKeys.ed25519())
        this.passwordAuthenticator = passwordAuthenticator
        this.publickeyAuthenticator = null
        this.keyboardInteractiveAuthenticator = authenticator
        userAuthFactories = buildList {
            if (passwordAuthenticator != null) add(UserAuthPasswordFactory.INSTANCE)
            add(customKbdFactory ?: UserAuthKeyboardInteractiveFactory.INSTANCE)
        }
        if (authMethods != null) CoreModuleProperties.AUTH_METHODS.set(this, authMethods)
        start()
    }.also { closeables += AutoCloseable { it.stop(true) } }

    private fun target(server: SshServer) = SshTarget("127.0.0.1", server.port, TestSecrets.USER)

    @Test
    fun `falls back to single-prompt non-echoing keyboard-interactive when password auth is refused`() = test {
        val seenResponses = CopyOnWriteArrayList<List<String>>()
        val server = kbdServer(
            authenticator = object : KeyboardInteractiveAuthenticator {
                override fun generateChallenge(
                    session: ServerSession,
                    username: String,
                    lang: String,
                    subMethods: String,
                ): InteractiveChallenge = InteractiveChallenge().apply {
                    // Non-English prompt text should still work as long as it is a single non-echoing prompt.
                    addPrompt("Parola: ", false)
                }

                override fun authenticate(
                    session: ServerSession,
                    username: String,
                    responses: List<String>,
                ): Boolean {
                    seenResponses += responses.toList()
                    return username == TestSecrets.USER && responses == listOf(TestSecrets.PASSWORD)
                }
            },
        )
        val credential = password()
        val session = connector.connect(target(server), credential, ACCEPT).closeLater()
        assertTrue(session.connected.value)
        assertEquals(listOf(listOf(TestSecrets.PASSWORD)), seenResponses)
    }

    @Test
    fun `falls back when password method returns failure and keyboard-interactive is allowed`() = test {
        val passwordCalls = AtomicInteger()
        val server = kbdServer(
            passwordAuthenticator = PasswordAuthenticator { _, _, _ ->
                passwordCalls.incrementAndGet()
                false
            },
            authenticator = object : KeyboardInteractiveAuthenticator {
                override fun generateChallenge(
                    session: ServerSession,
                    username: String,
                    lang: String,
                    subMethods: String,
                ): InteractiveChallenge = InteractiveChallenge().apply {
                    addPrompt("Password: ", false)
                }

                override fun authenticate(
                    session: ServerSession,
                    username: String,
                    responses: List<String>,
                ): Boolean = username == TestSecrets.USER && responses == listOf(TestSecrets.PASSWORD)
            },
        )
        val session = connector.connect(target(server), password(), ACCEPT).closeLater()
        assertTrue(session.connected.value)
        assertEquals(1, passwordCalls.get())
    }

    @Test
    fun `a drop before the first interactive challenge is not a password refusal`() = test {
        val passwordCalls = AtomicInteger()
        val fallbackCalls = AtomicInteger()
        val server = kbdServer(
            passwordAuthenticator = PasswordAuthenticator { _, _, _ ->
                passwordCalls.incrementAndGet()
                false
            },
            authenticator = object : KeyboardInteractiveAuthenticator {
                override fun generateChallenge(
                    session: ServerSession,
                    username: String,
                    lang: String,
                    subMethods: String,
                ): InteractiveChallenge? {
                    fallbackCalls.incrementAndGet()
                    session.close(true)
                    return null
                }

                override fun authenticate(session: ServerSession, username: String, responses: List<String>) = false
            },
        )
        assertFailsWith<SshException.ConnectionFailed> {
            connector.connect(target(server), password(), ACCEPT).closeLater()
        }
        assertEquals(1, passwordCalls.get())
        assertEquals(1, fallbackCalls.get())
    }

    @Test
    fun `a socket timeout wrapped by user authentication is not a refusal`() {
        assertFalse(loginRefused(UserAuthException(SocketTimeoutException())))
    }

    @Test
    fun `wrong password over keyboard-interactive fails with AuthenticationFailed`() = test {
        val seenResponses = CopyOnWriteArrayList<List<String>>()
        val server = kbdServer(
            authenticator = object : KeyboardInteractiveAuthenticator {
                override fun generateChallenge(
                    session: ServerSession,
                    username: String,
                    lang: String,
                    subMethods: String,
                ): InteractiveChallenge = InteractiveChallenge().apply {
                    addPrompt("Password: ", false)
                }

                override fun authenticate(
                    session: ServerSession,
                    username: String,
                    responses: List<String>,
                ): Boolean {
                    seenResponses += responses.toList()
                    return responses == listOf(TestSecrets.PASSWORD)
                }
            },
        )
        assertFailsWith<SshException.AuthenticationFailed> {
            connector.connect(target(server), password(TestSecrets.WRONG_PASSWORD), ACCEPT).closeLater()
        }
        assertEquals(listOf(listOf(TestSecrets.WRONG_PASSWORD)), seenResponses)
    }

    @Test
    fun `refuses an echoing prompt without sending the password`() = test {
        val received = CopyOnWriteArrayList<List<String>>()
        val server = kbdServer(
            authenticator = object : KeyboardInteractiveAuthenticator {
                override fun generateChallenge(
                    session: ServerSession,
                    username: String,
                    lang: String,
                    subMethods: String,
                ): InteractiveChallenge = InteractiveChallenge().apply {
                    addPrompt("Password: ", true)
                }

                override fun authenticate(
                    session: ServerSession,
                    username: String,
                    responses: List<String>,
                ): Boolean {
                    received += responses.toList()
                    return true
                }
            },
        )
        assertFailsWith<SshException.AuthenticationFailed> {
            connector.connect(target(server), password(), ACCEPT).closeLater()
        }
        assertTrue(received.isEmpty(), "Password must never be sent to an echoing prompt, got $received")
    }

    @Test
    fun `refuses multi-prompt challenges without sending the password`() = test {
        val received = CopyOnWriteArrayList<List<String>>()
        val server = kbdServer(
            authenticator = object : KeyboardInteractiveAuthenticator {
                override fun generateChallenge(
                    session: ServerSession,
                    username: String,
                    lang: String,
                    subMethods: String,
                ): InteractiveChallenge = InteractiveChallenge().apply {
                    addPrompt("Password: ", false)
                    addPrompt("Verification code: ", false)
                }

                override fun authenticate(
                    session: ServerSession,
                    username: String,
                    responses: List<String>,
                ): Boolean {
                    received += responses.toList()
                    return true
                }
            },
        )
        assertFailsWith<SshException.AuthenticationFailed> {
            connector.connect(target(server), password(), ACCEPT).closeLater()
        }
        assertTrue(received.isEmpty(), "Password must never be sent to a multi-prompt challenge, got $received")
    }

    @Test
    fun `allows four notices before the single non-echoing password prompt`() = test {
        val rounds = CopyOnWriteArrayList<List<String>>()
        val server = noticeServer(4, rounds)
        val session = connector.connect(target(server), password(), ACCEPT).closeLater()
        assertTrue(session.connected.value)
        assertEquals(List(4) { emptyList<String>() } + listOf(listOf(TestSecrets.PASSWORD)), rounds)
    }

    @Test
    fun `refuses a fifth notice without answering it or sending the password`() = test {
        val rounds = CopyOnWriteArrayList<List<String>>()
        val server = noticeServer(5, rounds)
        assertFailsWith<SshException.AuthenticationFailed> {
            connector.connect(target(server), password(), ACCEPT).closeLater()
        }
        assertEquals(List(4) { emptyList<String>() }, rounds)
    }

    private fun noticeServer(notices: Int, rounds: MutableList<List<String>>): SshServer {
        val factory = object : UserAuthKeyboardInteractiveFactory() {
            override fun createUserAuth(session: ServerSession): UserAuthKeyboardInteractive =
                object : UserAuthKeyboardInteractive() {
                    override fun doAuth(buffer: Buffer, init: Boolean): Boolean? {
                        if (init) {
                            buffer.getString() // language tag
                            buffer.getString() // submethods
                        } else {
                            if (buffer.getUByte() != SshConstants.SSH_MSG_USERAUTH_INFO_RESPONSE.toInt()) return false
                            val responses = List(buffer.getInt()) { buffer.getString() }
                            rounds += responses
                            if (rounds.size > notices) return responses == listOf(TestSecrets.PASSWORD)
                            if (responses.isNotEmpty()) return false
                        }
                        val challenge = InteractiveChallenge().apply {
                            if (rounds.size < notices) interactionInstruction = "Welcome"
                            else addPrompt("Password: ", false)
                        }
                        val pkt = session.createBuffer(SshConstants.SSH_MSG_USERAUTH_INFO_REQUEST)
                        challenge.append(pkt)
                        session.writePacket(pkt)
                        return null
                    }
                }
        }
        return kbdServer(
            authenticator = KeyboardInteractiveAuthenticator.NONE,
            customKbdFactory = factory,
        )
    }

    @Test
    fun `refuses a second prompt round without sending the password twice`() = test {
        val seenRounds = CopyOnWriteArrayList<List<String>>()
        val factory = object : UserAuthKeyboardInteractiveFactory() {
            override fun createUserAuth(session: ServerSession): UserAuthKeyboardInteractive =
                object : UserAuthKeyboardInteractive() {
                    override fun doAuth(buffer: Buffer, init: Boolean): Boolean? {
                        if (init) {
                            buffer.getString() // language tag
                            buffer.getString() // submethods
                            val first = InteractiveChallenge().apply { addPrompt("Password: ", false) }
                            val pkt = session.createBuffer(SshConstants.SSH_MSG_USERAUTH_INFO_REQUEST)
                            first.append(pkt)
                            session.writePacket(pkt)
                            return null
                        }
                        if (buffer.getUByte() != SshConstants.SSH_MSG_USERAUTH_INFO_RESPONSE.toInt()) return false
                        val count = buffer.getInt()
                        val responses = List(count) { buffer.getString() }
                        seenRounds += responses
                        if (seenRounds.size == 1) {
                            val second = InteractiveChallenge().apply { addPrompt("OTP: ", false) }
                            val pkt = session.createBuffer(SshConstants.SSH_MSG_USERAUTH_INFO_REQUEST)
                            second.append(pkt)
                            session.writePacket(pkt)
                            return null
                        }
                        return true
                    }
                }
        }
        val server = kbdServer(
            authenticator = KeyboardInteractiveAuthenticator.NONE,
            customKbdFactory = factory,
        )
        assertFailsWith<SshException.AuthenticationFailed> {
            connector.connect(target(server), password(), ACCEPT).closeLater()
        }
        assertEquals(1, seenRounds.size, "Password must not be sent to a second prompt round: $seenRounds")
    }

    @Test
    fun `does not fall back to keyboard-interactive after partial success on password`() = test {
        val acceptedPasswords = AtomicInteger()
        val kbdCalled = AtomicInteger()
        val server = kbdServer(
            passwordAuthenticator = PasswordAuthenticator { user, pass, _ ->
                val accepted = user == TestSecrets.USER && pass == TestSecrets.PASSWORD
                if (accepted) acceptedPasswords.incrementAndGet()
                accepted
            },
            authenticator = object : KeyboardInteractiveAuthenticator {
                override fun generateChallenge(
                    session: ServerSession,
                    username: String,
                    lang: String,
                    subMethods: String,
                ): InteractiveChallenge {
                    kbdCalled.incrementAndGet()
                    return InteractiveChallenge().apply { addPrompt("2FA code: ", false) }
                }

                override fun authenticate(
                    session: ServerSession,
                    username: String,
                    responses: List<String>,
                ): Boolean = true
            },
            authMethods = "password,keyboard-interactive",
        )
        assertFailsWith<SshException.AuthenticationFailed> {
            connector.connect(target(server), password(), ACCEPT).closeLater()
        }
        assertEquals(1, acceptedPasswords.get(), "Password must have succeeded as the first factor")
        assertEquals(0, kbdCalled.get(), "Must not send password into a 2FA keyboard-interactive factor")
    }

    @Test
    fun `a connection dropped during keyboard-interactive fails with ConnectionFailed`() = test {
        val server = kbdServer(
            authenticator = object : KeyboardInteractiveAuthenticator {
                override fun generateChallenge(
                    session: ServerSession,
                    username: String,
                    lang: String,
                    subMethods: String,
                ): InteractiveChallenge = InteractiveChallenge().apply {
                    addPrompt("Password: ", false)
                }

                override fun authenticate(
                    session: ServerSession,
                    username: String,
                    responses: List<String>,
                ): Boolean {
                    session.close(true)
                    return false
                }
            },
        )
        assertFailsWith<SshException.ConnectionFailed> {
            connector.connect(target(server), password(), ACCEPT).closeLater()
        }
    }

    private companion object {
        val ACCEPT = HostKeyVerifier { _, _ -> HostKeyDecision.Accept }
    }
}
