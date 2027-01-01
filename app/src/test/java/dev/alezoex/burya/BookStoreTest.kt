package dev.alezoex.burya

import java.io.InterruptedIOException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BookStoreTest {
    @get:Rule val temp = TemporaryFolder()
    private val sha = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
    private fun file(name: String) = BookFile(name, 3, sha, temp.root.resolve(name))

    @Test fun cachedTextCanBePinnedWithoutReadingTheSourceAgain() {
        val text = file("001.txt")
        text.receive("abc".byteInputStream(), false, 0) {}
        assertFalse(text.saved)
        text.receive("".byteInputStream(), true, 0) { fail("Already present") }
        assertTrue(file("001.txt").saved)
        assertEquals("abc", text.path.readText())
        text.discard()
        assertFalse(file("001.txt").available)
        assertTrue(temp.root.listFiles()!!.isEmpty())
    }

    @Test fun rejectsShortLongCorruptAndMalformedContent() {
        for (body in listOf("ab", "abd", "abcd")) {
            assertThrows(IllegalArgumentException::class.java) {
                file("001.txt").receive(body.byteInputStream(), true, 0) {}
            }
            assertTrue(temp.root.listFiles()!!.isEmpty())
        }
        assertThrows(Exception::class.java) {
            file("001.wav").receive("abc".byteInputStream(), true, 1) {}
        }
        assertTrue(temp.root.listFiles()!!.isEmpty())
    }

    @Test fun cancellationAndStartupOnlyRemoveIncompleteTransfers() {
        val chapter = file("001.txt")
        chapter.receive("abc".byteInputStream(), true, 0) {}
        assertThrows(InterruptedIOException::class.java) {
            file("002.txt").receive("abc".byteInputStream(), true, 0) { throw InterruptedIOException() }
        }
        temp.root.resolve("002.wav.part").writeText("a")
        temp.root.resolve("002.txt.saved").createNewFile()
        temp.root.resolve("other.part").writeText("keep")
        recoverDownloads(temp.root)
        assertEquals(setOf("001.txt", "001.txt.saved", "other.part"), temp.root.list()!!.toSet())
    }

    @Test fun evictionProtectsOpenSavedAndOtherFormats() {
        val active = file("001.txt")
        val temporary = file("002.txt")
        val saved = file("003.txt")
        val sound = file("001.wav")
        sound.path.writeText("abc")
        val audio = file("001.wav")
        for (item in listOf(active, temporary, saved)) {
            item.receive("abc".byteInputStream(), item === saved, 0) {}
        }
        val files = listOf(active, temporary, saved, audio)
        makeRoom(files, EditionFile.TEXT, EditionFile.TEXT.capacity - 3) { setOf(active) }
        assertFalse(temporary.available)
        assertTrue(active.available && audio.available && saved.saved)
        assertThrows(CacheFull::class.java) {
            makeRoom(files, EditionFile.TEXT, EditionFile.TEXT.capacity) { setOf(active) }
        }
        assertTrue(active.available && saved.saved && audio.available)
    }

    @Test fun filenamesAndLengthsStayWithinTheCatalogContract() {
        for (name in listOf("../001.txt", "001.ogg", "01.txt", "001.wav?redirect=1")) {
            assertThrows(IllegalArgumentException::class.java) { file(name) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            BookFile("001.txt", 4 * MIB + 1, sha, temp.root.resolve("001.txt"))
        }
    }
}
