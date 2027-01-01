package io.github.thewisekd.phopencode.core.navigation

import java.io.Serializable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChatHandoffTest {
    private fun image() = PendingImage(byteArrayOf(42, 43), "image/png", "private.png")

    @Test
    fun `the snippet limit is in UTF-8 bytes, not Kotlin characters`() {
        val full = "🌍".repeat(2048)
        assertEquals(full, ChatHandoffPayload(text = full).text)
        assertFailsWith<IllegalArgumentException> { ChatHandoffPayload(text = full + "!") }
        assertFailsWith<IllegalArgumentException> { ChatHandoffPayload(text = "\uD800") }
        assertFailsWith<IllegalArgumentException> { ChatHandoffPayload() }
        assertFailsWith<IllegalArgumentException> { ChatHandoffPayload(text = "  ") }
    }

    @Test
    fun `only project files are attached, never absolute paths, traversal or URIs`() {
        val path = "src/İş 1/.env"
        assertEquals(path, ChatHandoffPayload(filePath = path).filePath)
        assertEquals(path, projectRelativePath("/root/", "/root/$path"))
        assertEquals(path, projectRelativePath("/", "/$path"))
        assertEquals(path, projectRelativePath("/root", path))
        assertNull(projectRelativePath("/root", "/root2/$path"))
        assertNull(projectRelativePath("/root", "/root/../$path"))
        for (bad in listOf("", " ", "/a", "a/../b", "../a", "a/.", "a//b", "a/", "..\\a", "C:/a",
            "file:a", "data:text/plain,test", "a\u0000b", "a\nb", "\uDC00", "a".repeat(4097))) {
            assertFailsWith<IllegalArgumentException> { ChatHandoffPayload(filePath = bad) }
        }
    }

    @Test
    fun `images accept only bounded nonempty bytes, supported MIME and a plain name`() {
        val max = 4 * 1024 * 1024
        PendingImage(ByteArray(max), "image/jpeg", "photo.jpg").close()
        PendingImage(byteArrayOf(1), "image/webp", "image.webp").close()
        for (size in listOf(0, max + 1)) {
            assertFailsWith<IllegalArgumentException> { PendingImage(ByteArray(size), "image/png", "a.png") }
        }
        for (mime in listOf("image/gif", "image/svg+xml", "image/png;test", "text/plain")) {
            assertFailsWith<IllegalArgumentException> { PendingImage(byteArrayOf(1), mime, "a.png") }
        }
        for (name in listOf("", "..", "a/b", "a\\b", "a\r\nb", "a\u0000b")) {
            assertFailsWith<IllegalArgumentException> { PendingImage(byteArrayOf(1), "image/png", name) }
        }
    }

    @Test
    fun `no payload data in diagnostics, routes or Java serialization`() {
        val image = image()
        val payload = ChatHandoffPayload("private message", "private/path", image)
        for (value in listOf<Any>(image, payload, ChatHandoffStore())) {
            assertFalse(value is Serializable)
            assertFalse(value is Route)
            assertFalse(value.toString().contains("private"))
            assertFalse(value.toString().contains("42, 43"))
        }
        val error = assertFailsWith<IllegalArgumentException> { ChatHandoffPayload(filePath = "../private") }
        assertFalse(error.toString().contains("private"))
    }

    @Test
    fun `offer moves an isolated image and consume passes ownership to the composer`() {
        val store = ChatHandoffStore()
        val source = byteArrayOf(1, 2, 3)
        val image = PendingImage(source, "image/jpeg", "pic.jpg")
        source.fill(0)
        image.bytes.fill(0)
        val payload = ChatHandoffPayload("description", "pic.jpg", image)
        assertTrue(store.offer("one", payload))
        assertTrue(image.bytes.isEmpty())
        assertFalse(store.offer("two", payload))
        image.close()
        assertNull(store.consume("two"))
        val received = assertNotNull(store.consume("one"))
        assertEquals("description", received.text)
        assertEquals("pic.jpg", received.filePath)
        assertNull(store.consume("one"))
        store.clear()
        val owned = assertNotNull(received.image)
        assertEquals("pic.jpg", owned.fileName)
        assertEquals("image/jpeg", owned.mimeType)
        assertContentEquals(byteArrayOf(1, 2, 3), owned.bytes)
        owned.close()
        owned.close()
        assertTrue(owned.bytes.isEmpty())
    }

    @Test
    fun `replacement, cancellation and clearing preserve only the intended sessions`() {
        val store = ChatHandoffStore()
        store.offer("a", ChatHandoffPayload(image = image()))
        store.offer("b", ChatHandoffPayload(filePath = "src/main.kt"))
        store.offer("a", ChatHandoffPayload(text = "new"))
        val latest = assertNotNull(store.consume("a"))
        assertEquals("new", latest.text)
        assertNull(latest.image)
        assertNull(store.consume("a"))
        store.offer("a", ChatHandoffPayload(image = image()))
        store.clear("a")
        assertNull(store.consume("a"))
        assertEquals("src/main.kt", store.consume("b")?.filePath)
        store.offer("a", ChatHandoffPayload(image = image()))
        store.offer("b", ChatHandoffPayload(text = "old"))
        store.clear()
        assertNull(store.consume("a"))
        assertNull(store.consume("b"))
    }

    @Test
    fun `full store refuses extra sessions without losing a replacement or keeping rejected bytes`() {
        val store = ChatHandoffStore()
        repeat(ChatHandoffStore.MAX_PENDING) { assertTrue(store.offer("$it", ChatHandoffPayload(text = "first"))) }
        val rejected = image()
        assertFalse(store.offer("extra", ChatHandoffPayload(image = rejected)))
        assertTrue(rejected.bytes.isEmpty())
        assertTrue(store.offer("0", ChatHandoffPayload(text = "new")))
        assertEquals("new", store.consume("0")?.text)
        assertTrue(store.offer("extra", ChatHandoffPayload(text = "fits")))
        assertEquals("first", store.consume("1")?.text)
    }

    @Test
    fun `a switch is checked synchronously, and delayed operations cannot cross a switch or wipe`() {
        var generation: Long? = 1L
        val store = ChatHandoffStore { generation }
        val before = store.scope()
        store.offer("a", ChatHandoffPayload(text = "old"), before)
        generation = 2L
        assertNull(store.consume("a"))
        val now = store.scope()
        assertTrue(store.offer("a", ChatHandoffPayload(text = "new"), now))
        val delayed = image()
        assertFalse(store.offer("a", ChatHandoffPayload(image = delayed), before))
        assertTrue(delayed.bytes.isEmpty())
        store.clear("a", before)
        assertNull(store.consume("a", before))
        assertEquals("new", store.consume("a", now)?.text)
        store.clear()
        assertFalse(store.offer("a", ChatHandoffPayload(text = "late"), now))
        assertTrue(store.offer("a", ChatHandoffPayload(text = "current")))
        generation = null
        assertNull(store.scope())
        assertFalse(store.offer("a", ChatHandoffPayload(text = "offline")))
        generation = 3L
        assertNull(store.consume("a"))
    }

    @Test
    fun `concurrent consumers get exactly one handoff`() {
        val store = ChatHandoffStore()
        store.offer("a", ChatHandoffPayload(text = "once"))
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(4)
        try {
            val reads = List(4) { pool.submit<String?> { start.await(); store.consume("a")?.text } }
            start.countDown()
            assertEquals(listOf("once"), reads.mapNotNull { it.get() })
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `console keeps the message and source location but strips URL credentials, query and fragment`() {
        val snippet = ChatSnippets.console(
            level = "Error", kind = "Console", url = "https://private@example.invalid/src.js?q=private#private",
            message = "failed: phopencode_secret=private", line = 42,
        )
        for (part in listOf("Error", "Console", "example.invalid/src.js:42", "failed")) assertTrue(part in snippet)
        assertFalse("private" in snippet)
        assertFalse("phopencode_secret" in snippet)
        assertFalse("null" in ChatSnippets.console("Log", "Console", null, "ok"))
    }

    @Test
    fun `console redacts credentials from each URL even without intervening whitespace`() {
        val json = """["https://example.invalid/a","https://user:pass@other.invalid/b"]"""
        val snippet = ChatSnippets.console("Log", "Console", null, json)
        assertTrue(json.replace("user:pass@", "") in snippet)

        val adjacent = "https://example.invalid/a,HTTP://user:pass@other.invalid/b?token=private"
        val load = ChatSnippets.console("Error", "LoadError", adjacent, adjacent)
        assertTrue("example.invalid/a,HTTP://other.invalid/b" in load)
        assertFalse("user:pass" in load || "private" in load)
    }

    @Test
    fun `quotes inside logged URLs do not expose query values or adjacent credentials`() {
        val url = """https://example.invalid/?filter={"token":"private"}"""
        val adjacent = """https://first.invalid/a,"https://user:pa"ss@other.invalid/b?key="private""""
        for (address in listOf(url, adjacent)) {
            val snippet = ChatSnippets.console("Log", "Console", null, "fetch $address failed")
            assertTrue("fetch https://" in snippet && " failed" in snippet)
            assertFalse("token" in snippet || "private" in snippet || "user:" in snippet)
        }
    }

    @Test
    fun `ambiguous query whitespace redacts through the end of the console message`() {
        val prefix = "fetch https://example.invalid/"
        for (value in listOf(
            """{"token": "private"}""",
            "\"two private words\"",
            "{\n\t\"token\": \"private\"\n}",
            " unquoted private text",
        )) {
            val message = "$prefix?filter=$value failed"
            val snippet = ChatSnippets.console("Log", "Console", null, message)
            assertTrue(prefix in snippet)
            assertFalse("filter" in snippet || "private" in snippet || "failed" in snippet)
        }
    }

    @Test
    fun `whitespace after a complete query value can precede more parameters or a fragment`() {
        val prefix = "fetch https://example.invalid/"
        for (query in listOf(
            "?filter={} &token=private",
            "?filter=[]\t\r\n  #private",
            "?filter=\"ok\" \u00a0&next={} &token=private #fragment",
            "?filter={} ?token=private",
            "?filter={} ;token=private",
            " \t?filter={} &token=private",
            " \n#private",
        )) {
            val snippet = ChatSnippets.console("Log", "Console", null, "$prefix$query failed")
            assertEquals(ChatSnippets.console("Log", "Console", null, prefix), snippet)
        }
        val prose = ChatSnippets.console("Log", "Console", null, "$prefix?filter={} failed to load")
        assertTrue("$prefix failed to load" in prose)
    }

    @Test
    fun `a long query cannot bring cut credentials into the snippet when stripped`() {
        val prefix = "https://example.invalid/?token="
        val partial = " https://user:pwd"
        val text = prefix.padEnd(ChatHandoffPayload.MAX_TEXT_BYTES + 1 - partial.length, 'x') + partial
        val snippet = ChatSnippets.console("Log", "Console", null, "$text@other.invalid/")
        assertTrue("example.invalid" in snippet)
        assertFalse("user" in snippet || "pwd" in snippet)
    }

    @Test
    fun `load and refused request URLs in message text are also redacted`() {
        val url = "https://private@example.invalid/a.js?token=private#private"
        val load = ChatSnippets.console("Error", "LoadError", url, "Failed: $url")
        val refused = ChatSnippets.console("Error", "RefusedRequest", null, url)
        val data = ChatSnippets.console("Error", "RefusedRequest", null, "data:text/plain,private")
        assertTrue("Failed: https://example.invalid/a.js" in load)
        assertTrue("https://example.invalid/a.js" in refused)
        for (snippet in listOf(load, refused, data)) assertFalse("private" in snippet)
    }

    @Test
    fun `all untrusted fields stay inside a single closed fence, even after truncation`() {
        val path = "src/```[link](url).kt"
        val attack = "\r```\n~~~\n![test](url)\n" + "🌍".repeat(10_000)
        val header = "@@ -1 +1 @@"
        val file = ChatSnippets.file(path, attack, line = 12)
        val diff = ChatSnippets.diff(path, attack, hunkHeader = header)
        assertTrue("$path:12" in file)
        assertTrue(path in diff && header in diff)
        for (snippet in listOf(file, diff, ChatSnippets.console("Error", "Console", "script.js", attack))) {
            assertTrue("![test](url)" in snippet)
            assertTrue("🌍" in snippet)
            assertTrue("…" in snippet)
            assertFenced(snippet)
        }
        assertFenced(ChatSnippets.file("a", "`".repeat(100_000)))
        assertFenced(ChatSnippets.diff("a", "~".repeat(4096) + "`".repeat(4096)))
        assertFenced(ChatSnippets.console(attack, attack, attack, attack))
    }

    private fun assertFenced(snippet: String) {
        assertTrue(snippet.encodeToByteArray(throwOnInvalidSequence = true).size <= 8192)
        val fence = snippet.substringAfterLast('\n')
        assertTrue(fence.length >= 3 && fence.all { it == '`' || it == '~' })
        assertTrue(snippet.startsWith(fence))
        assertFalse(fence in snippet.substringAfter('\n').substringBeforeLast('\n'))
        ChatHandoffPayload(text = snippet)
    }
}
