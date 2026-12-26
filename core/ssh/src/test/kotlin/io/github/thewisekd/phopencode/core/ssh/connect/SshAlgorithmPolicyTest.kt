package io.github.thewisekd.phopencode.core.ssh.connect

import io.github.thewisekd.phopencode.core.ssh.api.HostKeyDecision
import io.github.thewisekd.phopencode.core.ssh.api.HostKeyVerifier
import io.github.thewisekd.phopencode.core.ssh.api.SshConnectOptions
import io.github.thewisekd.phopencode.core.ssh.api.SshException
import io.github.thewisekd.phopencode.core.ssh.api.SshTarget
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.apache.sshd.common.NamedFactory
import org.apache.sshd.common.cipher.BuiltinCiphers
import org.apache.sshd.common.cipher.Cipher
import org.apache.sshd.common.kex.BuiltinDHFactories
import org.apache.sshd.common.kex.DHG
import org.apache.sshd.common.kex.DHGroupData
import org.apache.sshd.common.kex.KeyExchange
import org.apache.sshd.common.kex.KeyExchangeFactory
import org.apache.sshd.common.kex.KexProposalOption
import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.common.mac.BuiltinMacs
import org.apache.sshd.common.mac.Mac
import org.apache.sshd.common.session.Session
import org.apache.sshd.common.session.SessionListener
import org.apache.sshd.common.signature.BuiltinSignatures
import org.apache.sshd.common.signature.Signature
import org.apache.sshd.server.ServerBuilder
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.apache.sshd.server.kex.DHGEXServer
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Timeout

@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class SshAlgorithmPolicyTest {
    private val connector = SshjConnector()
    private val closeables = mutableListOf<AutoCloseable>()

    private fun <T : AutoCloseable> T.closeLater(): T = also { closeables += it }

    @AfterTest
    fun tearDown() {
        closeables.asReversed().forEach { runCatching { it.close() } }
    }

    private fun test(body: suspend () -> Unit) = runBlocking { withTimeout(30.seconds) { body() } }

    private fun customServer(
        hostKeyPair: KeyPair = TestKeys.ed25519(),
        ciphers: List<NamedFactory<Cipher>>? = null,
        macs: List<NamedFactory<Mac>>? = null,
        kex: List<KeyExchangeFactory>? = null,
        signatures: List<NamedFactory<Signature>>? = null,
        onNegotiated: (Session) -> Unit = {},
    ): SshServer = SshServer.setUpDefaultServer().apply {
        host = "127.0.0.1"
        port = 0
        keyPairProvider = KeyPairProvider.wrap(hostKeyPair)
        if (ciphers != null) cipherFactories = ciphers
        if (macs != null) macFactories = macs
        if (kex != null) keyExchangeFactories = kex
        if (signatures != null) signatureFactories = signatures
        passwordAuthenticator = PasswordAuthenticator { user, password, _ ->
            user == TestSecrets.USER && password == TestSecrets.PASSWORD
        }
        publickeyAuthenticator = null
        keyboardInteractiveAuthenticator = null
        addSessionListener(object : SessionListener {
            override fun sessionEvent(session: Session, event: SessionListener.Event) {
                if (event == SessionListener.Event.KeyEstablished) onNegotiated(session)
            }
        })
        start()
    }.also { closeables += AutoCloseable { it.stop(true) } }

    private suspend fun assertHandshakeRejected(server: SshServer, what: String) {
        val target = SshTarget("127.0.0.1", server.port, TestSecrets.USER)
        assertFailsWith<SshException.ConnectionFailed>("Expected $what to be rejected") {
            connector.connect(target, password(), ACCEPT, SshConnectOptions(connectTimeout = 5.seconds)).closeLater()
        }
    }

    @Test
    fun `hardened Config excludes all weak ciphers, MACs, KEX and host keys and orders AEAD and EtM first`() {
        val config = SshjConnector.CONFIG
        val ciphers = config.cipherFactories.map { it.name }
        val macs = config.macFactories.map { it.name }
        val kex = config.keyExchangeFactories.map { it.name }
        val hostKeys = config.keyAlgorithms.map { it.name }

        val aead = setOf("chacha20-poly1305@openssh.com", "aes256-gcm@openssh.com", "aes128-gcm@openssh.com")
        val ctr = setOf("aes128-ctr", "aes192-ctr", "aes256-ctr")
        assertTrue(ciphers.firstOrNull() in aead, "AEAD must come first: $ciphers")
        assertTrue(ciphers.dropWhile { it in aead }.all { it in ctr }, "Only AES-CTR may follow AEAD: $ciphers")

        val etm = setOf("hmac-sha2-256-etm@openssh.com", "hmac-sha2-512-etm@openssh.com")
        val sha2 = setOf("hmac-sha2-256", "hmac-sha2-512")
        assertTrue(macs.firstOrNull() in etm, "SHA-2 EtM must come first: $macs")
        assertTrue(macs.dropWhile { it in etm }.all { it in sha2 }, "Only SHA-2 MACs may follow EtM: $macs")

        assertTrue(kex.isNotEmpty(), "KEX must not be empty")
        assertTrue(kex.none { "sha1" in it || "group1-" in it }, "1024-bit and SHA-1 KEX must be excluded: $kex")
        assertTrue("ext-info-c" in kex, "ext-info-c must remain enabled for RFC 8308 server-sig-algs: $kex")

        assertTrue(hostKeys.isNotEmpty(), "Host key algorithms must not be empty")
        assertFalse("ssh-dss" in hostKeys, "ssh-dss must be excluded: $hostKeys")
        assertFalse("ssh-rsa" in hostKeys, "SHA-1 ssh-rsa must be excluded: $hostKeys")
        assertTrue(
            hostKeys.none { it.endsWith("-cert-v01@openssh.com") },
            "Unvalidated OpenSSH certificate host keys must be excluded: $hostKeys",
        )
    }

    @Test
    fun `rejects CBC, RC4 and 64-bit ciphers`() = test {
        val weakCiphers = listOf(
            BuiltinCiphers.aes128cbc,
            BuiltinCiphers.aes192cbc,
            BuiltinCiphers.aes256cbc,
            BuiltinCiphers.arcfour128,
            BuiltinCiphers.arcfour256,
            BuiltinCiphers.blowfishcbc,
            BuiltinCiphers.tripledescbc,
        ).filter { it.isSupported }
        assertTrue(weakCiphers.isNotEmpty(), "Precondition: MINA must support at least one weak cipher")
        for (cipher in weakCiphers) {
            val server = customServer(ciphers = listOf(cipher))
            assertHandshakeRejected(server, cipher.name)
        }
    }

    @Test
    fun `rejects MD5, SHA-1 and 96-bit MACs`() = test {
        val weakMacs = listOf(
            BuiltinMacs.hmacmd5,
            BuiltinMacs.hmacmd596,
            BuiltinMacs.hmacsha1,
            BuiltinMacs.hmacsha1etm,
            BuiltinMacs.hmacsha196,
        ).filter { it.isSupported }
        assertTrue(weakMacs.isNotEmpty(), "Precondition: MINA must support at least one weak MAC")
        for (mac in weakMacs) {
            // CTR cipher ensures MAC negotiation is required (AEAD bypasses separate MAC).
            val server = customServer(ciphers = listOf(BuiltinCiphers.aes128ctr), macs = listOf(mac))
            assertHandshakeRejected(server, mac.name)
        }
    }

    @Test
    fun `rejects SHA-1 key exchange`() = test {
        val weakKex = listOf(
            BuiltinDHFactories.dhg1,
            BuiltinDHFactories.dhg14,
            BuiltinDHFactories.dhgex,
        ).filter { it.isSupported }
        assertTrue(weakKex.isNotEmpty(), "Precondition: MINA must support at least one weak KEX")
        for (dh in weakKex) {
            val server = customServer(kex = listOf(ServerBuilder.DH2KEX.apply(dh)))
            assertHandshakeRejected(server, dh.name)
        }
    }

    @Test
    fun `SHA-256 group exchange accepts 2048 bits but rejects 1024 bits`() = test {
        val selected = AtomicReference<Int>()
        fun serverWithGroup(prime: ByteArray): SshServer {
            val gex = object : KeyExchangeFactory {
                override fun getName() = BuiltinDHFactories.dhgex256.getName()

                override fun createKeyExchange(session: Session): KeyExchange =
                    object : DHGEXServer(BuiltinDHFactories.dhgex256, session) {
                        // Use MINA's standard groups, independent of the client's requested range.
                        override fun chooseDH(min: Int, preferred: Int, max: Int): DHG {
                            val p = BigInteger(1, prime)
                            return getDH(p, BigInteger(1, DHGroupData.getG())).also { selected.set(p.bitLength()) }
                        }
                    }
            }
            return customServer(kex = listOf(gex))
        }

        val supported = serverWithGroup(DHGroupData.getP14())
        val target = SshTarget("127.0.0.1", supported.port, TestSecrets.USER)
        connector.connect(target, password(), ACCEPT).closeLater()
        assertEquals(2048, selected.get())

        assertHandshakeRejected(serverWithGroup(DHGroupData.getP1()), "1024-bit DH-GEX-SHA256")
        assertEquals(1024, selected.get())
    }

    @Test
    fun `rejects SHA-1 ssh-rsa host key signature`() = test {
        val server = customServer(
            hostKeyPair = TestKeys.rsa(),
            signatures = listOf(BuiltinSignatures.rsa),
        )
        assertHandshakeRejected(server, "ssh-rsa (SHA-1)")
    }

    @Test
    fun `rejects ssh-dss host key`() = test {
        assumeTrue(BuiltinSignatures.dsa.isSupported, "DSA not supported on this JVM")
        val dsa = KeyPairGenerator.getInstance("DSA").apply { initialize(1024) }.generateKeyPair()
        val server = customServer(
            hostKeyPair = dsa,
            signatures = listOf(BuiltinSignatures.dsa),
        )
        assertHandshakeRejected(server, "ssh-dss")
    }

    @Test
    fun `prefers AEAD ciphers over CTR ciphers`() = test {
        val negotiatedCipher = AtomicReference<String>()
        val server = customServer(
            ciphers = listOf(
                BuiltinCiphers.aes128ctr,
                BuiltinCiphers.aes256ctr,
                BuiltinCiphers.aes256gcm,
                BuiltinCiphers.cc20p1305_openssh,
            ).filter { it.isSupported },
            onNegotiated = { negotiatedCipher.set(it.getNegotiatedKexParameter(KexProposalOption.C2SENC)) },
        )
        connector.connect(SshTarget("127.0.0.1", server.port, TestSecrets.USER), password(), ACCEPT).closeLater()
        val chosen = negotiatedCipher.get()
        assertTrue(
            chosen == "chacha20-poly1305@openssh.com" || chosen == "aes256-gcm@openssh.com" || chosen == "aes128-gcm@openssh.com",
            "Expected AEAD cipher first, negotiated: $chosen",
        )
    }

    @Test
    fun `prefers SHA-2 EtM MACs over non-EtM MACs when CTR is negotiated`() = test {
        val negotiatedMac = AtomicReference<String>()
        val server = customServer(
            ciphers = listOf(BuiltinCiphers.aes256ctr),
            macs = listOf(
                BuiltinMacs.hmacsha256,
                BuiltinMacs.hmacsha512,
                BuiltinMacs.hmacsha256etm,
                BuiltinMacs.hmacsha512etm,
            ),
            onNegotiated = { negotiatedMac.set(it.getNegotiatedKexParameter(KexProposalOption.C2SMAC)) },
        )
        connector.connect(SshTarget("127.0.0.1", server.port, TestSecrets.USER), password(), ACCEPT).closeLater()
        val chosen = negotiatedMac.get()
        assertTrue(
            chosen == "hmac-sha2-256-etm@openssh.com" || chosen == "hmac-sha2-512-etm@openssh.com",
            "Expected SHA-2 EtM MAC first, negotiated: $chosen",
        )
    }

    private companion object {
        val ACCEPT = HostKeyVerifier { _, _ -> HostKeyDecision.Accept }
    }
}
