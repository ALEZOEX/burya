package dev.alezoex.burya

import java.net.URI
import java.net.URLDecoder
import org.junit.Assert.*
import org.junit.Test

class CorrectionTest {
    private val source = Chapter(4, "Летний день", "0011223344556677",
        "Начало.\n\nПервый раз. Снова раз.\n\nВечер.")
    private val position = source.text.indexOf("раз")
    private val note = Correction.selection(source, 7, position, position + 3)!!

    @Test fun reversedSelectionAndSpacesLocateTheSamePiece() {
        val reverse = Correction.selection(source, 7, position + 3, position - 1)
        assertEquals(note, reverse)
        assertEquals("раз", note.quote)
        assertEquals(2, note.paragraph)
        assertEquals(position, note.offset)
        assertEquals(7, note.revision)
        assertEquals(4, note.chapter)
        assertEquals(note.id, note.copy(comment = "Лучше так", revision = 8).id)
    }

    @Test fun repeatedWordsAndChangedChaptersAreNotDuplicates() {
        val second = source.text.lastIndexOf("раз")
        assertNotEquals(note.id, Correction.selection(source, 7, second, second + 3)!!.id)
        assertNotEquals(note.id, note.copy(textKey = "8899aabbccddeeff").id)
        assertNotEquals(note.id, note.copy(chapter = 1).id)
        assertNotEquals(note.id, note.copy(quote = "раз.").id)
    }

    @Test fun keepsMultilineContextAndDoesNotSplitEmoji() {
        val text = "🍂 Лист\n\nДождь."
        val row = source.copy(text = text)
        assertNull(Correction.selection(row, 1, 0, 1))
        assertNull(Correction.selection(row, 1, 1, 4))
        assertEquals(text, Correction.selection(row, 1, 0, text.length)!!.quote)
        assertEquals(2, Correction.selection(row, 1, text.length, text.indexOf('\n'))!!.paragraph)
    }

    @Test fun emptyOrInvalidRangesAreIgnoredAndLongQuotesAreNeverCut() {
        assertNull(Correction.selection(source, 7, -1, 0))
        assertNull(Correction.selection(source, 7, 0, source.text.length + 1))
        assertNull(Correction.selection(source, 7, 7, 9))
        assertNull(Correction.selection(source, 7, 1, 1))
        val row = source.copy(text = "я".repeat(QUOTE_LIMIT + 1))
        assertEquals(QUOTE_LIMIT, Correction.selection(row, 7, 0, QUOTE_LIMIT)!!.quote.length)
        assertThrows(IllegalArgumentException::class.java) {
            Correction.selection(row, 7, 0, QUOTE_LIMIT + 1)
        }
    }

    @Test fun linksAreFixedToRepositoryAndPreserveSpecialCharactersLiterally() {
        val report = reports(listOf(note.copy(quote = "«Так?» #5 +%&labels=x\n@someone",
            comment = "Проверь &title=да\n![x](https://example.net)\n~~~"))).single()
        assertFalse(report.pasteRequired)
        val url = URI(report.url)
        assertEquals("https", url.scheme)
        assertEquals("github.com", url.authority)
        assertEquals("/ALEZOEX/burya/issues/new", url.path)
        assertNull(url.fragment)
        val fields = url.rawQuery.split("&").associate {
            it.substringBefore("=") to URLDecoder.decode(it.substringAfter("="), "UTF-8")
        }
        assertEquals(mapOf("title" to report.title, "body" to report.body), fields)
        assertTrue(report.body.contains("\n    @someone"))
        assertTrue(report.body.contains("\n    ![x](https://example.net)"))
        assertTrue(report.body.contains("\n    ~~~"))
        assertFalse(report.body.contains(source.textKey))
        assertFalse(report.body.contains(source.title))
    }

    @Test fun reportIsSortedByChapterAndLocationAndIncludesOnlyMarkedText() {
        val first = note.copy(chapter = 1, quote = "Один")
        val last = note.copy(offset = 99, quote = "Три", comment = "Как лучше?")
        val report = reports(listOf(last, note, first)).single()
        assertTrue(report.body.indexOf("Один") < report.body.indexOf("раз"))
        assertTrue(report.body.indexOf("раз") < report.body.indexOf("Три"))
        assertTrue(report.body.contains("Глава 4 · абзац 2 · ред. 7"))
        assertFalse(report.body.contains("Начало"))
        assertTrue(report.body.contains("Как лучше?"))
        assertFalse(reports(listOf(note)).single().body.contains("Комментарий"))
        assertTrue(reports(emptyList()).isEmpty())
    }

    @Test fun largeQueuesSplitOnlyBetweenItemsAndAllowPastingIntoTheForm() {
        val items = (1..80).map { n ->
            note.copy(chapter = n, quote = "Ж".repeat(QUOTE_LIMIT),
                comment = "з".repeat(COMMENT_LIMIT - 8) + "[$n]")
        }
        val parts = reports(items)
        assertTrue(parts.size > 1)
        assertTrue(parts.all { it.pasteRequired && !it.url.contains("body=") })
        assertTrue(parts.all { it.body.length <= 40000 })
        val combined = parts.joinToString("\n") { it.body }
        for (item in items) {
            assertEquals(1, combined.split(item.comment).size - 1)
            assertTrue(parts.any { it.body.contains(item.comment) })
        }
    }
}
