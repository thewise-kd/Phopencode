package io.github.thewisekd.phopencode.feature.preview.logic.page

import io.github.thewisekd.phopencode.feature.preview.logic.contract.ExternalLink
import io.github.thewisekd.phopencode.feature.preview.logic.contract.NavigationDecision
import io.github.thewisekd.phopencode.feature.preview.logic.contract.PreviewOrigin
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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
            "https://example.com/cafe\u0301" to "https://example.com/caf%C3%A9",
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

    @Test
    fun `unpaired UTF-16 surrogates are refused while valid surrogate pairs are accepted`() {
        listOf(
            "lone high at end" to "https://example.com/\uD800",
            "lone high before ASCII" to "https://example.com/\uD800a",
            "lone low" to "https://example.com/\uDC00",
            "swapped surrogate pair" to "https://example.com/\uDC00\uD800",
            "same-origin lone high" to "${origin.url}/\uD800",
        ).forEach { (label, url) ->
            assertNull(NavigationPolicy.parseHttp(url), label)
            assertEquals(NavigationDecision.Refuse, NavigationPolicy.decide(origin, url), label)
            assertNull(NavigationPolicy.pathOn(origin, url), label)
        }

        val emoji = "\uD83D\uDE00"
        val externalEmoji = "https://example.com/$emoji"
        assertEquals(
            NavigationDecision.AskExternal(ExternalLink("https://example.com/%F0%9F%98%80")),
            NavigationPolicy.decide(origin, externalEmoji),
        )
        assertEquals("/$emoji", NavigationPolicy.pathOn(origin, "${origin.url}/$emoji"))
    }

    @Test
    fun `same-origin pathOn keeps decomposed Unicode without NFC normalization`() {
        val nfdPath = "/cafe\u0301?q=e\u0301#a\u0301"
        assertEquals(nfdPath, NavigationPolicy.pathOn(origin, "${origin.url}$nfdPath"))
    }

    @Test
    fun `same-origin navigation and reload count the original UTF-8 bytes before NFC composition`() {
        val path = "/cafe\u0301?q=😀#%20"
        val encoded = "/cafe%CC%81?q=%F0%9F%98%80#%20"
        val padding = "a".repeat(NavigationPolicy.MAX_URL_LENGTH - origin.url.length - encoded.length)
        val atLimit = origin.url + path + padding
        assertEquals(path + padding, NavigationPolicy.pathOn(origin, atLimit))
        assertEquals(NavigationDecision.Allow, NavigationPolicy.decide(origin, atLimit))

        val overByOne = atLimit + "a"
        assertEquals(NavigationPolicy.MAX_URL_LENGTH, URI(overByOne).toASCIIString().length)
        assertNull(NavigationPolicy.pathOn(origin, overByOne))
        assertEquals(NavigationDecision.Refuse, NavigationPolicy.decide(origin, overByOne))
        assertTrue(NavigationPolicy.isOnOrigin(origin, overByOne))
    }

    @Test
    fun `same-origin pathOn rejects Unicode URLs that expand past the maximum URL length after ASCII encoding`() {
        val prefix = "${origin.url}/"
        // "\u00E9" is 1 UTF-16 char raw and 6 ASCII chars ("%C3%A9") after percent-encoding.
        val unicodeCount = 100
        val padding = NavigationPolicy.MAX_URL_LENGTH - prefix.length - (unicodeCount * 6)
        val atLimit = prefix + "\u00E9".repeat(unicodeCount) + "a".repeat(padding)
        assertTrue(atLimit.length < NavigationPolicy.MAX_URL_LENGTH)
        assertEquals(NavigationPolicy.MAX_URL_LENGTH, URI(atLimit).toASCIIString().length)
        assertEquals("/" + "\u00E9".repeat(unicodeCount) + "a".repeat(padding), NavigationPolicy.pathOn(origin, atLimit))
        assertEquals(NavigationDecision.Allow, NavigationPolicy.decide(origin, atLimit))

        val overByOne = atLimit + "a"
        assertTrue(overByOne.length < NavigationPolicy.MAX_URL_LENGTH)
        assertEquals(NavigationPolicy.MAX_URL_LENGTH + 1, URI(overByOne).toASCIIString().length)
        assertNull(NavigationPolicy.pathOn(origin, overByOne))
        assertEquals(NavigationDecision.Refuse, NavigationPolicy.decide(origin, overByOne))
        assertTrue(NavigationPolicy.isOnOrigin(origin, overByOne))

        val nfdOverLimit = prefix + "e\u0301".repeat((NavigationPolicy.MAX_URL_LENGTH / 6) + 1)
        assertTrue(nfdOverLimit.length < NavigationPolicy.MAX_URL_LENGTH)
        assertTrue(URI(nfdOverLimit).toASCIIString().length > NavigationPolicy.MAX_URL_LENGTH)
        assertNull(NavigationPolicy.pathOn(origin, nfdOverLimit))
        assertEquals(NavigationDecision.Refuse, NavigationPolicy.decide(origin, nfdOverLimit))
        assertTrue(NavigationPolicy.isOnOrigin(origin, nfdOverLimit))
    }

    @Test
    fun `isOnOrigin recognizes overlong URLs on the origin and rejects off-origin or malformed ones`() {
        val overlongOnOrigin = "${origin.url}/app?blob=" + "a".repeat(NavigationPolicy.MAX_URL_LENGTH)
        assertTrue(NavigationPolicy.isOnOrigin(origin, overlongOnOrigin))
        assertNull(NavigationPolicy.pathOn(origin, overlongOnOrigin))

        listOf(
            "https://example.com/" + "a".repeat(NavigationPolicy.MAX_URL_LENGTH),
            "http://127.0.0.1:${origin.bridgePort}@evil.example/" + "a".repeat(NavigationPolicy.MAX_URL_LENGTH),
            "http://127.0.0.1:${origin.bridgePort + 1}/" + "a".repeat(NavigationPolicy.MAX_URL_LENGTH),
            "${origin.url}/\uD800",
        ).forEach { url ->
            assertFalse(NavigationPolicy.isOnOrigin(origin, url), url)
        }
    }
}
