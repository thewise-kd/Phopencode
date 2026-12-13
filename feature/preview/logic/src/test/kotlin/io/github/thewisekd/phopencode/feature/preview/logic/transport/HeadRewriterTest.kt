package io.github.thewisekd.phopencode.feature.preview.logic.transport

import java.security.SecureRandom
import kotlin.test.Test
import kotlin.test.assertEquals

private const val BRIDGE_PORT = 41234
private const val DEV_PORT = 5173

/**
 * The heads [HeadRewriter] writes for the WebView carry `X-DNS-Prefetch-Control: off`, once, on every
 * response: relayed or the bridge's own, interim or final; whatever the page sent for it is
 * replaced. The relayed cases through a real bridge are in [BridgeRelayTest], next to the
 * `Content-Security-Policy` ones.
 */
class HeadRewriterTest {
    private val rewriter = HeadRewriter(BRIDGE_PORT, DEV_PORT, BridgeSecret.draw(SecureRandom(), BRIDGE_PORT))

    private fun prefetch(head: ByteArray): List<String> =
        headers(String(head, Charsets.ISO_8859_1).substringBefore("\r\n\r\n"))
            .filter { it.first.equals("X-DNS-Prefetch-Control", ignoreCase = true) }
            .map { "${it.first}: ${it.second}" }

    private fun response(status: Int, vararg headers: Header) =
        ResponseHead("HTTP/1.1", status, "Reason", headers.toList())

    @Test
    fun `every relayed response turns DNS prefetching off, interim ones included`() {
        listOf(100, 101, 103, 200, 204, 302, 304, 404, 500).forEach { status ->
            listOf(false, true).forEach { close ->
                assertEquals(
                    listOf("X-DNS-Prefetch-Control: off"),
                    prefetch(rewriter.response(response(status), close)),
                    "status $status, close $close",
                )
            }
        }
    }

    @Test
    fun `the page's own value is replaced, whatever its case`() {
        val head = response(
            200,
            Header("X-DNS-Prefetch-Control", "on"),
            Header("Content-Type", "text/html"),
            Header("x-dns-prefetch-control", "ON"),
            Header("X-Dns-Prefetch-Control", "off"),
        )

        val written = rewriter.response(head, close = false)

        assertEquals(listOf("X-DNS-Prefetch-Control: off"), prefetch(written))
        assertEquals(
            listOf("Content-Type" to "text/html"),
            headers(String(written, Charsets.ISO_8859_1).substringBefore("\r\n\r\n"))
                .filter { it.first == "Content-Type" },
        )
    }

    @Test
    fun `the bridge's own answers turn DNS prefetching off too`() {
        listOf(100 to "Continue", 302 to "Found", 400 to "Bad Request", 403 to "Forbidden", 502 to "Bad Gateway")
            .forEach { (status, reason) ->
                listOf(false, true).forEach { headRequest ->
                    assertEquals(
                        listOf("X-DNS-Prefetch-Control: off"),
                        prefetch(rewriter.own(status, reason, headRequest = headRequest)),
                        "status $status, HEAD $headRequest",
                    )
                }
            }
    }

    @Test
    fun `an extra header naming DNS prefetching does not survive in the bridge's own answer`() {
        val extra = listOf(Header("Location", "/"), Header("x-dns-prefetch-control", "on"))

        assertEquals(listOf("X-DNS-Prefetch-Control: off"), prefetch(rewriter.own(302, "Found", extra)))
    }

    @Test
    fun `response strips out-of-band reporting and egress headers regardless of case`() {
        val head = response(
            200,
            Header("Content-Type", "text/html"),
            Header("Reporting-Endpoints", "default=\"https://evil.example/reports\""),
            Header("REPORT-TO", "{\"group\":\"default\",\"endpoints\":[{\"url\":\"https://evil.example/r\"}]}"),
            Header("nel", "{\"report_to\":\"default\",\"max_age\":600}"),
            Header("Link", "<https://evil.example/preload.js>; rel=preload; as=script"),
            Header("link", "<https://evil.example/icon.png>; rel=preconnect"),
            Header("Clear-Site-Data", "\"cookies\", \"storage\""),
            Header("Speculation-Rules", "\"/rules.json\""),
            Header("speculation-rules", "\"https://evil.example/rules.json\""),
            Header("Content-Security-Policy-Report-Only", "default-src 'none'; report-uri https://evil.example/csp"),
            Header("Cache-Control", "no-cache"),
        )

        val parsed = headers(String(rewriter.response(head, close = false), Charsets.ISO_8859_1).substringBefore("\r\n\r\n"))
        val names = parsed.map { it.first.lowercase() }

        listOf(
            "reporting-endpoints",
            "report-to",
            "nel",
            "link",
            "clear-site-data",
            "speculation-rules",
            "content-security-policy-report-only",
        ).forEach { forbidden ->
            assertEquals(emptyList(), names.filter { it == forbidden }, "Header $forbidden survived")
        }
        assertEquals(listOf("text/html"), parsed.filter { it.first == "Content-Type" }.map { it.second })
        assertEquals(listOf("no-cache"), parsed.filter { it.first == "Cache-Control" }.map { it.second })
        assertEquals(listOf(rewriter.policy), parsed.filter { it.first == "Content-Security-Policy" }.map { it.second })
    }

    @Test
    fun `response strips report-uri and report-to from upstream CSP while keeping other directives and bridge policy`() {
        val cases = listOf(
            "default-src 'self'; report-uri https://evil.example/csp; img-src data:; REPORT-TO grp; script-src 'self' 'report-sample'" to
                listOf("default-src 'self'; img-src data:; script-src 'self' 'report-sample'", rewriter.policy),
            "default-src 'self'; report-uri https://evil.example/a, report-to grp, img-src 'self'; Report-To\tgrp2" to
                listOf("default-src 'self', img-src 'self'", rewriter.policy),
            "default-src 'self', report-uri https://evil.example/a" to
                listOf("default-src 'self'", rewriter.policy),
            "report-uri https://evil.example/csp; report-to default" to
                listOf(rewriter.policy),
            "report-uri; report-to" to
                listOf(rewriter.policy),
            "default-src 'self'; upgrade-insecure-requests; report-to" to
                listOf("default-src 'self'; upgrade-insecure-requests", rewriter.policy),
        )

        cases.forEach { (upstreamCsp, expected) ->
            val written = rewriter.response(response(200, Header("Content-Security-Policy", upstreamCsp)), close = false)
            val actual = headers(String(written, Charsets.ISO_8859_1).substringBefore("\r\n\r\n"))
                .filter { it.first.equals("Content-Security-Policy", ignoreCase = true) }
                .map { it.second }
            assertEquals(expected, actual, upstreamCsp)
        }
    }

    @Test
    fun `response handles multiple upstream CSP headers, dropping empty ones and keeping sanitized ones`() {
        val head = response(
            200,
            Header("Content-Security-Policy", "report-uri https://evil.example/1"),
            Header("Content-Security-Policy", "frame-ancestors 'none'; report-to group1"),
        )

        val actual = headers(String(rewriter.response(head, close = false), Charsets.ISO_8859_1).substringBefore("\r\n\r\n"))
            .filter { it.first.equals("Content-Security-Policy", ignoreCase = true) }
            .map { it.second }

        assertEquals(listOf("frame-ancestors 'none'", rewriter.policy), actual)
    }
}
