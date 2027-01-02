package dev.alezoex.burya

import java.io.IOException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ChapterStreamTest {
    @get:Rule val temp = TemporaryFolder()
    private val sha = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
    private val name = "001.mp3"

    @Test fun onlyHttpsDirectoriesOrCatalogLinksCanSelectAnOrigin() {
        val root = "https://example.org/chapters/"
        for (address in listOf(root, root + "book.json", root.dropLast(1))) {
            assertEquals(root, catalogBase(address).toString())
        }
        for (address in listOf("http://example.org", "https:///no-host", "https://user@example.org",
                root + "?secret", root + "#section", root + "../private", "file:///tmp")) {
            assertThrows(IllegalArgumentException::class.java) { catalogBase(address) }
        }
    }

    @Test fun existingAudioSurvivesARefreshUntilExplicitRemoval() {
        val text = BookFile("001.txt", 3, sha, temp.root.resolve("001.txt"))
        val wav = temp.root.resolve("001.wav").apply { writeText("abc") }
        val audio = BookFile(wav.name, 3, sha, wav)
        audio.persist()
        val old = Chapter(1, "Test", 60_000, text, audio)
        val mp3 = BookFile(name, 2000, "f".repeat(64), temp.root.resolve(name))
        val fresh = old.copy(durationMs = 120, audio = mp3)
        assertEquals(listOf(audio), old.retainedFiles(fresh))
        assertTrue(old.retainedFiles(old).isEmpty())
        audio.discard()
        assertTrue(old.retainedFiles(fresh).isEmpty())
    }

    @Test fun seekRequiresAnExactOpenEndedRange() {
        assertTrue(validRange("bytes 51-99/100", 51, 100))
        for (value in listOf(null, "bytes 0-99/100", "bytes 51-98/100", "bytes 51-99/101")) {
            assertFalse(validRange(value, 51, 100))
        }
    }

    @Test fun readWhileDownloadingFollowsTheSameFileThroughRename() {
        val file = BookFile(name, 3, sha, temp.root.resolve(name))
        val live = LiveDownload(file)
        // Use text for the actual commit so that format validation also runs.
        val text = BookFile("001.txt", 3, sha, temp.root.resolve("001.txt"))
        val follower = LiveDownload(text)
        var input: java.io.InputStream? = null
        text.receive("abc".byteInputStream(), false, 0) {
            follower.advance(it)
            input = follower.open(1)
            assertFalse(text.available)
            assertEquals('b'.code, input!!.read())
        }
        follower.finish()
        input!!.use {
            assertEquals('c'.code, it.read())
            assertEquals(-1, it.read())
        }
        assertNull(live.open(2))
        live.finish()
        assertThrows(IOException::class.java) { live.open(0) }
    }

    @Test fun uncachedTextChecksSizeAndDigestWithoutWritingADiskCopy() {
        val text = BookFile("001.txt", 3, sha, temp.root.resolve("001.txt"))
        assertEquals("abc", text.transientText("abc".byteInputStream()))
        for (body in listOf("ab", "abd", "abcd")) {
            assertThrows(IllegalArgumentException::class.java) { text.transientText(body.byteInputStream()) }
        }
        assertTrue(temp.root.list()!!.isEmpty())
    }

    @Test fun cbrAudioAllowsId3AndEncoderDelayButRejectsWrongDurationAndBrokenFrames() {
        val path = temp.root.resolve(name)
        val frame = ByteArray(192)
        byteArrayOf(-1, -5, 0x54, -64).copyInto(frame)
        path.outputStream().use { out ->
            out.write(byteArrayOf(73, 68, 51, 4, 0, 0, 0, 0, 0, 3, 1, 2, 3))
            repeat(43) { out.write(frame) }
        }
        checkMp3(path, 1000)
        assertThrows(IllegalArgumentException::class.java) { checkMp3(path, 200) }
        path.appendBytes(ByteArray(192))
        assertThrows(IllegalArgumentException::class.java) { checkMp3(path, 1000) }
    }
}
