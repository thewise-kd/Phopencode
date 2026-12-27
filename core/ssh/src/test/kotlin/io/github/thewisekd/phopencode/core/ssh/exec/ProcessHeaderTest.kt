package io.github.thewisekd.phopencode.core.ssh.exec

import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

class ProcessHeaderTest {
    @TempDir
    lateinit var dir: Path

    private fun read(text: String) = ByteArrayInputStream(text.encodeToByteArray()).let { input ->
        val header = ProcessHeader.read(input)
        Triple(header.pid, header.leftover.decodeToString(), input.readBytes().decodeToString())
    }

    @Test
    fun `a complete header gives the pid and consumes only itself`() {
        assertEquals(Triple(4242L, "", "output"), read("phopencode-exec-pid=4242\noutput"))
    }

    @Test
    fun `output without the header is kept`() {
        assertEquals(Triple(null, "h", "ello"), read("hello"))
        assertEquals(Triple(null, "", ""), read(""))
    }

    @Test
    fun `a header cut short is kept as output`() {
        assertEquals(Triple(null, "phopencode-exec-pid=12", ""), read("phopencode-exec-pid=12"))
        assertEquals(Triple(null, "phopencode-exec", ""), read("phopencode-exec"))
    }

    @Test
    fun `a malformed number is kept as output`() {
        assertEquals(Triple(null, "phopencode-exec-pid=12x", "\nrest"), read("phopencode-exec-pid=12x\nrest"))
        assertEquals(Triple(null, "phopencode-exec-pid=\n", "rest"), read("phopencode-exec-pid=\nrest"))
        assertEquals(
            Triple(null, "phopencode-exec-pid=12345678901", "\n"),
            read("phopencode-exec-pid=12345678901\n"),
        )
    }

    @Test
    fun `pids 0 and 1 are consumed but never killed`() {
        assertEquals(Triple(null, "", "x"), read("phopencode-exec-pid=1\nx"))
        assertEquals(Triple(null, "", "x"), read("phopencode-exec-pid=0\nx"))
    }

    @Test
    fun `the wrapper passes the inner command with no quotes, backslashes, whitespace or newlines`() {
        val hostile = "echo 'a\\' \"b\" \\\\ \$HOME \$(id) `id` !1\nline2\t\rçğıöşü İI"
        val wrapped = ProcessHeader.wrap(hostile).commandLine
        val marker = " phopencode-exec "
        val idx = wrapped.indexOf(marker)
        assertTrue(idx > 0, "Expected phopencode-exec argument in: $wrapped")
        val encodedArg = wrapped.substring(idx + marker.length)
        assertTrue(encodedArg.isNotEmpty(), "Encoded argument must not be empty")
        assertTrue(
            encodedArg.none { it == '\'' || it == '"' || it == '\\' || it.isWhitespace() || it == '\n' || it == '\r' },
            "Encoded argument must contain no quotes, backslashes, whitespace or newlines: $encodedArg",
        )
        assertTrue(
            encodedArg.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in setOf('.', '/', '-', '_') },
            "Encoded argument must contain only shell-agnostic token characters: $encodedArg",
        )
        // Outer command itself must have no newlines, no history expansion '!', and no fish-escaped '\'' or '\\' inside quotes.
        assertFalse('\n' in wrapped, wrapped)
        assertFalse('\r' in wrapped, wrapped)
        assertFalse('!' in wrapped, wrapped)
        val firstQuote = wrapped.indexOf('\'')
        val lastQuote = wrapped.lastIndexOf('\'')
        if (firstQuote >= 0) {
            assertTrue(lastQuote > firstQuote, wrapped)
            val quoted = wrapped.substring(firstQuote + 1, lastQuote)
            assertFalse('\'' in quoted, "Single-quoted wrapper must not contain embedded single quotes: $quoted")
            assertFalse("\\\\" in quoted, "Single-quoted wrapper must not contain double backslashes (fish unescapes them): $quoted")
            assertFalse("\\'" in quoted, "Single-quoted wrapper must not contain escaped quotes (fish unescapes them): $quoted")
        }
    }

    @Test
    fun `the wrapper runs hostile commands identically across POSIX shells and under fish and csh parsing rules`() {
        val commands = listOf(
            "printf '%s' 'a'\"'\"'b'",
            "printf '%s' 'back\\slash \\\\ \\'\"'\"' \\n \\0 \\141 \\c %s'",
            "printf '%s' '0'7'01234567'",
            "printf '%s' '!1 ~ * ? [a] {b,c} \$HOME \$(id) `id` çğıöşü İI'",
            "printf 'line1\\n'\nprintf 'line2\\n'\n\n",
            "printf '%s' \"\$IFS\"",
            "printf '%s' \"\$_p\"",
            "true",
        )
        val shells = listOf(
            listOf("/bin/sh"),
            listOf("/usr/bin/dash"),
            listOf("/bin/bash"),
            listOf("/bin/bash", "--posix"),
            listOf("/usr/bin/busybox", "ash"),
        ).filter { Files.isExecutable(Path.of(it.first())) }
        assertTrue(shells.isNotEmpty(), "Precondition: at least /bin/sh must exist")

        for (command in commands) {
            val wrapped = ProcessHeader.wrap(command).commandLine
            val expected = runShell(listOf("/bin/sh", "-c", command))
            assertEquals(0, expected.exitCode, "Test command failed in /bin/sh: $command -> ${expected.stderr.decodeToString()}")
            for (shell in shells) {
                val actual = runShell(shell + listOf("-c", wrapped))
                val header = ProcessHeader.read(ByteArrayInputStream(actual.stdout))
                assertTrue(header.pid != null && header.pid > 1, "Expected valid PID header for $shell on $command")
                val body = actual.stdout.drop(actual.stdout.indexOf('\n'.code.toByte()) + 1).toByteArray()
                assertContentEquals(expected.stdout, body, "stdout mismatch for $shell on $command")
                assertContentEquals(expected.stderr, actual.stderr, "stderr mismatch for $shell on $command")
                assertEquals(expected.exitCode, actual.exitCode, "exit mismatch for $shell on $command")
            }
            // Simulate fish & csh/tcsh argv tokenization of the outer line and pass directly to sh without a login shell.
            val fishArgs = tokenizeAsFish(wrapped)
            assertEquals("exec", fishArgs[0])
            val viaFish = runShell(fishArgs.drop(1))
            val body = viaFish.stdout.drop(viaFish.stdout.indexOf('\n'.code.toByte()) + 1).toByteArray()
            assertContentEquals(expected.stdout, body, "fish-parsed stdout mismatch on $command")
            assertEquals(expected.exitCode, viaFish.exitCode, "fish-parsed exit mismatch on $command")
        }
    }

    @Test
    fun `the kill command runs inside sh and stays safe across non-POSIX login shells`() {
        val kill = ProcessHeader.killCommand(321)
        assertTrue(kill.startsWith("exec sh -c '") && kill.endsWith("'"), kill)
        val inner = kill.removePrefix("exec sh -c '").removeSuffix("'")
        assertEquals(
            "kill -s KILL -- -321 2>/dev/null || kill -KILL -321 2>/dev/null || kill -s KILL 321 2>/dev/null",
            inner,
        )
        assertFalse('\'' in inner, inner)
        assertFalse('\\' in inner, inner)
        assertFalse('!' in inner, inner)
        assertFalse('\n' in inner, inner)
        assertFailsWith<IllegalArgumentException> { ProcessHeader.killCommand(1) }
    }

    @Test
    fun `leftover bytes are exact`() {
        val bytes = byteArrayOf('p'.code.toByte(), -1, 0)
        val header = ProcessHeader.read(ByteArrayInputStream(bytes))
        assertNull(header.pid)
        assertContentEquals(bytes.copyOf(2), header.leftover)
    }

    private data class ShellOut(val stdout: ByteArray, val stderr: ByteArray, val exitCode: Int)

    @Test
    fun `the shell helper supplies EOF and drains stderr even with stdout open`() {
        val result = runShell(listOf("sh", "-c", "cat; head -c 1048576 /dev/zero >&2; printf done"))
        assertEquals(0, result.exitCode)
        assertEquals("done", result.stdout.decodeToString())
        assertEquals(1048576, result.stderr.size)
    }

    private fun runShell(argv: List<String>): ShellOut {
        val stdout = dir.resolve("stdout")
        val stderr = dir.resolve("stderr")
        val proc = ProcessBuilder(argv).apply {
            environment()["IFS"] = " \t\n"
            environment()["_p"] = "inherited ç"
            redirectOutput(stdout.toFile())
            redirectError(stderr.toFile())
        }.start()
        try {
            proc.outputStream.close()
            assertTrue(proc.waitFor(10, TimeUnit.SECONDS), "Command timed out: ${argv.first()}")
            return ShellOut(Files.readAllBytes(stdout), Files.readAllBytes(stderr), proc.exitValue())
        } finally {
            if (proc.isAlive) {
                proc.descendants().use { children -> children.forEach { it.destroyForcibly() } }
                proc.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
            }
        }
    }

    /**
     * Tokenizes a command line using fish's single-quote rules (where `\'` and `\\` are escapes
     * inside `'...'`) and rejects unquoted shell metacharacters or csh-breaking constructs.
     */
    private fun tokenizeAsFish(line: String): List<String> {
        val args = mutableListOf<String>()
        val current = StringBuilder()
        var inSingle = false
        var hasToken = false
        var i = 0
        while (i < line.length) {
            val c = line[i]
            if (inSingle) {
                when {
                    c == '\'' -> inSingle = false
                    c == '\\' && i + 1 < line.length && (line[i + 1] == '\'' || line[i + 1] == '\\') -> {
                        current.append(line[i + 1])
                        i++
                    }
                    else -> current.append(c)
                }
            } else {
                when {
                    c == ' ' || c == '\t' -> if (hasToken) {
                        args += current.toString()
                        current.clear()
                        hasToken = false
                    }
                    c == '\'' -> {
                        inSingle = true
                        hasToken = true
                    }
                    c in setOf('"', '\\', '\n', '\r', '$', '`', ';', '|', '&', '<', '>', '(', ')', '[', ']', '{', '}', '*', '?', '!', '#', '~') ->
                        error("Unsafe unquoted character '$c' in: $line")
                    else -> {
                        current.append(c)
                        hasToken = true
                    }
                }
            }
            i++
        }
        assertFalse(inSingle, "Unclosed single quote under fish rules: $line")
        if (hasToken) args += current.toString()
        return args
    }
}
