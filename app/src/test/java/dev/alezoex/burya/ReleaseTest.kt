package dev.alezoex.burya

import java.net.URI
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ReleaseTest {
    @get:Rule val temp = TemporaryFolder()
    private val hash = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
    private val offer = Release(2, 3, hash)
    private val cache get() = UpdateCache(temp.root.resolve("updates"))

    @Test fun onlyCanonicalAndroidTagsAreAccepted() {
        assertEquals(2, Release.parseCode("android-v2"))
        for (tag in listOf("android-v02", "android-v-1", "android-v0", "android-v2-beta",
            "android-v2147483648", "v2", "2", "../android-v2")) {
            assertThrows(IllegalArgumentException::class.java) { Release.parseCode(tag) }
        }
    }

    @Test fun cleanupDoesNotFollowASymlinkedUpdateDirectory() {
        val external = temp.newFolder("other")
        val file = external.resolve(offer.filename)
        file.writeText("abc")
        Files.createSymbolicLink(cache.dir.toPath(), external.toPath())
        cache.discard(offer)
        assertNull(cache.clean(2))
        assertEquals("abc", file.readText())
    }

    @Test fun redirectsAreLimitedToTheGitHubReleaseCdn() {
        val host = "release-assets.githubusercontent.com"
        val path = "/github-production-release-asset/123/abc?sig=short"
        assertTrue(trustedRedirect(URI("https://$host$path")))
        for (origin in listOf("http://$host", "https://$host.evil.test", "https://evil@$host",
            "https://$host:8080", "https://$host@evil.test")) {
            assertFalse(trustedRedirect(URI(origin + path)))
        }
        assertFalse(trustedRedirect(URI("https://$host/elsewhere")))
    }

    @Test fun intervalHandlesClockRollback() {
        assertTrue(checkDue(50, 0))
        assertTrue(checkDue(49, 50))
        assertFalse(checkDue(86_400_049, 50))
        assertTrue(checkDue(86_400_050, 50))
    }

    @Test fun interruptedCorruptAndRejectedDownloadsCannotBecomeInstallable() {
        for (value in listOf("", "ab", "abcd", "abd")) {
            assertThrows(IllegalArgumentException::class.java) {
                cache.receive(offer, value.byteInputStream()) { fail("Rejected before verification") }
            }
            assertTrue(cache.dir.listFiles()!!.isEmpty())
        }
        assertThrows(IllegalArgumentException::class.java) {
            cache.receive(offer, "abc".byteInputStream()) { throw IllegalArgumentException() }
        }
        assertTrue(cache.dir.listFiles()!!.isEmpty())
    }

    @Test fun cleanupRemovesConsumedAndOrphanFilesButKeepsACancelledUpdate() {
        val file = cache.receive(offer, "abc".byteInputStream()) { assertEquals("abc", it.readText()) }
        val external = temp.newFile("other.apk")
        external.writeText("abc")
        Files.createSymbolicLink(cache.dir.resolve("old.apk").toPath(), external.toPath())
        cache.dir.resolve("download.part.apk").writeText("ab")
        cache.dir.resolve(offer.copy(code = 3).filename).writeText("a")
        assertEquals(offer, cache.clean(1))
        assertEquals(listOf(file), cache.dir.listFiles()!!.toList())
        assertEquals("abc", external.readText())
        assertNull(cache.clean(2))
        assertTrue(cache.dir.listFiles()!!.isEmpty())
    }

    @Test fun supersededFileAndWrongDigestCannotBeReused() {
        cache.receive(offer, "abc".byteInputStream()) {}
        assertNull(cache.clean(1, offer.copy(code = 3)))
        assertTrue(cache.dir.listFiles()!!.isEmpty())
        assertNull(Release.fromName("../" + offer.filename))
        assertNull(Release.fromName(offer.filename + ".part"))
        assertThrows(IllegalArgumentException::class.java) { offer.copy(size = MAX_APK + 1) }
    }
}
