package io.github.thewisekd.phopencode.core.files

import kotlin.test.Test
import kotlin.test.assertEquals

class SearchCommandTest {
    private val prefix = SearchCommand.MARKER_PREFIX

    @Test
    fun `outcome tolerates unrelated shell-startup lines on stderr`() {
        val noise = "mesg: ttyname failed: Inappropriate ioctl for device\n" +
            "bash: warning: setlocale: LC_ALL: cannot change locale\n" +
            "none\n" +
            "rg 2\n" +
            "head 1\n"
        val ran = SearchCommand.outcome("$noise${prefix}rg 0\n${prefix}head 0\n".encodeToByteArray())
        assertEquals(SearchCommand.Outcome.Ran(SearchTool.Ripgrep, 0, 0), ran)

        val grepRan = SearchCommand.outcome("$noise${prefix}grep 1\n${prefix}head 0\n".encodeToByteArray())
        assertEquals(SearchCommand.Outcome.Ran(SearchTool.Grep, 1, 0), grepRan)

        val unavailable = SearchCommand.outcome("$noise${prefix}none\n".encodeToByteArray())
        assertEquals(SearchCommand.Outcome.Unavailable, unavailable)
    }

    @Test
    fun `outcome returns Unknown when markers are missing, incomplete, duplicate or garbled`() {
        assertEquals(SearchCommand.Outcome.Unknown, SearchCommand.outcome(ByteArray(0)))
        assertEquals(SearchCommand.Outcome.Unknown, SearchCommand.outcome("mesg: ttyname failed\n".encodeToByteArray()))
        assertEquals(SearchCommand.Outcome.Unknown, SearchCommand.outcome("rg 0\nhead 0\n".encodeToByteArray()))
        assertEquals(SearchCommand.Outcome.Unknown, SearchCommand.outcome("${prefix}rg 0\n".encodeToByteArray()))
        assertEquals(SearchCommand.Outcome.Unknown, SearchCommand.outcome("${prefix}head 0\n".encodeToByteArray()))
        assertEquals(SearchCommand.Outcome.Unknown, SearchCommand.outcome("${prefix}rg nope\n${prefix}head 0\n".encodeToByteArray()))
        assertEquals(SearchCommand.Outcome.Unknown, SearchCommand.outcome("${prefix}rg -1\n${prefix}head 0\n".encodeToByteArray()))
        assertEquals(SearchCommand.Outcome.Unknown, SearchCommand.outcome("${prefix}rg 0\n${prefix}grep 0\n${prefix}head 0\n".encodeToByteArray()))
        assertEquals(SearchCommand.Outcome.Unknown, SearchCommand.outcome("${prefix}rg 0\n${prefix}head 1\n${prefix}head 0\n".encodeToByteArray()))
        assertEquals(SearchCommand.Outcome.Unknown, SearchCommand.outcome("${prefix}none\n${prefix}none\n".encodeToByteArray()))
        assertEquals(SearchCommand.Outcome.Unknown, SearchCommand.outcome("${prefix}none\n${prefix}rg 0\n${prefix}head 0\n".encodeToByteArray()))
    }

    @Test
    fun `only unsigned ASCII decimal statuses are valid`() {
        for (bad in listOf("-0", "+0", "٠", "2147483648")) {
            assertEquals(SearchCommand.Outcome.Unknown, SearchCommand.outcome("${prefix}rg $bad\n${prefix}head 0\n".encodeToByteArray()))
            assertEquals(SearchCommand.Outcome.Unknown, SearchCommand.outcome("${prefix}grep 0\n${prefix}head $bad\n".encodeToByteArray()))
        }
    }
}
