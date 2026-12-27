package io.github.thewisekd.phopencode.core.remote.start

import io.github.thewisekd.phopencode.core.remote.state.ServerState
import io.github.thewisekd.phopencode.core.ssh.api.ExecRequest
import io.github.thewisekd.phopencode.core.ssh.api.HostKeyDecision
import io.github.thewisekd.phopencode.core.ssh.api.HostKeyVerifier
import io.github.thewisekd.phopencode.core.ssh.api.SshSession
import io.github.thewisekd.phopencode.core.ssh.connect.SshjConnector
import io.github.thewisekd.phopencode.core.ssh.quote.ShellQuote
import io.github.thewisekd.phopencode.core.storage_api.SecretValue
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteRecursively
import kotlin.io.path.exists
import kotlin.io.path.readBytes
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking

/**
 * The real [SshjConnector] against an embedded MINA server, with a fake `opencode` script in a
 * temporary HOME that prints a realistic ready line and records its arguments and environment.
 * Every process the fake starts is killed after each test.
 */
class ServerStartIntegrationTest {
    private lateinit var server: StartTestServer
    private lateinit var session: SshSession
    private val secret = ServerPassword.generate().use { it.revealText() }
    private val home: Path get() = server.home
    private val record: Path get() = home.resolve("record")
    private val stateDir: Path get() = home.resolve(".local/state/phopencode")

    @BeforeTest
    fun setUp() = runBlocking {
        server = StartTestServer()
        session = SshjConnector().connect(server.target, server.credential(), ACCEPT)
    }

    @OptIn(ExperimentalPathApi::class)
    @AfterTest
    fun tearDown() {
        runCatching { session.close() }
        runCatching { server.close() }
        recordedPids().forEach { StartTestServer.kill(it) }
        Procs.mentioning(home.toString()).forEach { StartTestServer.kill(it) }
        val deadline = TimeSource.Monotonic.markNow()
        while (Procs.mentioning(home.toString()).isNotEmpty() && deadline.elapsedNow() < 5.seconds) Thread.sleep(20)
        val left = Procs.mentioning(home.toString())
        runCatching { home.deleteRecursively() }
        assertEquals(emptyList(), left, "Processes left running")
    }

    private fun givenFake(mode: String, at: Path = server.bin) {
        at.createDirectories()
        val script = at.resolve("opencode")
        script.writeText(FAKE_OPENCODE)
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"))
        home.resolve("mode").writeText(mode)
    }

    private fun recordedPid(): Long? =
        runCatching { record.resolve("pid").readText().trim().toLong() }.getOrNull()

    /** Every PID any fake server recorded, also per port. */
    private fun recordedPids(): List<Long> = runCatching {
        Files.list(record).use { files ->
            files.toList().filter { it.fileName.toString().startsWith("pid") }
                .mapNotNull { it.readText().trim().toLongOrNull() }
        }
    }.getOrDefault(emptyList())

    private fun stateNames(): List<String> =
        Files.list(stateDir).use { s -> s.map { it.fileName.toString() }.sorted().toList() }

    private fun freePort(): Int = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }

    private fun start(options: ServerStartOptions): Result<StartedServer> = runBlocking {
        runCatching { SecretValue.ofText(secret).use { ServerStarter(session.exec).start(it, options) } }
    }

    private fun mode(path: Path): String = PosixFilePermissions.toString(Files.getPosixFilePermissions(path))

    @Test
    fun `starts a detached loopback server and records its state`() {
        givenFake("ok")
        val port = freePort()

        val started = start(ServerStartOptions(port = port, timeout = 20.seconds)).getOrThrow()

        assertEquals("http://127.0.0.1:$port", started.url)
        assertEquals(port, started.port)
        assertEquals(recordedPid(), started.pid)
        assertEquals(listOf("serve", "--hostname", "127.0.0.1", "--port", "$port"), record.resolve("argv").readLines())

        val stateFile = stateDir.resolve("server.state")
        assertEquals("rwx------", mode(stateDir))
        assertEquals("rw-------", mode(stateFile))
        val log = stateDir.resolve("server-${started.pid}.log")
        assertEquals("rw-------", mode(log))
        val logDescriptors = Files.list(Path.of("/proc/${started.pid}/fd")).use { descriptors ->
            descriptors.filter { Files.isSameFile(it, log) }.map { it.fileName.toString() }.sorted().toList()
        }
        assertEquals(listOf("1", "2"), logDescriptors, "The supervisor's log descriptor leaked to the server")
        assertEquals(ServerState(port, started.pid), ServerState.parse(stateFile.readBytes()))
        assertEquals(listOf("server-${started.pid}.log", "server.state"), stateNames())
    }

    @Test
    fun `the password reaches the server through stdin only`() {
        givenFake("ok")
        val needle = secret.encodeToByteArray()
        val seenInCmdline = AtomicInteger()
        val scanned = AtomicInteger()
        val running = AtomicBoolean(true)
        val sampler = thread(name = "cmdline-sampler") {
            while (running.get()) {
                for (pid in Procs.all()) {
                    val cmdline = Procs.cmdline(pid) ?: continue
                    if (Procs.contains(cmdline, needle)) seenInCmdline.incrementAndGet()
                }
                scanned.incrementAndGet()
            }
        }
        val started = try {
            start(ServerStartOptions(port = freePort(), timeout = 20.seconds)).getOrThrow()
        } finally {
            running.set(false)
            sampler.join()
        }

        assertTrue(scanned.get() > 0)
        assertEquals(0, seenInCmdline.get(), "The password appeared in a process command line")
        assertFalse(Procs.contains(Procs.cmdline(started.pid)!!, needle))
        val environment = record.resolve("env").readLines()
        assertTrue("OPENCODE_SERVER_PASSWORD=$secret" in environment)
        assertTrue("OPENCODE_PASSWORD=$secret" in environment)
        assertFalse(Procs.contains(stateDir.resolve("server-${started.pid}.log").readBytes(), needle))
        assertFalse(Procs.contains(stateDir.resolve("server.state").readBytes(), needle))
    }

    @Test
    fun `the server outlives the SSH session`() {
        givenFake("ok")
        val started = start(ServerStartOptions(port = freePort(), timeout = 20.seconds)).getOrThrow()

        session.close()
        server.close()
        Thread.sleep(500)

        assertTrue(Procs.alive(started.pid), "The server died with the session")
        assertEquals(listOf("/bin/sh", home.resolve("bin/opencode").toString()), Procs.argv(started.pid)!!.take(2))
    }

    @Test
    fun `finds opencode under the home folder when it is not on PATH`() {
        givenFake("ok", at = home.resolve(".opencode/bin"))
        val started = start(ServerStartOptions(port = freePort(), timeout = 20.seconds)).getOrThrow()
        assertTrue(Procs.alive(started.pid))
    }

    @Test
    fun `missing binary`() {
        val failure = start(ServerStartOptions(timeout = 5.seconds)).exceptionOrNull()
        assertIs<ServerStartException.BinaryMissing>(failure)
        assertFalse(stateDir.resolve("server.state").exists())
    }

    @Test
    fun `port in use`() {
        givenFake("inuse")
        assertIs<ServerStartException.PortInUse>(start(ServerStartOptions(port = freePort(), timeout = 10.seconds)).exceptionOrNull())
        assertFalse(stateDir.resolve("server.state").exists())
    }

    @Test
    fun `a server that exits without the ready line`() {
        givenFake("exit")
        assertIs<ServerStartException.Exited>(start(ServerStartOptions(timeout = 10.seconds)).exceptionOrNull())
    }

    private fun earlyExit(mode: String): Long {
        givenFake(mode)
        home.resolve("orphan").writeText(ORPHAN)
        val failure = start(ServerStartOptions(timeout = 10.seconds)).exceptionOrNull()
        if (mode.startsWith("inuse")) assertIs<ServerStartException.PortInUse>(failure) else assertIs<ServerStartException.Exited>(failure)
        assertFalse(stateDir.resolve("server.state").exists())
        return record.resolve("pid-child.$mode").readText().trim().toLong()
    }

    @Test
    fun `an early launcher exit waits for child shutdown before reporting failure`() {
        for (mode in listOf("exit", "inuse", "exit-ready")) {
            val child = earlyExit(mode)
            assertTrue(record.resolve("stopped.$mode").exists(), "TERM handler had not finished for $mode")
            assertFalse(Procs.alive(child), "Child still running for $mode")
        }
    }

    @Test
    fun `procfs detects an unreaped launcher and permits verified cleanup without ps pid queries`() {
        stubPidQuery("exit 1")
        checkUnreapedLauncher(StartScript.startCommand(ServerStartOptions(timeout = 3.seconds)))
    }

    @Test
    fun `ps detects an unreaped launcher when its status file is unavailable`() {
        hideThreadFlag()
        checkUnreapedLauncher(startWithoutStatus())
    }

    @Test
    fun `a ps without thread counts can still identify an unreaped launcher`() {
        hideThreadCounts()
        checkUnreapedLauncher(startWithoutStatus())
    }

    private fun hideThreadCounts() = stubPidQuery("""case "$*" in *nlwp*) exit 1 ;; esac""")

    private fun hideThreadFlag() = stubPidQuery("""/usr/bin/ps "$@" | tr -d l; exit""")

    /** Keep ps -A available for group verification. */
    private fun stubPidQuery(script: String) {
        val ps = server.bin.resolve("ps")
        ps.writeText(
            $$$"""
            #!/bin/sh
            if [ "$1" = -p ]; then
              $$$script
            fi
            exec /usr/bin/ps "$@"
            """.trimIndent(),
        )
        Files.setPosixFilePermissions(ps, PosixFilePermissions.fromString("rwx------"))
    }

    private fun startWithoutStatus(): String {
        val command = StartScript.startCommand(ServerStartOptions(timeout = 3.seconds))
        val status = "/proc/\$pid/status"
        check(status in command)
        return command.replace(status, "/dev/null")
    }

    private fun checkUnreapedLauncher(command: String) {
        givenFake("exit-ready")
        home.resolve("orphan").writeText(ORPHAN)
        // Adopt the detached launcher and wait only for the supervisor, leaving the launcher a zombie.
        val subreaper = """
            import ctypes, subprocess, sys
            PR_SET_CHILD_SUBREAPER = 36
            if ctypes.CDLL(None).prctl(PR_SET_CHILD_SUBREAPER, 1, 0, 0, 0) != 0:
                sys.exit(1)
            sys.exit(subprocess.call(sys.argv[1:]))
        """.trimIndent()
        val prefix = ShellQuote.join(listOf("python3", "-c", subreaper))
        val output = runStartScript("$prefix $command")
        assertEquals("phopencode-start-pid=${recordedPid()!!}\nphopencode-start=exited\n", output)
        assertTrue(record.resolve("stopped.exit-ready").exists())
        assertFalse(Procs.alive(record.resolve("pid-child.exit-ready").readText().trim().toLong()))
    }

    @Test
    fun `procfs recognizes a serving worker without ps pid queries`() {
        stubPidQuery("exit 1")
        checkServingWorker(StartScript.startCommand(ServerStartOptions(timeout = 3.seconds)))
    }

    @Test
    fun `ps thread count identifies a serving worker without the multithreaded flag`() {
        hideThreadFlag()
        checkServingWorker(startWithoutStatus())
    }

    @Test
    fun `a ps without thread counts can still flag a multithreaded launcher`() {
        hideThreadCounts()
        checkServingWorker(startWithoutStatus())
    }

    @Test
    fun `the stat retry discards partial output from a failed thread count query`() {
        stubPidQuery("""case "$*" in *nlwp*) /usr/bin/ps -p "$2" -o stat=; exit 1 ;; esac""")
        checkServingWorker(startWithoutStatus())
    }

    private fun checkServingWorker(command: String) {
        givenFake("worker")
        home.resolve("worker").writeText(
            """
            import ctypes, os, socket, threading, time
            from pathlib import Path

            def serve():
                while not any(line.startswith('State:') and line.split()[1] == 'Z'
                              for line in Path('/proc/self/status').read_text().splitlines()):
                    time.sleep(0.01)
                with socket.socket() as listener:
                    listener.bind(('127.0.0.1', 0))
                    listener.listen()
                    print('server listening on http://127.0.0.1:', listener.getsockname()[1], sep='', flush=True)
                    with listener.accept()[0] as client:
                        client.sendall(b'!')
                os._exit(0)

            threading.Thread(target=serve).start()
            ctypes.CDLL(None).pthread_exit(None)
            """.trimIndent(),
        )
        val output = runStartScript(command)
        val prefix = "phopencode-start-pid=${recordedPid()!!}\nphopencode-start-ready=server listening on http://127.0.0.1:"
        assertTrue(output.startsWith(prefix), output)
        Socket("127.0.0.1", output.removePrefix(prefix).trim().toInt()).use {
            it.soTimeout = 3000
            assertEquals('!'.code, it.getInputStream().read())
        }
    }

    @Test
    fun `either output alone identifies a verified orphan after a log sweep`() {
        for (mode in listOf("inuse-swept-stdout", "inuse-swept-stderr")) {
            val child = earlyExit(mode)
            assertFalse(stateDir.resolve("server-${recordedPid()!!}.log").exists())
            assertTrue(record.resolve("stopped.$mode").exists(), mode)
            assertFalse(Procs.alive(child), mode)
        }
    }

    @Test
    fun `replacing the launch log cannot hide the port conflict or strand a verified child`() {
        val child = earlyExit("inuse-replaced")
        assertEquals("replacement\n", stateDir.resolve("server-${recordedPid()!!}.log").readText())
        assertTrue(record.resolve("stopped.inuse-replaced").exists())
        assertFalse(Procs.alive(child))
    }

    @Test
    fun `a replacement log cannot turn a configuration failure into a port conflict`() {
        val child = earlyExit("exit-replaced")
        assertEquals("EADDRINUSE\n", stateDir.resolve("server-${recordedPid()!!}.log").readText())
        assertFalse(Procs.alive(child))
    }

    @Test
    fun `without procfs the log path still reports a port conflict but cannot verify a group`() {
        givenFake("inuse")
        home.resolve("orphan").writeText(ORPHAN)
        val command = StartScript.startCommand(ServerStartOptions(timeout = 3.seconds)).replace("/proc/", "/dev/null/")
        val output = runStartScript(command)
        assertEquals("phopencode-start-pid=${recordedPid()!!}\nphopencode-start=port-in-use\n", output)
        assertUnsignalled(record.resolve("pid-child.inuse").readText().trim().toLong())
        assertFalse(record.resolve("stopped.inuse").exists())
    }

    private fun assertUnsignalled(child: Long) {
        record.resolve("ping").writeText("")
        val start = TimeSource.Monotonic.markNow()
        while (!record.resolve("pong").exists()) {
            assertFalse(record.resolve("signalled").exists(), "Child received TERM")
            assertTrue(start.elapsedNow() < 5.seconds, "Child did not respond")
            Thread.sleep(20)
        }
        assertTrue(Procs.alive(child))
        assertFalse(record.resolve("signalled").exists())
    }

    @Test
    fun `an orphan with both outputs redirected to another regular file is not signalled`() {
        val child = earlyExit("exit-redirected")
        try {
            assertTrue(Files.isRegularFile(record.resolve("other.log")))
            assertUnsignalled(child)
        } finally {
            StartTestServer.kill(child)
            awaitGone(child)
        }
    }

    @Test
    fun `a verified orphan ignoring TERM is killed before failure is reported`() {
        assertFalse(Procs.alive(earlyExit("exit-resistant")))
    }

    @Test
    fun `a silent server times out and is stopped`() {
        givenFake("silent")
        val failure = start(ServerStartOptions(port = freePort(), timeout = 2.seconds)).exceptionOrNull()
        assertIs<ServerStartException.Timeout>(failure)
        val pid = recordedPid()!!
        awaitGone(pid)
        assertFalse(stateDir.resolve("server.state").exists())
    }

    @Test
    fun `a server listening beyond loopback is refused and stopped`() {
        givenFake("wide")
        val failure = start(ServerStartOptions(port = freePort(), timeout = 10.seconds)).exceptionOrNull()
        assertIs<ServerStartException.UnexpectedOutput>(failure)
        awaitGone(recordedPid()!!)
        assertFalse(stateDir.resolve("server.state").exists())
    }

    @Test
    fun `a default port comes from the ready line`() {
        givenFake("ok")
        val started = start(ServerStartOptions(timeout = 20.seconds)).getOrThrow()
        assertEquals(4096, started.port)
        assertEquals(listOf("serve", "--hostname", "127.0.0.1"), record.resolve("argv").readLines())
    }

    @Test
    fun `the script recognizes ANSI inside and after the readiness phrase`() {
        givenFake("color")
        val started = start(ServerStartOptions(timeout = 3.seconds)).getOrThrow()
        assertEquals(4096, started.port)
    }

    @Test
    fun `a complete decorated line one byte too long cannot report a prefix of the port`() {
        givenFake("decorated")
        val failure = start(ServerStartOptions(timeout = 3.seconds)).exceptionOrNull()
        assertIs<ServerStartException.UnexpectedOutput>(failure)
        awaitGone(recordedPid()!!)
        assertFalse(stateDir.resolve("server.state").exists())
    }

    @Test
    fun `the remote script replaces a 513 byte ready line before transmission`() {
        givenFake("decorated")
        val command = StartScript.startCommand(ServerStartOptions(timeout = 3.seconds))
        val output = runStartScript(command)
        assertEquals("phopencode-start-pid=${recordedPid()!!}\nphopencode-start-ready=overflow\n", output)
    }

    private fun runStartScript(command: String): String {
        val input = "$secret\n".encodeToByteArray()
        val result = try {
            runBlocking { session.exec.run(ExecRequest(command, input, 10.seconds), maxOutputBytes = 256) }
        } finally {
            input.fill(0)
        }
        assertTrue(result.succeeded)
        return result.stdout.decodeToString()
    }

    @Test
    fun `a state file left behind is replaced`() {
        stateDir.createDirectories()
        stateDir.resolve("server.state").writeText("stale")
        givenFake("ok")
        val started = start(ServerStartOptions(port = freePort(), timeout = 20.seconds)).getOrThrow()
        assertContentEquals(ServerState(started.port, started.pid).encode(), stateDir.resolve("server.state").readBytes())
        assertEquals("rw-------", mode(stateDir.resolve("server.state")))
        assertEquals("rwx------", mode(stateDir))
    }

    @Test
    fun `concurrent starts each report their own server`() {
        givenFake("ok")
        val slow = freePort()
        val fast = freePort()
        // The first server prints its ready line after the second one has printed its own.
        home.resolve("delay.$slow").writeText("2")
        val other = runBlocking { SshjConnector().connect(server.target, server.credential(), ACCEPT) }
        try {
            val (first, second) = runBlocking {
                val a = async(Dispatchers.IO) {
                    SecretValue.ofText(secret).use { ServerStarter(session.exec).start(it, ServerStartOptions(port = slow, timeout = 20.seconds)) }
                }
                delay(300)
                val b = async(Dispatchers.IO) {
                    SecretValue.ofText(secret).use { ServerStarter(other.exec).start(it, ServerStartOptions(port = fast, timeout = 20.seconds)) }
                }
                a.await() to b.await()
            }
            assertEquals(StartedServer("http://127.0.0.1:$slow", slow, record.resolve("pid.$slow").readText().trim().toLong()), first)
            assertEquals(StartedServer("http://127.0.0.1:$fast", fast, record.resolve("pid.$fast").readText().trim().toLong()), second)
            assertTrue(Procs.alive(first.pid) && Procs.alive(second.pid))
            assertEquals(
                listOf("server-${first.pid}.log", "server-${second.pid}.log", "server.state").sorted(),
                stateNames(),
            )
        } finally {
            other.close()
        }
    }

    @Test
    fun `logs of servers that are gone are cleaned up`() {
        stateDir.createDirectories()
        // Above Linux's largest pid_max, so no process can have this ID.
        stateDir.resolve("server-999999999.log").writeText("old")
        stateDir.resolve("start-999999999.log").writeText("old")
        givenFake("ok")
        val started = start(ServerStartOptions(port = freePort(), timeout = 20.seconds)).getOrThrow()
        assertEquals(listOf("server-${started.pid}.log", "server.state"), stateNames())
    }

    @Test
    fun `a directory at the state path is refused and the server stopped`() {
        val target = stateDir.resolve("server.state").createDirectories()
        givenFake("ok")
        val failure = start(ServerStartOptions(port = freePort(), timeout = 20.seconds)).exceptionOrNull()
        assertIs<ServerStartException.StateNotWritten>(failure)
        awaitGone(recordedPid()!!)
        assertTrue(Files.isDirectory(target))
        assertEquals(emptyList(), Files.list(target).use { it.toList() })
        assertFalse(stateNames().any { it.startsWith(".") }, "Temporary file left behind")
    }

    @Test
    fun `a symlink at the state path is refused and the server stopped`() {
        stateDir.createDirectories()
        val elsewhere = home.resolve("elsewhere")
        elsewhere.writeText("untouched")
        Files.createSymbolicLink(stateDir.resolve("server.state"), elsewhere)
        givenFake("ok")
        val failure = start(ServerStartOptions(port = freePort(), timeout = 20.seconds)).exceptionOrNull()
        assertIs<ServerStartException.StateNotWritten>(failure)
        awaitGone(recordedPid()!!)
        assertEquals("untouched", elsewhere.readText())
        assertTrue(Files.isSymbolicLink(stateDir.resolve("server.state")))
        assertFalse(stateNames().any { it.startsWith(".") }, "Temporary file left behind")
    }

    @Test
    fun `a server printing a huge ready line is refused and stopped`() {
        givenFake("huge")
        val failure = start(ServerStartOptions(port = freePort(), timeout = 20.seconds)).exceptionOrNull()
        assertIs<ServerStartException.UnexpectedOutput>(failure)
        awaitGone(recordedPid()!!)
        assertFalse(stateDir.resolve("server.state").exists())
    }

    @Test
    fun `a server that ignores TERM is killed when it is refused`() {
        givenFake("wide")
        home.resolve("ignore-term").writeText("")
        val failure = start(ServerStartOptions(port = freePort(), timeout = 10.seconds)).exceptionOrNull()
        assertIs<ServerStartException.UnexpectedOutput>(failure)
        awaitGone(recordedPid()!!)
    }

    @Test
    fun `a server that ignores TERM is killed when it times out`() {
        givenFake("silent")
        home.resolve("ignore-term").writeText("")
        val failure = start(ServerStartOptions(port = freePort(), timeout = 2.seconds)).exceptionOrNull()
        assertIs<ServerStartException.Timeout>(failure)
        awaitGone(recordedPid()!!)
    }

    @Test
    fun `without setsid a refused server and its child are both stopped`() {
        server.hideSetsid()
        givenFake("wide")
        home.resolve("child").writeText("")
        val port = freePort()
        val failure = start(ServerStartOptions(port = port, timeout = 10.seconds)).exceptionOrNull()
        assertIs<ServerStartException.UnexpectedOutput>(failure)
        awaitGone(recordedPid()!!)
        awaitGone(record.resolve("pid-child.$port").readText().trim().toLong())
    }

    @Test
    fun `without setsid a timed-out server and its child are both stopped`() {
        server.hideSetsid()
        givenFake("silent")
        home.resolve("child").writeText("")
        val port = freePort()
        val failure = start(ServerStartOptions(port = port, timeout = 2.seconds)).exceptionOrNull()
        assertIs<ServerStartException.Timeout>(failure)
        awaitGone(recordedPid()!!)
        awaitGone(record.resolve("pid-child.$port").readText().trim().toLong())
    }

    @Test
    fun `without setsid a started server still outlives the session`() {
        server.hideSetsid()
        givenFake("ok")
        val started = start(ServerStartOptions(port = freePort(), timeout = 20.seconds)).getOrThrow()
        session.close()
        Thread.sleep(500)
        assertTrue(Procs.alive(started.pid), "The server died with the session")
    }

    @Test
    fun `a server that prints its ready line late still starts, every time`() {
        givenFake("ok")
        repeat(4) { round ->
            val port = freePort()
            home.resolve("delay.$port").writeText("0.3")
            val started = start(ServerStartOptions(port = port, timeout = 20.seconds)).getOrElse {
                throw AssertionError("Round $round failed", it)
            }
            assertEquals("http://127.0.0.1:$port", started.url)
            assertTrue(stateDir.resolve("server-${started.pid}.log").readText().contains("listening on"))
            assertFalse(stateNames().any { it.startsWith("start-") }, "A start log was left behind")
            StartTestServer.kill(started.pid)
            awaitGone(started.pid)
        }
    }

    @Test
    fun `finds opencode through a relative PATH entry`() {
        val relative = home.resolve("relbin")
        givenFake("ok", at = relative)
        server.usePath("relbin:/usr/local/bin:/usr/bin:/bin")
        val started = start(ServerStartOptions(port = freePort(), timeout = 20.seconds)).getOrThrow()
        assertEquals(relative.resolve("opencode").toString(), Procs.argv(started.pid)!![1])
    }

    @Test
    fun `finds opencode through an empty PATH entry, which means the current folder`() {
        givenFake("ok", at = home)
        server.usePath(":/usr/local/bin:/usr/bin:/bin")
        val started = start(ServerStartOptions(port = freePort(), timeout = 20.seconds)).getOrThrow()
        assertEquals(home.resolve("opencode").toString(), Procs.argv(started.pid)!![1])
    }

    @Test
    fun `a ready line written in two parts gives the whole port`() {
        givenFake("split")
        val started = start(ServerStartOptions(timeout = 20.seconds)).getOrThrow()
        assertEquals(4123, started.port)
        assertEquals("http://127.0.0.1:4123", started.url)
        assertEquals(ServerState(4123, started.pid), ServerState.parse(stateDir.resolve("server.state").readBytes()))
    }

    @Test
    fun `a ready line that never ends times out without a state file`() {
        givenFake("partial")
        val failure = start(ServerStartOptions(timeout = 3.seconds)).exceptionOrNull()
        assertIs<ServerStartException.Timeout>(failure)
        awaitGone(recordedPid()!!)
        assertFalse(stateDir.resolve("server.state").exists())
    }

    private fun awaitGone(pid: Long) {
        val started = TimeSource.Monotonic.markNow()
        while (Procs.alive(pid)) {
            if (started.elapsedNow() > 10.seconds) throw AssertionError("The server was not stopped")
            Thread.sleep(20)
        }
    }

    private companion object {
        val ACCEPT = HostKeyVerifier { _, _ -> HostKeyDecision.Accept }

        /** Publish the PID only once the signal disposition and output descriptors are final. */
        val ORPHAN = $$$"""
            rec=$1 mode=$2
            case $mode in
              inuse-swept-stdout) exec 2>/dev/null ;;
              inuse-swept-stderr) exec >/dev/null ;;
            esac
            case $mode in
              exit-redirected) exec >"$rec/other.log" 2>&1; trap ': > "$rec/signalled"; exit 0' TERM ;;
              exit-resistant) trap '' TERM ;;
              *) trap ': > "$rec/signalled"; sleep 0.3; : > "$rec/stopped.$mode"; exit 0' TERM ;;
            esac
            echo $$ > "$rec/pid-child.$mode"
            while [ ! -f "$rec/ping" ]; do sleep 0.05; done
            : > "$rec/pong"
            while :; do sleep 1; done
        """.trimIndent() + "\n"

        /** Records its PID, arguments and environment, then behaves as `$HOME/mode` says. */
        val FAKE_OPENCODE = """
            #!/bin/sh
            rec="${'$'}HOME/record"
            mkdir -p "${'$'}rec"
            echo ${'$'}${'$'} > "${'$'}rec/pid"
            printf '%s\n' "${'$'}@" > "${'$'}rec/argv"
            env > "${'$'}rec/env"
            mode=${'$'}(cat "${'$'}HOME/mode")
            port=4096
            while [ ${'$'}# -gt 0 ]; do
              case ${'$'}1 in --port) port=${'$'}2; shift ;; esac
              shift
            done
            echo ${'$'}${'$'} > "${'$'}rec/pid.${'$'}port"
            if [ -f "${'$'}HOME/delay.${'$'}port" ]; then sleep "${'$'}(cat "${'$'}HOME/delay.${'$'}port")"; fi
            if [ -f "${'$'}HOME/child" ]; then sleep 300 & echo ${'$'}! > "${'$'}rec/pid-child.${'$'}port"; fi
            if [ -f "${'$'}HOME/orphan" ]; then
              sh "${'$'}HOME/orphan" "${'$'}rec" "${'$'}mode" &
              while [ ! -s "${'$'}rec/pid-child.${'$'}mode" ]; do sleep 0.01; done
            fi
            case ${'$'}mode in
              worker) exec python3 "${'$'}HOME/worker" ;;
              ok) echo "opencode starting"; echo "server listening on http://127.0.0.1:${'$'}port" ;;
              color) printf '\033[32mserver listen\033[1ming on\033[0m http://127.0.0.1:4096\n' ;;
              decorated) printf '\033]%0469d\007server listening on http://127.0.0.1:4096\n' 0 ;;
              wide) echo "server listening on http://0.0.0.0:${'$'}port" ;;
              inuse) echo "error: Failed to start server. Is port ${'$'}port in use? EADDRINUSE" >&2; exit 1 ;;
              exit-ready) printf 'server listen\033[1ming on http://127.0.0.1:4096\n'; exit 3 ;;
              inuse-swept-*|inuse-replaced|exit-replaced)
                if [ "${'$'}mode" = exit-replaced ]; then echo "fatal: no config" >&2; else echo "EADDRINUSE" >&2; fi
                log="${'$'}HOME/.local/state/phopencode/server-${'$'}${'$'}.log"
                while [ ! -f "${'$'}log" ]; do sleep 0.01; done
                rm -f "${'$'}log"
                if [ "${'$'}mode" = inuse-replaced ]; then echo replacement > "${'$'}log"; fi
                if [ "${'$'}mode" = exit-replaced ]; then echo EADDRINUSE > "${'$'}log"; fi
                exit 3 ;;
              exit|exit-*) echo "fatal: no config" >&2; exit 3 ;;
              split) printf 'server listening on http://127.0.0.1:41'; sleep 1; printf '23\n' ;;
              partial) printf 'server listening on http://127.0.0.1:41' ;;
              huge) printf 'server listening on http://127.0.0.1:%s' "${'$'}port"; head -c 1048576 /dev/zero | tr '\000' x; echo ;;
              silent) ;;
            esac
            if [ -f "${'$'}HOME/ignore-term" ]; then trap '' TERM; else trap 'exit 0' TERM; fi
            while :; do sleep 1; done
        """.trimIndent() + "\n"
    }
}
