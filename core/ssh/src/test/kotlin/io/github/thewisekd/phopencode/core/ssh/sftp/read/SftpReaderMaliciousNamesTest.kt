package io.github.thewisekd.phopencode.core.ssh.sftp.read

import io.github.thewisekd.phopencode.core.ssh.api.HostKeyDecision
import io.github.thewisekd.phopencode.core.ssh.api.HostKeyVerifier
import io.github.thewisekd.phopencode.core.ssh.api.SftpFailure
import io.github.thewisekd.phopencode.core.ssh.api.SshException
import io.github.thewisekd.phopencode.core.ssh.api.SshTarget
import io.github.thewisekd.phopencode.core.ssh.connect.SshjConnector
import io.github.thewisekd.phopencode.core.ssh.connect.SshjSession
import io.github.thewisekd.phopencode.core.ssh.connect.TestKeys
import io.github.thewisekd.phopencode.core.ssh.connect.TestSecrets
import io.github.thewisekd.phopencode.core.ssh.connect.password
import java.nio.charset.Charset
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.apache.sshd.common.file.nativefs.NativeFileSystemFactory
import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.common.util.buffer.Buffer
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.apache.sshd.sftp.SftpModuleProperties
import org.apache.sshd.sftp.server.SftpFileSystemAccessor
import org.apache.sshd.sftp.server.SftpSubsystemFactory
import org.apache.sshd.sftp.server.SftpSubsystemProxy
import org.junit.jupiter.api.Timeout

@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class SftpReaderMaliciousNamesTest {
    private val closeables = mutableListOf<AutoCloseable>()
    private val root: Path = Files.createTempDirectory("sftp-bad-names").toRealPath()

    private fun <T : AutoCloseable> T.closeLater(): T = also { closeables += it }

    @OptIn(ExperimentalPathApi::class)
    @AfterTest
    fun tearDown() {
        closeables.asReversed().forEach { runCatching { it.close() } }
        runCatching { root.deleteRecursively() }
    }

    private fun test(body: suspend () -> Unit) = runBlocking { withTimeout(30.seconds) { body() } }

    private fun serverReplacing(
        trigger: String,
        wireBytes: ByteArray,
        charset: Charset = Charsets.UTF_8,
    ): SshServer {
        val accessor = object : SftpFileSystemAccessor {
            override fun putRemoteFileName(
                subsystem: SftpSubsystemProxy,
                f: Path,
                buf: Buffer,
                name: String,
                shortName: Boolean,
            ) {
                if (shortName && name == trigger) {
                    buf.putBytes(wireBytes)
                } else {
                    buf.putString(name, charset)
                }
            }
        }
        val factory = SftpSubsystemFactory.Builder()
            .withFileSystemAccessor(accessor)
            .build()
        return SshServer.setUpDefaultServer().apply {
            host = "127.0.0.1"
            port = 0
            keyPairProvider = KeyPairProvider.wrap(TestKeys.ed25519())
            passwordAuthenticator = PasswordAuthenticator { user, password, _ ->
                user == TestSecrets.USER && password == TestSecrets.PASSWORD
            }
            publickeyAuthenticator = null
            keyboardInteractiveAuthenticator = null
            fileSystemFactory = NativeFileSystemFactory()
            subsystemFactories = listOf(factory)
            if (charset != Charsets.UTF_8) {
                SftpModuleProperties.NAME_DECODING_CHARSET.set(this, charset)
            }
            start()
        }.also { closeables += AutoCloseable { it.stop(true) } }
    }

    private suspend fun openReader(server: SshServer, charset: Charset = Charsets.UTF_8): SftpReader {
        val target = SshTarget("127.0.0.1", server.port, TestSecrets.USER)
        val session = SshjConnector().connect(target, password(), ACCEPT).closeLater() as SshjSession
        if (charset != Charsets.UTF_8) session.client.remoteCharset = charset
        return openSftpReader(session, root.toString()).closeLater()
    }

    @Test
    fun `list rejects server-returned names that are empty or contain slash or NUL`() = test {
        root.resolve("trigger.txt").writeText("x")
        val badNames = listOf(
            "empty" to ByteArray(0),
            "slash" to "a/b".encodeToByteArray(),
            "root-slash" to "/".encodeToByteArray(),
            "parent-escape" to "../secret".encodeToByteArray(),
            "nul" to "a\u0000b".encodeToByteArray(),
        )
        for ((label, wire) in badNames) {
            val server = serverReplacing("trigger.txt", wire)
            val reader = openReader(server)
            val failure = assertFailsWith<SshException.Sftp>("Expected $label to be rejected") {
                reader.list("")
            }
            assertEquals(SftpFailure.Failed, failure.failure, label)
            assertFalse("secret" in failure.stackTraceToString(), label)
        }
    }

    @Test
    fun `list rejects server-returned names containing lone UTF-16 surrogates`() = test {
        root.resolve("trigger.txt").writeText("x")
        // UTF-16BE wire bytes decode directly into Kotlin Strings with lone surrogates in sshj.
        val loneHigh = byteArrayOf(0x00, 'a'.code.toByte(), 0xD8.toByte(), 0x00, 0x00, 'b'.code.toByte())
        val loneLow = byteArrayOf(0x00, 'a'.code.toByte(), 0xDC.toByte(), 0x00, 0x00, 'b'.code.toByte())
        val trailingHigh = byteArrayOf(0x00, 'a'.code.toByte(), 0xD8.toByte(), 0x3D)
        for ((label, wire) in listOf("lone-high" to loneHigh, "lone-low" to loneLow, "trailing-high" to trailingHigh)) {
            val s = serverReplacing("trigger.txt", wire, charset = Charsets.UTF_16BE)
            val reader = openReader(s, charset = Charsets.UTF_16BE)
            val failure = assertFailsWith<SshException.Sftp>("Expected $label to be rejected") {
                reader.list("")
            }
            assertEquals(SftpFailure.Failed, failure.failure, label)
        }
    }

    @Test
    fun `list accepts valid surrogate pairs such as emoji`() = test {
        val emoji = "dosya-😀.txt"
        root.resolve(emoji).writeText("ok")
        val server = serverReplacing("unused", ByteArray(0))
        val reader = openReader(server)
        assertEquals(listOf(emoji), reader.list("").map { it.name })
    }

    private companion object {
        val ACCEPT = HostKeyVerifier { _, _ -> HostKeyDecision.Accept }
    }
}
