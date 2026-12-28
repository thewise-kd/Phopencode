package io.github.thewisekd.phopencode.feature.chat.logic.form

import io.github.thewisekd.phopencode.core.model.FormField
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.FieldAnswer
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.FieldProblem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A server's `pattern` is never run on the phone: the server alone enforces it. */
class FormFieldsTest {
    /** Runs [block] on its own thread, so a hang fails the test instead of stalling the run. */
    private fun <T> within(millis: Long, block: () -> T): T {
        var result: Result<T>? = null
        val thread = Thread { result = runCatching(block) }.apply {
            isDaemon = true
            start()
            join(millis)
        }
        assertFalse(thread.isAlive, "Still checking after $millis ms")
        return result!!.getOrThrow()
    }

    private fun problemOf(pattern: String, text: String, maxLength: Int? = null): FieldProblem? =
        FormFields.problem(FormField.FreeText(key = "x", pattern = pattern, maxLength = maxLength), FieldAnswer.Text(text))

    @Test
    fun `pathological patterns are not evaluated, and the answer is accepted at once`() {
        val long = "a".repeat(200_000) + "!"
        val patterns = listOf("(?:^){2147483647}", "(a|aa)+", "(a+)+\\1", "(a|b)*c")

        val problems = within(2_000) { patterns.map { problemOf(it, long) } }

        assertEquals(List(patterns.size) { null }, problems)
    }

    @Test
    fun `a pattern never makes a wrong format`() {
        assertNull(problemOf("[a-z]+", "abc1"))
        assertNull(problemOf("(unclosed", "anything"))
    }

    @Test
    fun `other checks still apply next to a pattern`() {
        assertEquals(FieldProblem.TooLong, problemOf("[a-z]+", "abcdef", maxLength = 3))
        assertEquals(
            FieldProblem.WrongFormat,
            FormFields.problem(
                FormField.FreeText(key = "mail", format = io.github.thewisekd.phopencode.core.model.TextFormat.Email),
                FieldAnswer.Text("not-mail"),
            ),
        )
    }

    @Test
    fun `webUrlHost and isWebUrl accept only untrimmed http and https addresses with a non-blank host`() {
        val valid = listOf(
            "https://auth.example.com/login?code=demo" to "auth.example.com",
            "http://intranet.local/sso" to "intranet.local",
            "HTTPS://AUTH.EXAMPLE.COM:8443/path#frag" to "AUTH.EXAMPLE.COM",
            "https://[::1]:8443/login" to "[::1]",
        )
        for ((url, expectedHost) in valid) {
            assertEquals(expectedHost, webUrlHost(url), url)
            assertTrue(FormFields.isWebUrl(url), url)
        }

        val invalid = listOf(
            " https://auth.example.com/login",
            "https://auth.example.com/login ",
            "\thttps://auth.example.com/login",
            "https://auth.example.com/login\n",
            "http:no-host",
            "https:///path",
            "https://",
            "http://:8080/path",
            "https://user@",
            "https://bad_host.example/login",
            "javascript:alert(1)",
            "file:///etc/hosts",
            "ftp://example.org",
            "intent://x#Intent;end",
            "//example.com/path",
            "",
            "   ",
        )
        for (url in invalid) {
            assertNull(webUrlHost(url), url)
            assertFalse(FormFields.isWebUrl(url), url)
        }
    }
}
