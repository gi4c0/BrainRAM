package app.brainram.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CaptureParserTest {
    @Test
    fun firstTagFilesAndIsRemoved() {
        val c = CaptureParser.parse("#films Dune Part Two #later")
        assertEquals("films", c.groupName)
        assertEquals("Dune Part Two #later", c.text)
    }

    @Test
    fun tagInTheMiddle() {
        val c = CaptureParser.parse("milk #Groceries and eggs")
        assertEquals("Groceries", c.groupName)
        assertEquals("milk and eggs", c.text)
    }

    @Test
    fun noTagInsideWords() {
        val c = CaptureParser.parse("learn C# and F#")
        assertNull(c.groupName)
        assertEquals("learn C# and F#", c.text)
    }

    @Test
    fun unicodeTagsAndUrls() {
        val c = CaptureParser.parse("#фильмы https://letterboxd.com/film/dune-part-two/.")
        assertEquals("фильмы", c.groupName)
        assertEquals("https://letterboxd.com/film/dune-part-two/", c.url)
    }

    @Test
    fun sharedContentKeepsHashtags() {
        val c = CaptureParser.parse("great thread #rust", fileByTag = false)
        assertNull(c.groupName)
        assertEquals("great thread #rust", c.text)
    }

    @Test
    fun tagAtCursor() {
        assertEquals(5 to "f", CaptureParser.tagAt("milk #fi", 7))
        assertEquals(5 to "fi", CaptureParser.tagAt("milk #fi", 8))
        assertEquals(0 to "", CaptureParser.tagAt("#", 1))
        assertNull(CaptureParser.tagAt("milk #fi done", 13))
    }

    @Test
    fun withTagAppendsReplacesAndRemoves() {
        assertEquals("#films ", CaptureParser.withTag("", "films"))
        assertEquals("Dune #films ", CaptureParser.withTag("Dune ", "films"))
        assertEquals("milk #Groceries and eggs", CaptureParser.withTag("milk #films and eggs", "Groceries"))
        assertEquals("milk and eggs", CaptureParser.withTag("milk #films and eggs", null))
        assertEquals("Dune", CaptureParser.withTag("#films Dune", null))
        assertEquals("C# notes", CaptureParser.withTag("C# notes", null))
        assertEquals("films", CaptureParser.tagOf("Dune #films #later"))
    }
}
