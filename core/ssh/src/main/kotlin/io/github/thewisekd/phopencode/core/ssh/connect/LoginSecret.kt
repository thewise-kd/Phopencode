package io.github.thewisekd.phopencode.core.ssh.connect

import io.github.thewisekd.phopencode.core.ssh.api.SshCredential
import io.github.thewisekd.phopencode.core.ssh.api.SshException
import java.io.CharArrayReader
import java.security.KeyPair
import java.util.concurrent.CopyOnWriteArrayList
import net.schmizz.sshj.Config
import net.schmizz.sshj.common.Buffer
import net.schmizz.sshj.common.Factory
import net.schmizz.sshj.common.Message
import net.schmizz.sshj.common.SSHPacket
import net.schmizz.sshj.userauth.UserAuthException
import net.schmizz.sshj.userauth.keyprovider.KeyFormat
import net.schmizz.sshj.userauth.keyprovider.KeyPairWrapper
import net.schmizz.sshj.userauth.keyprovider.KeyProviderUtil
import net.schmizz.sshj.userauth.method.AuthKeyboardInteractive
import net.schmizz.sshj.userauth.method.AuthMethod
import net.schmizz.sshj.userauth.method.AuthPassword
import net.schmizz.sshj.userauth.method.AuthPublickey
import net.schmizz.sshj.userauth.method.ChallengeResponseProvider
import net.schmizz.sshj.userauth.password.PasswordFinder
import net.schmizz.sshj.userauth.password.Resource

internal interface KeyboardInteractiveFallback : AuthMethod {
    val receivedChallenge: Boolean
}

/**
 * A credential turned into an sshj login method for one connect. It works on copies, so the
 * caller's arrays stay the caller's, and [wipe] overwrites every copy it handed to sshj. It never
 * makes a `String` of a secret.
 */
internal class LoginSecret private constructor(
    val method: AuthMethod,
    val fallback: KeyboardInteractiveFallback?,
    private val copies: Copies,
) {
    fun wipe() = copies.wipe()

    override fun toString(): String = "LoginSecret(***)"

    private class Copies {
        private val arrays = CopyOnWriteArrayList<CharArray>()

        fun of(source: CharArray): CharArray = source.copyOf().also { arrays += it }

        fun wipe() = arrays.forEach { it.fill(ZERO) }
    }

    /** Hands sshj a fresh copy on each request, since sshj may keep or blank what it gets. */
    private class Finder(private val secret: CharArray?, private val copies: Copies) : PasswordFinder {
        override fun reqPassword(resource: Resource<*>?): CharArray? = secret?.let(copies::of)

        override fun shouldRetry(resource: Resource<*>?): Boolean = false
    }

    /**
     * Single-prompt, non-echoing `keyboard-interactive` password method for servers that disable
     * plain `password` auth in favor of PAM `keyboard-interactive`.
     *
     * Allows at most [MAX_EMPTY_ROUNDS] zero-prompt notice packets (RFC 4256 §3.2) without sending
     * any secret, answers at most one single-prompt non-echoing challenge with a fresh wipeable
     * copy of the password, and rejects multi-prompt, echoing, or subsequent challenges before any
     * secret can leave the client.
     */
    private class SinglePromptKeyboardInteractive(
        private val provider: SinglePasswordProvider,
    ) : AuthKeyboardInteractive(provider), KeyboardInteractiveFallback {
        private var emptyRounds = 0

        @Volatile
        override var receivedChallenge: Boolean = false
            private set

        constructor(secret: CharArray, copies: Copies) : this(SinglePasswordProvider(secret, copies))

        override fun handle(msg: Message, buf: SSHPacket) {
            if (msg != Message.USERAUTH_60) {
                super.handle(msg, buf)
                return
            }
            receivedChallenge = true
            val start = buf.rpos()
            try {
                buf.readString() // name
                buf.readString() // instruction
                buf.readString() // language tag
                val count = buf.readUInt32AsInt()
                if (count == 0) {
                    if (++emptyRounds > MAX_EMPTY_ROUNDS) {
                        throw UserAuthException("Too many keyboard-interactive rounds")
                    }
                    buf.rpos(start)
                    super.handle(msg, buf)
                    return
                }
                if (count != 1 || provider.answered) {
                    throw UserAuthException("Unexpected keyboard-interactive prompt")
                }
                buf.readString() // prompt text
                val echo = buf.readBoolean()
                if (echo) {
                    throw UserAuthException("Echoing keyboard-interactive prompt refused")
                }
            } catch (failure: Buffer.BufferException) {
                throw UserAuthException(failure)
            }
            buf.rpos(start)
            super.handle(msg, buf)
        }
    }

    private class SinglePasswordProvider(
        private val secret: CharArray,
        private val copies: Copies,
    ) : ChallengeResponseProvider {
        @Volatile
        var answered: Boolean = false
            private set

        override fun getSubmethods(): List<String> = emptyList()

        override fun init(resource: Resource<*>?, name: String?, instruction: String?) = Unit

        override fun getResponse(prompt: String?, echo: Boolean): CharArray {
            if (echo || answered) return CharArray(0)
            answered = true
            return copies.of(secret)
        }

        override fun shouldRetry(): Boolean = false
    }

    companion object {
        private const val ZERO = '\u0000'
        private const val MAX_EMPTY_ROUNDS = 4

        /**
         * Reads a key here, before any network work, so a key that cannot be read never opens a
         * connection.
         *
         * @throws SshException.AuthenticationFailed for a key that cannot be read, including a
         *   wrong or missing passphrase. No cause: a parser's message may quote the key.
         */
        fun of(credential: SshCredential, config: Config): LoginSecret {
            val copies = Copies()
            return when (credential) {
                is SshCredential.Password -> {
                    val passwordCopy = copies.of(credential.password)
                    LoginSecret(
                        method = AuthPassword(Finder(passwordCopy, copies)),
                        fallback = SinglePromptKeyboardInteractive(passwordCopy, copies),
                        copies = copies,
                    )
                }

                is SshCredential.PrivateKey -> try {
                    LoginSecret(
                        method = AuthPublickey(KeyPairWrapper(readKey(credential, config, copies))),
                        fallback = null,
                        copies = copies,
                    )
                } catch (failure: Exception) {
                    copies.wipe()
                    throw SshException.AuthenticationFailed()
                }
            }
        }

        private fun readKey(credential: SshCredential.PrivateKey, config: Config, copies: Copies): KeyPair {
            val text = copies.of(credential.privateKey)
            val passphrase = credential.passphrase?.let(copies::of)
            val format = KeyProviderUtil.detectKeyFileFormat(CharArrayReader(text), false)
            check(format != KeyFormat.Unknown) { "Unknown key format" }
            val provider = checkNotNull(Factory.Named.Util.create(config.fileKeyProviderFactories, format.toString())) {
                "No reader for the key format"
            }
            provider.init(CharArrayReader(text), Finder(passphrase, copies))
            // Both halves now, while the text is still there; the copies are wiped after login.
            return KeyPair(checkNotNull(provider.public), checkNotNull(provider.private))
        }
    }
}
