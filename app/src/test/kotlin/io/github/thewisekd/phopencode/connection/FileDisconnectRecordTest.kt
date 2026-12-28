package io.github.thewisekd.phopencode.connection

import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The record of a disconnect on disk: one empty file that outlives the process, and nothing else. */
class FileDisconnectRecordTest {
    @get:Rule
    val folder = TemporaryFolder()

    private fun file(): File = File(folder.root, FileDisconnectRecord.FILE_NAME)

    @Test
    fun `nothing is recorded at first`() {
        assertFalse(FileDisconnectRecord(folder.root).disconnected())
        assertFalse(file().exists())
    }

    @Test
    fun `a disconnect outlives the process as an empty file, and clearing removes it`() {
        FileDisconnectRecord(folder.root).record(disconnected = true)

        assertTrue(FileDisconnectRecord(folder.root).disconnected(), "read by the next process")
        assertEquals(0L, file().length(), "the file holds nothing")
        assertEquals(listOf(FileDisconnectRecord.FILE_NAME), folder.root.list()!!.toList())

        FileDisconnectRecord(folder.root).record(disconnected = false)

        assertFalse(file().exists())
        assertFalse(FileDisconnectRecord(folder.root).disconnected())
    }

    @Test
    fun `a disconnect recorded during the first read wins, and the file follows the flag`() {
        val record = FileDisconnectRecord(folder.root)
        // The first read finds no file, then a disconnect is recorded before the read keeps its answer.
        record.afterFirstCheck = {
            record.afterFirstCheck = null
            record.record(disconnected = true)
        }

        assertTrue(record.disconnected(), "the read never overwrites the newer value")
        assertTrue(record.disconnected())
        assertTrue(file().exists())

        record.record(disconnected = false)

        assertFalse(file().exists(), "the clear reaches the file")
        assertFalse(FileDisconnectRecord(folder.root).disconnected())
    }

    @Test
    fun `failed wipe leaves the marker set so the next connection retries removal`() {
        val record = FileDisconnectRecord(folder.root)
        file().mkdir()
        val child = File(file(), "child").apply { createNewFile() }
        assertTrue(record.disconnected())
        assertFailsWith<IOException> { record.clear() }
        assertTrue(record.disconnected())
        child.delete()
        record.record(false)
        assertFalse(FileDisconnectRecord(folder.root).disconnected())
    }

    @Test
    fun `a write that fails is remembered for this run`() {
        val missing = File(folder.root, "missing")
        val record = FileDisconnectRecord(missing)

        record.record(disconnected = true)

        assertTrue(record.disconnected())
    }
}
