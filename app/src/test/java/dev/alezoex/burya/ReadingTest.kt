package dev.alezoex.burya

import org.junit.Assert.*
import org.junit.Test

class ReadingTest {
    private val book = Book("Книга", "Автор", 1, listOf("Озёра", "Путь", "Лес", "Дом")
        .mapIndexed { i, title -> ChapterInfo(entry(i + 1, "Текст".toByteArray()).copy(title = title), 5) })

    @Test fun continueStaysOnUnfinishedOrAdvancesOverReadChapters() {
        assertEquals(1, book.resumeNumber(0) { false })
        assertEquals(2, book.resumeNumber(2) { it == 1 })
        assertEquals(4, book.resumeNumber(2) { it == 2 || it == 3 })
        assertEquals(2, book.resumeNumber(4) { it != 2 })
        assertEquals(1, book.resumeNumber(4) { true })
        assertEquals(1, book.resumeNumber(52) { false })
    }

    @Test fun characterPlaceScalesOnlyWhenTextLengthChanges() {
        for (offset in listOf(0, -180, END)) {
            assertEquals(offset, adjustedPosition(offset, 1000, 900))
        }
        assertEquals(501, adjustedPosition(501, 1000, 1000))
        assertEquals(251, adjustedPosition(501, 1000, 500))
        assertEquals(123, adjustedPosition(123, 0, 800))
        assertEquals(500, adjustedPosition(501, 0, 500))
        assertEquals(1, adjustedPosition(900, 1000, 1))
    }

    @Test fun findByNumberOrPartOfTitleIgnoringCaseAndDiaeresis() {
        assertSame(book.chapters, book.search("  "))
        assertEquals(listOf(book.chapter(2)), book.search("002"))
        assertEquals(listOf(book.chapter(1)), book.search("ОЗЕр"))
        assertEquals(listOf(book.chapter(3)), book.search(" лес "))
        assertTrue(book.search("0").isEmpty())
        assertTrue(book.search("5").isEmpty())
        assertTrue(book.search("zzz").isEmpty())
    }
}
