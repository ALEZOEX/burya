package dev.alezoex.burya

import java.net.URI
import org.junit.Assert.*
import org.junit.Test

class BookSourceTest {
    private val releases = "https://github.com/ALEZOEX/burya/releases/download/"
    private val root = URI("${releases}book-001/")
    private val cdn = "https://release-assets.githubusercontent.com"
    private val path = "/github-production-release-asset/1520856670/ce4dda31-3482-48a1-b6a3-821f9e5b143b"

    @Test fun onlyOfficialChapterAssetsAreGroupedByRelease() {
        assertEquals(root.resolve("book.json"), bookUrl(root, "book.json"))
        val custom = URI("https://example.org/chapters/")
        for ((number, group) in listOf(1 to 1, 450 to 1, 451 to 2, 900 to 2, 901 to 3, 999 to 3)) {
            for (ext in listOf("txt", "mp3")) {
                val file = number.toString().padStart(3, '0') + "." + ext
                assertEquals(URI("${releases}book-00$group/$file"), bookUrl(root, file))
                assertEquals(custom.resolve(file), bookUrl(custom, file))
            }
        }
        for (name in listOf("000.txt", "1000.mp3", "../001.txt", "book.json?token=1")) {
            assertThrows(IllegalArgumentException::class.java) { bookUrl(root, name) }
        }
    }

    @Test fun onlyOfficialReleaseAssetsCanRedirectToTheProjectCdn() {
        val signed = URI("$cdn$path?example=1")
        assertTrue(bookRedirect(root.resolve("book.json"), signed))
        assertTrue(bookRedirect(URI("${releases}book-002/451.mp3"), signed))
        for (bad in listOf(URI("https://example.org/001.txt"), root.resolve("451.mp3"),
                root.resolve("001.txt?query"), root.resolve("000.txt"), signed,
                URI("${releases}android-v2/burya-2.apk"))) {
            assertFalse(bookRedirect(bad, signed))
        }
        for (bad in listOf("$cdn.evil.test$path", "$cdn$path#fragment", "$cdn$path/../other",
                "$cdn:443$path", "$cdn/other", "http://release-assets.githubusercontent.com$path",
                cdn + path.replace("1520856670", "456"))) {
            assertFalse(bookRedirect(root.resolve("001.mp3"), URI(bad)))
        }
    }

    @Test fun seekCannotSilentlyRestartOrUseAnotherLengthOrEncoding() {
        val range = "bytes 3-9/10"
        assertTrue(validResponse(200, 0, 10, null, 10, null))
        assertTrue(validResponse(206, 3, 10, range, 7, "identity"))
        assertFalse(validResponse(200, 3, 10, null, 10, null))
        assertFalse(validResponse(200, 0, 10, range, 10, null))
        assertFalse(validResponse(206, 3, 10, range, 6, null))
        assertFalse(validResponse(206, 3, 10, range, 7, "gzip"))
        assertFalse(validResponse(206, 3, 10, null, 7, null))
        assertFalse(validResponse(206, 0, 10, range, 7, null))
    }
}
