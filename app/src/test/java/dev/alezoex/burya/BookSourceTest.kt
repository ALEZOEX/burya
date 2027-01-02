package dev.alezoex.burya

import java.net.URI
import org.junit.Assert.*
import org.junit.Test

class BookSourceTest {
    private val releases = "https://github.com/ALEZOEX/burya/releases/download/"
    private val root = URI("${releases}book-001/")
    private val cdn = "https://release-assets.githubusercontent.com"
    private val path = "/github-production-release-asset/1520856670/ce4dda31-3482-48a1-b6a3-821f9e5b143b"

    @Test fun consecutiveChecksDoNotReuseTheRedirectToAnOldIndex() {
        val index = bookUrl(root, INDEX_NAME)
        val first = bookRequestUrl(index)
        val second = bookRequestUrl(index)
        assertNotEquals(first, second)
        for (request in listOf(first, second)) {
            assertEquals(index.toString(), request.toString().substringBefore('?'))
            assertTrue(request.rawQuery.startsWith("check="))
        }
    }

    @Test fun onlyTheOfficialIndexGetsAFreshQuery() {
        for (url in listOf(bookUrl(root, "005-r12.txt"), bookUrl(root, "451.txt"),
                URI("https://example.org/reader.json"), URI("$cdn$path?example=1"))) {
            assertEquals(url, bookRequestUrl(url))
        }
        assertFalse(bookRedirect(root.resolve("reader.json?check=other"), URI("$cdn$path")))
    }

    @Test fun onlyOfficialChapterAssetsAreGroupedByRelease() {
        assertEquals(root.resolve("reader.json"), bookUrl(root, "reader.json"))
        val custom = URI("https://example.org/chapters/")
        for ((number, group) in listOf(1 to 1, 450 to 1, 451 to 2, 900 to 2, 901 to 3, 999 to 3)) {
            for (ext in listOf(".txt", "-r7.txt")) {
                val file = number.toString().padStart(3, '0') + ext
                assertEquals(URI("${releases}book-00$group/$file"), bookUrl(root, file))
                assertEquals(custom.resolve(file), bookUrl(custom, file))
            }
        }
        for (name in listOf("000.txt", "1000.txt", "../001.txt", "reader.json?token=1")) {
            assertThrows(IllegalArgumentException::class.java) { bookUrl(root, name) }
        }
    }

    @Test fun onlyOfficialReleaseAssetsCanRedirectToTheProjectCdn() {
        val signed = URI("$cdn$path?example=1")
        assertTrue(bookRedirect(root.resolve("reader.json"), signed))
        assertTrue(bookRedirect(URI("${releases}book-002/451-r1.txt"), signed))
        for (bad in listOf(URI("https://example.org/001.txt"), root.resolve("451-r1.txt"),
                root.resolve("001.txt?query"), root.resolve("000.txt"), signed,
                URI("${releases}android-v2/burya-2.apk"))) {
            assertFalse(bookRedirect(bad, signed))
        }
        for (bad in listOf("$cdn.evil.test$path", "$cdn$path#fragment", "$cdn$path/../other",
                "$cdn:443$path", "$cdn/other", "http://release-assets.githubusercontent.com$path",
                cdn + path.replace("1520856670", "456"))) {
            assertFalse(bookRedirect(root.resolve("001-r1.txt"), URI(bad)))
        }
    }

    @Test fun onlyHttpsDirectoriesOrCatalogLinksCanSelectTheSource() {
        val base = "https://example.org/chapters/"
        for (address in listOf(base, base + "reader.json", base.dropLast(1))) {
            assertEquals(base, catalogBase(address).toString())
        }
        for (address in listOf("http://example.org", "https:///no-host", "https://user@example.org",
                base + "?secret", base + "#section", base + "../private", "file:///tmp")) {
            assertThrows(IllegalArgumentException::class.java) { catalogBase(address) }
        }
    }
}
