package org.thegraveyard.shellock.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FileBrowsingTest {
    @Test
    fun `folders come first, then names as people read them`() {
        val entries = listOf(file("/b.txt"), folder("/zeta"), file("/A.txt"), folder("/Alpha"), file("/a.txt"))
        assertEquals(listOf("Alpha", "zeta", "A.txt", "a.txt", "b.txt"), entries.sortedForBrowsing().map { it.name })
    }

    @Test
    fun `finds the folder above`() {
        assertEquals("/home", parentFolder("/home/me"))
        assertEquals("/", parentFolder("/home"))
        assertEquals("/home", parentFolder("/home/me/"))
        assertNull(parentFolder("/"))
    }

    @Test
    fun `keeps both by numbering the new one`() {
        assertEquals("new.txt", freeName("new.txt", setOf("old.txt")))
        assertEquals("notes (1).txt", freeName("notes.txt", setOf("notes.txt")))
        assertEquals("notes (2).txt", freeName("notes.txt", setOf("notes.txt", "notes (1).txt")))
        assertEquals("folder (1)", freeName("folder", setOf("folder")))
        assertEquals(".bashrc (1)", freeName(".bashrc", setOf(".bashrc")))
    }

    @Test
    fun `local names cannot lead elsewhere`() {
        assertEquals("a_b", LocalFiles.safeName("a/b"))
        assertEquals("file", LocalFiles.safeName(".."))
        assertEquals("file", LocalFiles.safeName(" "))
    }

    @Test
    fun `joins remote paths`() {
        assertEquals("/a", remotePath("/", "a"))
        assertEquals("/home/me/a", remotePath("/home/me", "a"))
    }
}
