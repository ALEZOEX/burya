package dev.alezoex.burya

import java.nio.charset.CharacterCodingException
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test

internal fun entry(number: Int, bytes: ByteArray, file: String = number.toString().padStart(3, '0') + ".txt"): Entry {
    val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    return Entry(number, "Глава $number", file, bytes.size, sha)
}

class BookTest {
    private val raw = "  Снег\n".toByteArray()
    private val first = entry(1, raw)

    @Test fun verifyOriginalBytesBeforeTrimmingAndKeepProgressKeys() {
        val chapter = first.verify(raw)
        assertEquals("Снег", chapter.text)
        assertEquals(first.sha.take(16), chapter.textKey)
        val book = Book("Тест", "Автор", 1, listOf(chapter))
        assertSame(chapter, book.chapter(1))
        assertSame(chapter, book.chapter(2))
        assertSame(chapter, book.chapter(0))
    }

    @Test fun rejectsShortLongCorruptBlankOrInvalidUtf8() {
        for (body in listOf(raw.copyOf(raw.size - 1), raw + 0, raw.reversedArray())) {
            assertThrows(IllegalArgumentException::class.java) { first.verify(body) }
        }
        val nul = "one\u0000two".toByteArray()
        assertThrows(IllegalArgumentException::class.java) { entry(1, nul).verify(nul) }
        val invalid = byteArrayOf(-61, 40)
        assertThrows(CharacterCodingException::class.java) { entry(1, invalid).verify(invalid) }
        val blank = " \n".toByteArray()
        assertThrows(IllegalArgumentException::class.java) { entry(1, blank).verify(blank) }
    }

    @Test fun onlyOrderedChapterNamesWithinThisRevisionAreValid() {
        fun validate(vararg entries: Entry) = Catalog("Тест", "Автор", 2, entries.toList())
        validate(first, entry(2, raw, "002-r1.txt"), entry(3, raw, "003-r2.txt"))
        for (name in listOf("1.txt", "001-r0.txt", "001-r01.txt", "001-r3.txt", "001-r2147483648.txt",
                "002.txt", "000.txt", "../001.txt", "001.txt?x", "https://example.org/001.txt")) {
            assertThrows(IllegalArgumentException::class.java) { validate(first.copy(file = name)) }
        }
        assertThrows(IllegalArgumentException::class.java) { validate(first, first) }
        assertThrows(IllegalArgumentException::class.java) { validate() }
    }

    @Test fun catalogLimitsIncludeTheWholeBookAndRequireLowercaseHashes() {
        assertThrows(IllegalArgumentException::class.java) { first.copy(title = "two\nlines") }
        assertThrows(IllegalArgumentException::class.java) { first.copy(sha = "F".repeat(64)) }
        assertThrows(IllegalArgumentException::class.java) { first.copy(size = CHAPTER_LIMIT + 1) }
        val large = (1..7).map { entry(it, raw).copy(size = CHAPTER_LIMIT) }
        assertThrows(IllegalArgumentException::class.java) { Catalog("Тест", "Автор", 1, large) }
        assertThrows(IllegalArgumentException::class.java) { Catalog("Тест", "Автор", 0, listOf(first)) }
    }
}
