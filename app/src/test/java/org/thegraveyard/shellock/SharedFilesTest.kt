package org.thegraveyard.shellock

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.thegraveyard.shellock.session.FakeLocalFile
import org.thegraveyard.shellock.session.UploadSource

class SharedFilesTest {
    private fun source() = FakeLocalFile(once = true).let { it to UploadSource("a.txt", 1, null, it) }

    @Test
    fun `hands over what was opened, and closes what comes later`() {
        val files = SharedFiles()
        val (first, early) = source()
        files.add(early)
        assertEquals(listOf(early), files.take())
        val (second, late) = source()
        files.add(late)
        files.close()
        assertFalse(first.released.get())
        assertTrue(second.released.get())
    }

    @Test
    fun `closes everything if never handed over`() {
        val files = SharedFiles()
        val (first, one) = source()
        files.add(one)
        files.close()
        assertTrue(first.released.get())
        val (second, after) = source()
        files.add(after)
        assertTrue(second.released.get())
    }
}
