package io.github.thewisekd.phopencode.core.git.command

import io.github.thewisekd.phopencode.core.ssh.api.ExecEvent
import io.github.thewisekd.phopencode.core.ssh.api.ExecRequest
import io.github.thewisekd.phopencode.core.ssh.api.ExecResult
import io.github.thewisekd.phopencode.core.ssh.api.RemoteExec
import io.github.thewisekd.phopencode.core.ssh.api.SshException
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest

class GitRunnerTest {
    private val dir = "/home/u/project"

    private class ScriptedExec(private val block: suspend (ExecRequest, Long) -> ExecResult) : RemoteExec {
        val requests = mutableListOf<ExecRequest>()
        val limits = mutableListOf<Long>()

        override suspend fun run(request: ExecRequest, maxOutputBytes: Long): ExecResult {
            requests += request
            limits += maxOutputBytes
            return block(request, maxOutputBytes)
        }

        override fun stream(request: ExecRequest): Flow<ExecEvent> = emptyFlow()
    }

    @Test
    fun `a non-zero exit is a result`() = runTest {
        val exec = ScriptedExec { _, _ -> ExecResult("out".toByteArray(), "fatal: nope\n".toByteArray(), 128, null) }
        val result = GitRunner(exec).run(GitCommands.status(dir))
        assertFalse(result.succeeded)
        assertEquals(128, result.exitCode)
        assertContentEquals("out".toByteArray(), result.stdout)
        assertEquals("fatal: nope\n", result.stderrText())
        assertFalse("nope" in result.toString())
    }

    @Test
    fun `the request carries the command line, the timeout and the limit`() = runTest {
        val exec = ScriptedExec { _, _ -> ExecResult(ByteArray(0), ByteArray(0), 0, null) }
        val command = GitCommands.fetch(dir)
        val result = GitRunner(exec).run(command, maxOutputBytes = 1234)
        assertTrue(result.succeeded)
        assertEquals(command.commandLine, exec.requests.single().command)
        assertEquals(command.timeout, exec.requests.single().timeout)
        assertEquals(1234L, exec.limits.single())
        GitRunner(exec).run(command)
        assertEquals(RemoteExec.DEFAULT_MAX_OUTPUT_BYTES, exec.limits.last())
    }

    @Test
    fun `the commit message stdin is wiped after the run but the command can run again`() = runTest {
        var seen: ByteArray? = null
        val exec = ScriptedExec { request, _ ->
            seen = request.stdin
            assertContentEquals("msg".toByteArray(), request.stdin)
            ExecResult(ByteArray(0), ByteArray(0), 0, null)
        }
        val command = GitCommands.commit(dir, "msg")
        GitRunner(exec).run(command)
        assertTrue(seen!!.all { it == 0.toByte() })
        GitRunner(exec).run(command)
    }

    @Test
    fun `a timeout becomes TimedOut`() = runTest {
        val cause = SshException.Timeout()
        val thrown = assertFailsWith<GitException.TimedOut> {
            GitRunner(ScriptedExec { _, _ -> throw cause }).run(GitCommands.status(dir))
        }
        assertSame(cause, thrown.cause)
    }

    @Test
    fun `too much output becomes OutputTooLarge with the limit`() = runTest {
        val thrown = assertFailsWith<GitException.OutputTooLarge> {
            GitRunner(ScriptedExec { _, limit -> throw SshException.OutputLimitExceeded(limit) }).run(GitCommands.status(dir), 99)
        }
        assertEquals(99L, thrown.limitBytes)
    }

    @Test
    fun `a lost or failed connection becomes ConnectionLost`() = runTest {
        listOf(SshException.Disconnected(), SshException.ConnectionFailed(), SshException.AuthenticationFailed()).forEach { cause ->
            val thrown = assertFailsWith<GitException.ConnectionLost> {
                GitRunner(ScriptedExec { _, _ -> throw cause }).run(GitCommands.status(dir))
            }
            assertSame(cause, thrown.cause)
        }
    }

    @Test
    fun `a killed process is a result without an exit code`() = runTest {
        val result = GitRunner(ScriptedExec { _, _ -> ExecResult(ByteArray(0), ByteArray(0), null, "KILL") }).run(GitCommands.status(dir))
        assertFalse(result.succeeded)
        assertEquals(null, result.exitCode)
        assertEquals("KILL", result.exitSignal)
    }

    @Test
    fun `cancellation is not turned into an error`() = runTest {
        val started = CompletableDeferred<Unit>()
        var caught: Throwable? = null
        val job = launch {
            try {
                GitRunner(ScriptedExec { _, _ -> started.complete(Unit); awaitCancellation() }).run(GitCommands.fetch(dir))
            } catch (e: Throwable) {
                caught = e
                throw e
            }
        }
        started.await()
        job.cancel()
        job.join()
        assertIs<CancellationException>(caught)
    }

    /** Answers the three steps of an untracked diff: status, folder check, diff. */
    private fun untrackedExec(
        status: ExecResult = ok("# branch.oid (initial)\u0000? a/b.txt\u0000"),
        folder: ExecResult = ok("$dir\na/\n"),
        diff: ExecResult = ExecResult("diff --git a/a/b.txt b/a/b.txt\n".toByteArray(), ByteArray(0), 1, null),
    ) = ScriptedExec { request, _ ->
        when {
            "porcelain" in request.command -> status
            "rev-parse" in request.command -> folder
            "--no-index" in request.command -> diff
            else -> error("unexpected command")
        }
    }

    private fun ok(stdout: String) = ExecResult(stdout.toByteArray(), ByteArray(0), 0, null)

    @Test
    fun `an untracked diff checks the path, then reads the diff under the caller's limit`() = runTest {
        val exec = untrackedExec()
        val diff = assertIs<UntrackedDiff.Diff>(GitRunner(exec).diffUntracked(dir, "a/b.txt", maxOutputBytes = 777))
        assertEquals("diff --git a/a/b.txt b/a/b.txt\n", String(diff.output))
        assertEquals(3, exec.requests.size)
        assertTrue("porcelain" in exec.requests[0].command)
        assertTrue("rev-parse" in exec.requests[1].command)
        assertEquals(GitCommands.diffUntracked(dir, "a/b.txt").commandLine, exec.requests[2].command)
        assertEquals(777L, exec.limits[2])
        assertFalse("diff --git" in diff.toString())
    }

    @Test
    fun `an untracked diff with exit 0 is a diff too`() = runTest {
        val exec = untrackedExec(diff = ok(""))
        assertIs<UntrackedDiff.Diff>(GitRunner(exec).diffUntracked(dir, "a/b.txt"))
    }

    @Test
    fun `a path status does not list as untracked is refused before the diff`() = runTest {
        val notListed = listOf(
            "# branch.oid (initial)\u0000",
            "1 .M N... 100644 100644 100644 0 0 a/b.txt\u0000",
            "! a/b.txt\u0000",
            "? a/b.txt/\u0000",
            "? a/b.txtx\u0000",
        )
        notListed.forEach { status ->
            val exec = untrackedExec(status = ok(status))
            assertEquals(UntrackedDiff.Refused, GitRunner(exec).diffUntracked(dir, "a/b.txt"), status)
            assertEquals(1, exec.requests.size)
        }
    }

    @Test
    fun `a folder that resolves elsewhere is refused before the diff`() = runTest {
        val elsewhere = listOf(ok("$dir\nx/\n"), ok("/other\na/\n"), ok("$dir\na/\nmore\n"), ok("$dir\na\n"), ExecResult(ByteArray(0), "fatal: cannot change to".toByteArray(), 128, null))
        elsewhere.forEach { folder ->
            val exec = untrackedExec(folder = folder)
            assertEquals(UntrackedDiff.Refused, GitRunner(exec).diffUntracked(dir, "a/b.txt"))
            assertEquals(2, exec.requests.size)
        }
        val top = untrackedExec(status = ok("? b.txt\u0000"), folder = ok("$dir\n\n"))
        assertIs<UntrackedDiff.Diff>(GitRunner(top).diffUntracked(dir, "b.txt"))
        val wrongTop = untrackedExec(status = ok("? b.txt\u0000"), folder = ok("$dir\nsub/\n"))
        assertEquals(UntrackedDiff.Refused, GitRunner(wrongTop).diffUntracked(dir, "b.txt"))
    }

    @Test
    fun `a diff that printed nothing but an error, or a failed status, is a failure`() = runTest {
        val noDiff = untrackedExec(diff = ExecResult(ByteArray(0), "error: Could not access 'a/b.txt'".toByteArray(), 1, null))
        assertEquals(1, assertIs<UntrackedDiff.Failed>(GitRunner(noDiff).diffUntracked(dir, "a/b.txt")).result.exitCode)
        val crashed = untrackedExec(diff = ExecResult(ByteArray(0), ByteArray(0), 128, null))
        assertIs<UntrackedDiff.Failed>(GitRunner(crashed).diffUntracked(dir, "a/b.txt"))
        val noRepo = untrackedExec(status = ExecResult(ByteArray(0), "fatal: not a git repository".toByteArray(), 128, null))
        assertEquals(128, assertIs<UntrackedDiff.Failed>(GitRunner(noRepo).diffUntracked(dir, "a/b.txt")).result.exitCode)
    }

    @Test
    fun `an untracked diff that prints too much is OutputTooLarge`() = runTest {
        val exec = ScriptedExec { request, limit ->
            when {
                "porcelain" in request.command -> ok("? a/b.txt\u0000")
                "rev-parse" in request.command -> ok("$dir\na/\n")
                else -> throw SshException.OutputLimitExceeded(limit)
            }
        }
        assertEquals(10L, assertFailsWith<GitException.OutputTooLarge> { GitRunner(exec).diffUntracked(dir, "a/b.txt", maxOutputBytes = 10) }.limitBytes)
    }

    @Test
    fun `exception messages are fixed text`() {
        listOf(GitException.TimedOut(null), GitException.OutputTooLarge(5, null), GitException.ConnectionLost(null))
            .forEach { assertTrue(it.message!!.isNotBlank()) }
    }

    private fun deletedStatus(path: String): ExecResult =
        ok("1 .D N... 100644 100644 000000 ${"a".repeat(40)} ${"a".repeat(40)} $path\u0000")

    private fun modifiedStatus(path: String): ExecResult =
        ok("1 .M N... 100644 100644 100644 ${"a".repeat(40)} ${"a".repeat(40)} $path\u0000")

    private fun missingResult(target: String, leadingStderr: String = ""): ExecResult =
        ExecResult(ByteArray(0), "${leadingStderr}fatal: cannot change to '$target': No such file or directory\n".toByteArray(), 128, null)

    @Test
    fun `a signalled status cannot authorize checkout of a top-level modified file even with exit zero`() = runTest {
        val exec = ScriptedExec { request, _ ->
            assertTrue("'--ignored=matching'" in request.command)
            ExecResult(modifiedStatus("b.txt").stdout, ByteArray(0), 0, "KILL")
        }
        val failed = assertIs<WorktreeDiscard.Failed>(GitRunner(exec).discardWorktree(dir, listOf("b.txt")))
        assertEquals("KILL", failed.result.exitSignal)
        assertEquals(1, exec.requests.size)
    }

    @Test
    fun `a deleted file must still be deleted at a successful unsignalled final status`() = runTest {
        val deleted = deletedStatus("b.txt")
        val signalled = ExecResult(deleted.stdout, ByteArray(0), 0, "KILL")
        for (last in listOf(signalled, modifiedStatus("b.txt"))) {
            var checks = 0
            val exec = ScriptedExec { request, _ ->
                when {
                    "'--ignored=matching'" in request.command -> if (++checks == 1) deleted else last
                    "'version'" in request.command -> missingResult("$dir/b.txt")
                    else -> error("unexpected command: ${request.command}")
                }
            }
            val result = GitRunner(exec).discardWorktree(dir, listOf("b.txt"))
            if (last === signalled) assertIs<WorktreeDiscard.Failed>(result) else assertEquals(WorktreeDiscard.Refused, result)
            assertEquals(2, checks)
        }
    }

    @Test
    fun `discardWorktree allows a deleted path only when directoryProbe fails with ENOENT`() = runTest {
        val cases = listOf(
            Triple(dir, "b.txt", ""),
            Triple("$dir/", "b.txt", ""),
            Triple(dir, "new\nline.txt", ""),
            Triple(dir, "b.txt", "shell profile notice\n"),
        )
        for ((workDir, path, leading) in cases) {
            val target = "${workDir.trimEnd('/')}/$path"
            val exec = ScriptedExec { request, _ ->
                when {
                    "'--ignored=matching'" in request.command -> deletedStatus(path)
                    "'version'" in request.command -> missingResult(target, leading)
                    "'checkout-index'" in request.command -> ok("")
                    else -> error("unexpected command: ${request.command}")
                }
            }
            assertEquals(WorktreeDiscard.Discarded, GitRunner(exec).discardWorktree(workDir, listOf(path)), "$workDir / $path")
            assertEquals(4, exec.requests.size)
        }
    }

    @Test
    fun `discardWorktree fails closed when directoryProbe reports anything other than ENOENT`() = runTest {
        val failures = listOf(
            ok("git version 2.47.0\n"),
            missingResult("$dir/other.txt"),
            ExecResult(ByteArray(0), missingResult("$dir/b.txt").stderr, 1, null),
            ExecResult(ByteArray(0), missingResult("$dir/b.txt").stderr, 128, "KILL"),
            ExecResult(ByteArray(0), "fatal: cannot change to '$dir/b.txt': Permission denied\n".toByteArray(), 128, null),
            ExecResult(ByteArray(0), "fatal: cannot change to '$dir/b.txt': Not a directory\n".toByteArray(), 128, null),
            ExecResult(ByteArray(0), "fatal: cannot change to '$dir/b.txt': Too many levels of symbolic links\n".toByteArray(), 128, null),
            ExecResult(ByteArray(0), ByteArray(0), 128, null),
            ExecResult("git version\n".toByteArray(), "fatal: cannot change to '$dir/b.txt': No such file or directory\n".toByteArray(), 128, null),
            ExecResult(ByteArray(0), "git: not found\n".toByteArray(), 127, null),
            ExecResult(ByteArray(0), ByteArray(0), null, "KILL"),
        )
        for (probeResult in failures) {
            val exec = ScriptedExec { request, _ ->
                when {
                    "'--ignored=matching'" in request.command -> deletedStatus("b.txt")
                    "'version'" in request.command -> probeResult
                    "'checkout-index'" in request.command -> error("checkout-index must not run")
                    else -> error("unexpected command: ${request.command}")
                }
            }
            assertEquals(WorktreeDiscard.Refused, GitRunner(exec).discardWorktree(dir, listOf("b.txt")))
            assertTrue(exec.requests.none { "'checkout-index'" in it.command })
        }

        // A hostile path whose own name embeds "': No such file or directory\n" still fails closed on Permission denied.
        val tricky = "x': No such file or directory\n"
        val exec = ScriptedExec { request, _ ->
            when {
                "'--ignored=matching'" in request.command -> deletedStatus(tricky)
                "'version'" in request.command -> ExecResult(
                    ByteArray(0),
                    "fatal: cannot change to '$dir/$tricky': Permission denied\n".toByteArray(),
                    128,
                    null,
                )
                "'checkout-index'" in request.command -> error("checkout-index must not run")
                else -> error("unexpected command: ${request.command}")
            }
        }
        assertEquals(WorktreeDiscard.Refused, GitRunner(exec).discardWorktree(dir, listOf(tricky)))
        assertTrue(exec.requests.none { "'checkout-index'" in it.command })
    }

    @Test
    fun `discardWorktree allows an ancestor when directoryPrefix matches or fails with ENOENT`() = runTest {
        val existingExec = ScriptedExec { request, _ ->
            when {
                "'--ignored=matching'" in request.command -> modifiedStatus("a/b/c.txt")
                "'--show-prefix'" in request.command ->
                    if ("'$dir/a/b'" in request.command) ok("a/b/\n") else ok("a/\n")
                "'checkout-index'" in request.command -> ok("")
                else -> error("unexpected command: ${request.command}")
            }
        }
        assertEquals(WorktreeDiscard.Discarded, GitRunner(existingExec).discardWorktree(dir, listOf("a/b/c.txt")))
        assertEquals(4, existingExec.requests.size)

        val missingExec = ScriptedExec { request, _ ->
            when {
                "'--ignored=matching'" in request.command -> deletedStatus("a/b/c.txt")
                "'version'" in request.command -> missingResult("$dir/a/b/c.txt")
                "'--show-prefix'" in request.command ->
                    if ("'$dir/a/b'" in request.command) missingResult("$dir/a/b") else missingResult("$dir/a")
                "'checkout-index'" in request.command -> ok("")
                else -> error("unexpected command: ${request.command}")
            }
        }
        assertEquals(WorktreeDiscard.Discarded, GitRunner(missingExec).discardWorktree(dir, listOf("a/b/c.txt")))
        assertEquals(6, missingExec.requests.size)
    }

    @Test
    fun `discardWorktree fails closed when directoryPrefix hits a non-repo symlink, unreadable directory or other failure`() = runTest {
        val failures = listOf(
            ok("other/\n"),
            ok(""),
            ExecResult(ByteArray(0), missingResult("$dir/src").stderr, 1, null),
            ExecResult("src/\n".toByteArray(), ByteArray(0), 0, "KILL"),
            ExecResult(ByteArray(0), "fatal: not a git repository (or any of the parent directories): .git\n".toByteArray(), 128, null),
            ExecResult(
                ByteArray(0),
                "fatal: not a git repository (or any parent up to mount point /)\nStopping at filesystem boundary (GIT_DISCOVERY_ACROSS_FILESYSTEM not set).\n".toByteArray(),
                128,
                null,
            ),
            ExecResult(ByteArray(0), "fatal: cannot change to '$dir/src': Permission denied\n".toByteArray(), 128, null),
            ExecResult(ByteArray(0), "fatal: cannot change to '$dir/src': Not a directory\n".toByteArray(), 128, null),
            ExecResult(ByteArray(0), "fatal: detected dubious ownership in repository at '$dir/src'\n".toByteArray(), 128, null),
            ExecResult(ByteArray(0), ByteArray(0), 128, null),
            ExecResult("src/\n".toByteArray(), "fatal: cannot change to '$dir/src': No such file or directory\n".toByteArray(), 128, null),
            ExecResult(ByteArray(0), "git: not found\n".toByteArray(), 127, null),
            ExecResult(ByteArray(0), ByteArray(0), null, "KILL"),
        )
        suspend fun assertRefused(status: ExecResult, prefixResult: ExecResult) {
            val exec = ScriptedExec { request, _ ->
                when {
                    "'--ignored=matching'" in request.command -> status
                    "'version'" in request.command -> missingResult("$dir/src/a.txt")
                    "'--show-prefix'" in request.command -> prefixResult
                    "'checkout-index'" in request.command -> error("checkout-index must not run")
                    else -> error("unexpected command: ${request.command}")
                }
            }
            assertEquals(WorktreeDiscard.Refused, GitRunner(exec).discardWorktree(dir, listOf("src/a.txt")))
            assertTrue(exec.requests.any { "'--show-prefix'" in it.command })
            assertTrue(exec.requests.none { "'checkout-index'" in it.command })
        }
        val modified = modifiedStatus("src/a.txt")
        val deleted = deletedStatus("src/a.txt")
        for (failure in failures) {
            assertRefused(modified, failure)
            assertRefused(deleted, failure)
        }
        // Only a deleted file may have a genuinely missing parent.
        assertRefused(modified, missingResult("$dir/src"))
    }

    @Test
    fun `a deleted file does not excuse a missing ancestor shared with a modified file`() = runTest {
        val exec = ScriptedExec { request, _ ->
            when {
                "'--ignored=matching'" in request.command -> ExecResult(
                    deletedStatus("src/a.txt").stdout + modifiedStatus("src/b.txt").stdout, ByteArray(0), 0, null,
                )
                "'version'" in request.command -> missingResult("$dir/src/a.txt")
                "'--show-prefix'" in request.command -> missingResult("$dir/src")
                else -> error("unexpected command: ${request.command}")
            }
        }
        assertEquals(WorktreeDiscard.Refused, GitRunner(exec).discardWorktree(dir, listOf("src/a.txt", "src/b.txt")))
    }
}
