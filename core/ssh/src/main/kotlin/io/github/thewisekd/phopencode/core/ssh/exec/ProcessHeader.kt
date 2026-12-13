package io.github.thewisekd.phopencode.core.ssh.exec

import java.io.ByteArrayOutputStream
import java.io.InputStream

/**
 * A process without a terminal survives the end of its channel, so ending it takes its process ID.
 * Every command therefore runs inside a small POSIX `sh` wrapper that prints its shell's ID as the
 * first line of stdout and then replaces itself with the command, keeping that ID.
 *
 * OpenSSH starts the login shell of a command without a terminal in a new session, so that ID also
 * names the process group, and killing the group reaches the command's children too.
 *
 * The login shell may not be POSIX `sh` (for example `fish`, where single quotes unescape `\'` and
 * `\\`, or `csh`/`tcsh`, where single quotes cannot span newlines and `2>/dev/null` is not stderr
 * redirection). Both [wrap] and [killCommand] therefore hand off to `exec sh -c '...'` using only
 * single-quoted scripts free of `'`, `\\`, `\'`, `!` and newlines, and [wrap] encodes the inner
 * command using only `[A-Za-z0-9._/-]` so the login shell sees no quotes, backslashes, whitespace
 * or newlines in it. The inner `sh` decodes it with POSIX shell builtins alone (no external binary
 * and no modification to the command's `IFS` or environment).
 */
internal object ProcessHeader {
    private const val PREFIX = "phopencode-exec-pid="
    private val prefix = PREFIX.encodeToByteArray()
    private const val MAX_DIGITS = 10
    private const val NEWLINE = '\n'.code

    private val WRAPPER_SCRIPT: String = $$$"""
        echo $$${PREFIX}$$; _p=$(set -f; IFS=_; set -- $1; _h=$1; shift; _t=; [ $# -gt 0 ] && _t=$(printf "\134%s" "$@"); printf %b "$_h$_t"); _p=${_p#x}; set -- "${_p%x}"; unset _p; exec sh -c "$1" sh
    """.trimIndent()

    fun wrap(command: String): String {
        require('\u0000' !in command) { "Command contains a NUL byte" }
        return "exec sh -c '$WRAPPER_SCRIPT' phopencode-exec ${encode(command)}"
    }

    /**
     * Kills the process group led by [pid], regardless of the account's login shell. Wraps the
     * POSIX kill sequence in `exec sh -c '...'` so non-POSIX login shells (`csh`/`tcsh`, `fish`)
     * never misparse `2>/dev/null` or `||`. The POSIX form with `--` comes first; shells whose
     * `kill` builtin does not take `--` (some older dash releases) get the XSI form
     * `-KILL -<group>`. Only if the group cannot be signalled at all is the single process killed.
     * The ID is a number parsed by [read], never text from a caller.
     */
    fun killCommand(pid: Long): String {
        require(pid > 1) { "Not a process ID" }
        return "exec sh -c 'kill -s KILL -- -$pid 2>/dev/null || kill -KILL -$pid 2>/dev/null || kill -s KILL $pid 2>/dev/null'"
    }

    /**
     * Encodes [command] as one shell-agnostic token made only of `[A-Za-z0-9._/-]`, bracketed by
     * `x` sentinels so it is never empty, never starts with `-` or `_`, and preserves trailing
     * newlines through `$(...)`. Non-safe UTF-8 bytes (and any octal digit immediately following
     * an escaped byte) are encoded as `_0NNN` for POSIX `printf %b`.
     */
    private fun encode(command: String): String {
        val bytes = command.encodeToByteArray()
        val out = StringBuilder(bytes.size + 16)
        out.append('x')
        var prevEncoded = false
        for (raw in bytes) {
            val b = raw.toInt() and 0xff
            val isOctalDigit = b in '0'.code..'7'.code
            val safe = (b in 'A'.code..'Z'.code) ||
                (b in 'a'.code..'z'.code) ||
                b == '-'.code ||
                b == '.'.code ||
                b == '/'.code ||
                (b in '0'.code..'9'.code && !(prevEncoded && isOctalDigit))
            if (safe) {
                out.append(b.toChar())
                prevEncoded = false
            } else {
                out.append("_0")
                out.append((b ushr 6) and 7)
                out.append((b ushr 3) and 7)
                out.append(b and 7)
                prevEncoded = true
            }
        }
        out.append('x')
        return out.toString()
    }

    /**
     * @property pid Null when stdout did not start with the header, for example on a server whose
     *   shell is not POSIX; such a process can only be ended by closing its channel.
     * @property leftover Bytes read while looking for the header that are the command's own output.
     */
    class Header(val pid: Long?, val leftover: ByteArray)

    /** Reads the header from the start of stdout, at most a few dozen bytes. Blocks until then. */
    fun read(input: InputStream): Header {
        val parser = Parser()
        while (true) parser.feed(input.read())?.let { return it }
    }

    /**
     * Decides the header one byte at a time. It keeps its place, so a read that was interrupted
     * can be continued later by another thread without losing a byte.
     */
    class Parser {
        private val seen = ByteArrayOutputStream(prefix.size + MAX_DIGITS + 1)
        private var matched = 0
        private var pid = 0L
        private var digits = 0

        /** Takes the next byte of stdout, or -1 at its end; returns the header once it is decided. */
        fun feed(next: Int): Header? {
            if (next < 0) return Header(null, seen.toByteArray())
            seen.write(next)
            if (matched < prefix.size) {
                if (next.toByte() != prefix[matched]) return Header(null, seen.toByteArray())
                matched++
                return null
            }
            if (next == NEWLINE && digits > 0) return Header(pid.takeIf { it > 1 }, ByteArray(0))
            if (next !in '0'.code..'9'.code || digits == MAX_DIGITS) return Header(null, seen.toByteArray())
            pid = pid * 10 + (next - '0'.code)
            digits++
            return null
        }
    }
}
