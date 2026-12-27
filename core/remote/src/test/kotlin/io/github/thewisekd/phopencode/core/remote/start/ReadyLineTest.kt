package io.github.thewisekd.phopencode.core.remote.start

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ReadyLineTest {
    @Test
    fun `takes the port from the V2 and V1 ready lines`() {
        assertEquals(4096, StartScript.readyPort("server listening on http://127.0.0.1:4096", null))
        assertEquals(4096, StartScript.readyPort("opencode server listening on http://127.0.0.1:4096", null))
        assertEquals(4096, StartScript.readyPort("server listening on http://127.0.0.1:4096/", null))
        assertEquals(4096, StartScript.readyPort("server listening on http://127.0.0.1:4096\r", null))
        assertEquals(5000, StartScript.readyPort("server listening on http://127.0.0.1:5000", 5000))
    }

    @Test
    fun `strips ANSI escapes before parsing the ready line`() {
        assertEquals(
            4096,
            StartScript.readyPort("\u001B[32mserver listening on http://127.0.0.1:4096\u001B[0m", null),
        )
        assertEquals(
            4096,
            StartScript.readyPort("\u001B[1;36mopencode\u001B[0m server listening on \u001B[4mhttp://127.0.0.1:4096/\u001B[24m\r", 4096),
        )
        assertEquals(
            5000,
            StartScript.readyPort("\u009B32mserver listening on http://127.0.0.1:5000\u009B0m", 5000),
        )
        assertEquals(
            4096,
            StartScript.readyPort(
                "server listening on \u001B]8;;http://127.0.0.1:4096\u0007http://127.0.0.1:4096\u001B]8;;\u0007",
                null,
            ),
        )
        assertEquals(
            4096,
            StartScript.readyPort(
                "server listening on \u001B]8;;http://127.0.0.1:4096\u001B\\http://127.0.0.1:4096\u001B]8;;\u001B\\",
                null,
            ),
        )
        // ANSI around a non-loopback address or unterminated escape is still rejected.
        assertNull(StartScript.readyPort("\u001B[32mserver listening on http://0.0.0.0:4096\u001B[0m", null))
        assertNull(StartScript.readyPort("\u001B[32mserver listening on http://127.0.0.1:4096\u001B[0m", 5000))
        assertNull(StartScript.readyPort("server listening on http://127.0.0.1:4096\u001B[32", null))
    }

    @Test
    fun `refuses anything but loopback http on the requested port`() {
        val bad = listOf(
            "server listening on http://0.0.0.0:4096",
            "server listening on http://localhost:4096",
            "server listening on http://[::1]:4096",
            "server listening on http://192.0.2.1:4096",
            "server listening on https://127.0.0.1:4096",
            "server listening on http://127.0.0.1",
            "server listening on http://127.0.0.1:0",
            "server listening on http://127.0.0.1:65536",
            "server listening on http://127.0.0.1:04096",
            "server listening on http://127.0.0.1:4096/path",
            "server listening on http://127.0.0.1:4096 and http://0.0.0.0:4096",
            "server listening on http://user@127.0.0.1:4096",
            "server listening on http://127.0.0.1.evil:4096",
            "server listening on",
            "listening",
            "",
        )
        bad.forEach { assertNull(StartScript.readyPort(it, null), it) }
        assertNull(StartScript.readyPort("server listening on http://127.0.0.1:4096", 5000))
    }
}
