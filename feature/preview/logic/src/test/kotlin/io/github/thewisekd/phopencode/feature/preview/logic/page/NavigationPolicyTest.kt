package io.github.thewisekd.phopencode.feature.preview.logic.page

import io.github.thewisekd.phopencode.feature.preview.logic.contract.ExternalLink
import io.github.thewisekd.phopencode.feature.preview.logic.contract.NavigationDecision
import io.github.thewisekd.phopencode.feature.preview.logic.contract.PreviewOrigin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NavigationPolicyTest {
    private val origin = PreviewOrigin(41234)

    @Test
    fun `addresses on the preview origin are followed`() {
        listOf(
            "http://127.0.0.1:41234",
            "http://127.0.0.1:41234/",
            "http://127.0.0.1:41234/app/index.html?x=1#top",
            "HTTP://127.0.0.1:41234/upper-case-scheme",
        ).forEach { url -> assertEquals(NavigationDecision.Allow, NavigationPolicy.decide(origin, url), url) }
    }

    @Test
    fun `other http and https addresses ask first and keep the full address`() {
        listOf(
            "https://example.com/docs?q=1#a",
            "http://example.com",
            "https://127.0.0.1:41234/",
            "http://127.0.0.1:41235/",
            "http://127.0.0.1/",
            "http://localhost:41234/",
            "http://[::1]:41234/",
            "http://127.0.0.1:41234@example.com/",
            "http://user@127.0.0.1:41234/",
        ).forEach { url ->
            assertEquals(NavigationDecision.AskExternal(ExternalLink(url)), NavigationPolicy.decide(origin, url), url)
        }
    }

    @Test
    fun `every other scheme and every malformed address is refused`() {
        listOf(
            "file:///sdcard/x.html",
            "content://com.android.contacts/contacts",
            "intent://scan/#Intent;scheme=zxing;end",
            "javascript:alert(document.cookie)",
            "JavaScript:alert(1)",
            "data:text/html,<b>x</b>",
            "blob:http://127.0.0.1:41234/abc",
            "about:blank",
            "chrome://settings",
            "market://details?id=x",
            "tel:123",
            "mailto:a@example.com",
            "ws://127.0.0.1:41234/",
            "ftp://example.com/",
            "http:example.com",
            "http:/example.com",
            "http://",
            "http://exa mple.com/",
            "http://127.0.0.1:41234\\@example.com/",
            "http://example.com/\n",
            " http://127.0.0.1:41234/",
            "/relative/path",
            "127.0.0.1:41234/",
            "",
            "   ",
        ).forEach { url -> assertEquals(NavigationDecision.Refuse, NavigationPolicy.decide(origin, url), url) }
    }

    @Test
    fun `without an open bridge nothing is on the origin`() {
        assertEquals(
            NavigationDecision.AskExternal(ExternalLink("http://127.0.0.1:41234/")),
            NavigationPolicy.decide(null, "http://127.0.0.1:41234/"),
        )
        assertEquals(NavigationDecision.Refuse, NavigationPolicy.decide(null, "javascript:alert(1)"))
    }

    @Test
    fun `the path of an address on the origin drops the bridge secret`() {
        assertEquals("/", NavigationPolicy.pathOn(origin, "http://127.0.0.1:41234"))
        assertEquals("/", NavigationPolicy.pathOn(origin, "http://127.0.0.1:41234/?phopencode_secret=abc"))
        assertEquals("/a/b?x=1&y=2#frag", NavigationPolicy.pathOn(origin, "http://127.0.0.1:41234/a/b?x=1&phopencode_secret=abc&y=2#frag"))
        assertEquals("/a?x=%20", NavigationPolicy.pathOn(origin, "http://127.0.0.1:41234/a?x=%20"))
    }

    @Test
    fun `an address off the origin has no path on it`() {
        assertNull(NavigationPolicy.pathOn(origin, "https://example.com/a"))
        assertNull(NavigationPolicy.pathOn(origin, "http://127.0.0.1:41235/a"))
        assertNull(NavigationPolicy.pathOn(origin, "chrome-error://chromewebdata/"))
        assertNull(NavigationPolicy.pathOn(origin, "about:blank"))
    }

    @Test
    fun `external addresses are canonicalized to ASCII so BiDi controls cannot spoof the display`() {
        val cases = listOf(
            "https://evil.example/\u202Emoc.elgoog" to "https://evil.example/%E2%80%AEmoc.elgoog",
            "https://evil.example/?q=\u2066safe\u2069" to "https://evil.example/?q=%E2%81%A6safe%E2%81%A9",
            "https://evil.example/#\u200Fright" to "https://evil.example/#%E2%80%8Fright",
            "https://user\u202E@evil.example/path" to "https://user%E2%80%AE@evil.example/path",
            "https://example.com/caf\u00E9?q=\u0131#\u015F" to "https://example.com/caf%C3%A9?q=%C4%B1#%C5%9F",
        )
        cases.forEach { (raw, expected) ->
            val parsed = assertNotNull(NavigationPolicy.parseHttp(raw), raw)
            assertEquals(expected, parsed.toString(), raw)
            val decision = NavigationPolicy.decide(origin, raw)
            assertEquals(NavigationDecision.AskExternal(ExternalLink(expected)), decision, raw)
            val linkUrl = (decision as NavigationDecision.AskExternal).link.url
            assertTrue(linkUrl.all { it.code in 0x21..0x7E }, "non-ASCII left in $linkUrl")
        }
    }

    @Test
    fun `BiDi control characters inside the host are refused`() {
        listOf(
            "https://evil\u202E.example/",
            "https://evil\u2066.example/path",
            "https://\u200Fexample.com/",
        ).forEach { url ->
            assertNull(NavigationPolicy.parseHttp(url), url)
            assertEquals(NavigationDecision.Refuse, NavigationPolicy.decide(origin, url), url)
        }
    }

    @Test
    fun `addresses longer than the maximum URL length are refused`() {
        val prefix = "https://example.com/"
        val exact = prefix + "a".repeat(NavigationPolicy.MAX_URL_LENGTH - prefix.length)
        assertEquals(NavigationPolicy.MAX_URL_LENGTH, exact.length)
        assertNotNull(NavigationPolicy.parseHttp(exact))
        assertEquals(NavigationDecision.AskExternal(ExternalLink(exact)), NavigationPolicy.decide(origin, exact))

        val tooLong = exact + "a"
        assertNull(NavigationPolicy.parseHttp(tooLong))
        assertEquals(NavigationDecision.Refuse, NavigationPolicy.decide(origin, tooLong))

        val originTooLong = "${origin.url}/" + "a".repeat(NavigationPolicy.MAX_URL_LENGTH)
        assertNull(NavigationPolicy.parseHttp(originTooLong))
        assertEquals(NavigationDecision.Refuse, NavigationPolicy.decide(origin, originTooLong))

        // Input fits under the limit, but UTF-8 percent-encoding in toASCIIString() expands past it.
        val expandsPastLimit = prefix + "\u202E".repeat((NavigationPolicy.MAX_URL_LENGTH / 4) + 1)
        assertTrue(expandsPastLimit.length < NavigationPolicy.MAX_URL_LENGTH)
        assertNull(NavigationPolicy.parseHttp(expandsPastLimit))
        assertEquals(NavigationDecision.Refuse, NavigationPolicy.decide(origin, expandsPastLimit))
    }
}
