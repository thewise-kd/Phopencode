package io.github.thewisekd.phopencode.core.api_http.base

import io.github.thewisekd.phopencode.core.api.ApiError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlinx.coroutines.test.runTest

/** An ID is always one path segment: it can never move the call to another route. */
class PathSegmentTest {
    private fun sessionPath(id: String) = ApiRequest(HttpMethod.DELETE, listOf("api", "session", id))

    @Test
    fun `dot segments and empty segments are refused before anything is sent`() = runTest {
        val bad = listOf(
            "", ".", "..", "%2e", "%2E", "%2e%2e", "%2E%2e", "%2e.", ".%2E", "%252e", "%252E%252e",
        )
        TestServer().use { t ->
            for (segment in bad) {
                val error = apiError { t.transport.execute(sessionPath(segment)) }
                assertIs<ApiError.BadRequest>(error, "`$segment`")
                // Shorter values are too common to search for: a sentence ends with `.`.
                if (segment.length >= 3) {
                    assertFalse(error.detail.orEmpty().contains(segment), "the error echoed `$segment`")
                }
            }
            assertEquals(0, t.server.requestCount)
        }
    }

    @Test
    fun `the event stream path refuses them too`() = runTest {
        TestServer().use { t ->
            val error = apiError { t.transport.toOkHttp(sessionPath("..")) }
            assertIs<ApiError.BadRequest>(error)
        }
    }

    @Test
    fun `slashes, backslashes, NUL and ASCII control characters are refused at every decode pass`() = runTest {
        val bad = listOf(
            "../other",
            "..\\other",
            "a/b",
            "a\\b",
            "a\u0000b",
            "a\nb",
            "a\rb",
            "a\tb",
            "a\u001fb",
            "a\u007fb",
            "..%2Fother",
            "..%2fother",
            "..%5Cother",
            "..%5cother",
            "%2e%2e%2fother",
            "a%00b",
            "a%0Ab",
            "a%0Db",
            "a%09b",
            "a%1fb",
            "a%7Fb",
            "..%252Fother",
            "..%255cother",
            "a%2500b",
            "a%250ab",
            "a%257fb",
            "%252e%252e%252fother",
        )
        TestServer().use { t ->
            for (segment in bad) {
                val error = apiError { t.transport.execute(sessionPath(segment)) }
                assertIs<ApiError.BadRequest>(error, "`$segment`")
                assertFalse(error.detail.orEmpty().contains(segment), "the error echoed `$segment`")
            }
            assertEquals(0, t.server.requestCount)
        }
    }

    @Test
    fun `the final stabilizing decode still checks for forbidden characters`() = runTest {
        // The eighth pass must see a stable value, so up to seven layers can be valid.
        for (depth in 1..7) {
            val prefix = "a%" + "25".repeat(depth - 1)
            val safe = "${prefix}20b"
            assertEquals(safe, PathSegments.checked(safe))
            for (code in listOf("2f", "5C", "00", "0a", "1f", "7F")) {
                val segment = "$prefix${code}b"
                assertIs<ApiError.BadRequest>(apiError { PathSegments.checked(segment) }, segment)
            }
        }
    }

    @Test
    fun `every ASCII control code is refused raw and percent-encoded`() {
        val controls = (0x00..0x1F).toList() + 0x7F
        for (code in controls) {
            val raw = "a${code.toChar()}b"
            val encoded = "a%${code.toString(16).padStart(2, '0')}b"
            val doubleEncoded = "a%25${code.toString(16).padStart(2, '0').uppercase()}b"
            for (segment in listOf(raw, encoded, doubleEncoded)) {
                val failure = runCatching { PathSegments.checked(segment) }.exceptionOrNull()
                assertIs<io.github.thewisekd.phopencode.core.api.ApiException>(failure, "code 0x${code.toString(16)} `$segment`")
                assertIs<ApiError.BadRequest>(failure.error, "code 0x${code.toString(16)} `$segment`")
            }
        }
    }

    @Test
    fun `IDs with dots inside stay one segment`() = runTest {
        val good = listOf("a..b", ".hidden", "v1.2", "...", "..a", "%2e%2e%2e", "ses_1", "a b", "a%20b", "çığşöü")
        TestServer().use { t ->
            for (segment in good) {
                t.enqueue(status = 204)
                t.transport.execute(sessionPath(segment))
                assertEquals(listOf("api", "session", segment), t.server.takeRequest().url.pathSegments, segment)
            }
        }
    }
}
