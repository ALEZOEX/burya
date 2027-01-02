package dev.alezoex.burya

import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BookStoreTest {
    @get:Rule val temp = TemporaryFolder()
    private val dir get() = temp.root.resolve("reader")
    private val original = "Первый текст.\n".toByteArray()
    private val changed = "Новый текст.\n".toByteArray()
    private val second = "Продолжение.\n".toByteArray()
    private val first = entry(1, original)
    private val next = entry(2, second)
    private val edit = entry(1, changed, "001-r3.txt")
    private val bundled = mapOf(INDEX_NAME to byteArrayOf(1), "001.txt" to original)
    private val requests = mutableListOf<String>()

    // Stand in for Android's JSONObject in plain JVM tests. Each byte selects a validated manifest.
    private fun store(files: Map<String, ByteArray> = emptyMap()) = BookStore(dir,
        assets = { files[it]?.inputStream() ?: throw FileNotFoundException() },
        decode = { data ->
            val rev = data.single().toInt()
            val entries = when (rev) {
                1 -> listOf(first)
                2 -> listOf(first, next)
                3 -> listOf(edit, next)
                4 -> listOf(first)
                else -> throw IllegalArgumentException()
            }
            Catalog("Тест", "Автор", rev, entries)
        })

    private fun server(revision: Byte, files: Map<String, ByteArray> = emptyMap()) = { name: String ->
        requests += name
        if (name == INDEX_NAME) byteArrayOf(revision).inputStream()
        else files[name]?.inputStream() ?: throw IOException("offline")
    }

    @Test fun onlyChangedTextsAreFetchedAndPackagedChaptersStayInTheApk() {
        val store = store(bundled)
        val one = requireNotNull(store.load())
        val two = store.refresh(one, server(2, mapOf(next.file to second)))
        assertEquals(listOf(INDEX_NAME, next.file), requests)
        assertEquals(setOf(INDEX_NAME, "${next.sha}.txt"), dir.list()!!.toSet())
        assertEquals(two, store(bundled).load())
        requests.clear()
        val three = store.refresh(two, server(3, mapOf(edit.file to changed)))
        assertEquals(listOf(INDEX_NAME, edit.file), requests)
        assertEquals(three, store().load())
        assertEquals(two.chapter(2), three.chapter(2))
        assertNotEquals(two.chapter(1).textKey, three.chapter(1).textKey)
        assertEquals(3, dir.list()!!.size)
    }

    @Test fun firstOfflineLaunchCleansLegacyDuplicatesAndInterruptedDownloads() {
        val saved = store().refresh(null, server(2, mapOf(first.file to original, next.file to second)))
        dir.resolve("incoming.part").writeText("incomplete")
        dir.resolve("a".repeat(64) + ".txt").writeText("obsolete")
        dir.resolve("notes.txt").writeText("keep")
        assertEquals(saved, store(bundled).load())
        assertEquals(setOf(INDEX_NAME, "${next.sha}.txt", "notes.txt"), dir.list()!!.toSet())
        assertEquals(saved, store(bundled).load())
    }

    @Test fun cleanupNeverFollowsALinkToAnotherDirectory() {
        val outside = temp.newFolder("other")
        val note = outside.resolve("a".repeat(64) + ".txt")
        note.writeText("keep")
        Files.createSymbolicLink(dir.toPath(), outside.toPath())
        val storage = store(bundled)
        assertEquals(1, storage.load()?.revision)
        assertThrows(IllegalStateException::class.java) { storage.refresh(null, server(1)) }
        assertEquals("keep", note.readText())
    }

    @Test fun aNewPackageCanReplaceTheEntireDownloadedEditionWithoutAConnection() {
        val saved = store().refresh(null, server(2, mapOf(first.file to original, next.file to second)))
        val updated = bundled + mapOf(INDEX_NAME to byteArrayOf(2), next.file to second)
        assertEquals(saved, store(updated).load())
        assertTrue(dir.list().isNullOrEmpty())
        assertEquals(saved, store(updated).load())
    }

    @Test fun aBadPackagedChapterCannotCauseDeletionOfTheOnlyGoodCopy() {
        val two = store().refresh(null, server(2, mapOf(first.file to original, next.file to second)))
        val damaged = bundled + (first.file to original.reversedArray())
        assertEquals(two, store(damaged).load())
        assertArrayEquals(original, dir.resolve("${first.sha}.txt").readBytes())
        assertEquals(two, store().load())
    }

    @Test fun aFailedRefreshPreservesTheCurrentEditionIncludingPackagedContent() {
        val storage = store(bundled)
        val two = storage.refresh(storage.load(), server(2, mapOf(next.file to second)))
        assertThrows(IOException::class.java) { storage.refresh(two, server(3)) }
        assertEquals(two, store(bundled).load())
        assertEquals(setOf(INDEX_NAME, "${next.sha}.txt"), dir.list()!!.toSet())
    }

    @Test fun openPageKeepsItsTextWhileTheIndexAndFilesChange() {
        val storage = store()
        val one = storage.refresh(null, server(1, mapOf(first.file to original)))
        val page = requireNotNull(storage.read(one.chapter(1)))
        val three = storage.refresh(one, server(3, mapOf(edit.file to changed, next.file to second)))
        assertEquals("Первый текст.", page.text)
        assertEquals(page.text.length, one.chapter(1).length)
        assertNull(storage.read(one.chapter(1)))
        assertEquals("Новый текст.", storage.read(three.chapter(1))?.text)
        assertFalse(dir.resolve("${first.sha}.txt").exists())
        assertEquals("Продолжение.", storage.read(three.chapter(2))?.text)
    }

    @Test fun oldIndexCanBeReopenedUsingBothSourcesAndDetectsDamageAfterOpening() {
        val storage = store(bundled)
        storage.refresh(storage.load(), server(2, mapOf(next.file to second)))
        val coldStart = store(bundled)
        val book = requireNotNull(coldStart.load())
        assertEquals("Первый текст.", coldStart.read(book.chapter(1))?.text)
        assertEquals("Продолжение.", coldStart.read(book.chapter(2))?.text)
        dir.resolve("${next.sha}.txt").writeBytes(second.reversedArray())
        assertNull(coldStart.read(book.chapter(2)))
        assertEquals(1, coldStart.load()?.revision)
        val repaired = storage.refresh(coldStart.load(), server(2, mapOf(next.file to second)))
        assertEquals("Продолжение.", storage.read(repaired.chapter(2))?.text)
    }

    @Test fun sameEditionOnlyRedownloadsAFileIfReadingItFailed() {
        val storage = store(bundled)
        val book = storage.refresh(storage.load(), server(2, mapOf(next.file to second)))
        requests.clear()
        assertSame(book, storage.refresh(book, server(2)))
        assertEquals(listOf(INDEX_NAME), requests)
        assertTrue(dir.resolve("${next.sha}.txt").delete())
        assertNull(storage.read(book.chapter(2)))
        requests.clear()
        assertThrows(IOException::class.java) { storage.refresh(book, server(2)) }
        assertEquals("Первый текст.", storage.read(book.chapter(1))?.text)
        requests.clear()
        val repaired = storage.refresh(book, server(2, mapOf(next.file to second)))
        assertEquals(listOf(INDEX_NAME, next.file), requests)
        assertEquals(book, repaired)
        assertEquals("Продолжение.", storage.read(book.chapter(2))?.text)
        assertSame(repaired, storage.refresh(repaired, server(2)))
    }

    @Test fun anInterruptedUpdateCannotPruneFilesNeededToRepairANewerEdition() {
        val store = store(bundled)
        val saved = store.refresh(store.load(), server(3, mapOf(edit.file to changed, next.file to second)))
        val file = dir.resolve("${next.sha}.txt")
        file.writeBytes(second.reversedArray())
        assertEquals(1, store.load()?.revision)
        assertTrue(dir.resolve("${edit.sha}.txt").isFile)
        requests.clear()
        assertEquals(saved, store.refresh(store.load(), server(3, mapOf(next.file to second))))
        assertEquals(listOf(INDEX_NAME, next.file), requests)
    }

    @Test fun missingOrCorruptLastChapterCannotReplaceTheOfflineBook() {
        val store = store()
        val one = store.refresh(null, server(1, mapOf(first.file to original)))
        val saved = dir.list()!!.toSet()
        assertThrows(IOException::class.java) {
            store.refresh(one, server(3, mapOf(edit.file to changed)))
        }
        assertEquals(one, store().load())
        assertEquals(saved, dir.list()!!.toSet())
        assertThrows(IllegalArgumentException::class.java) {
            store.refresh(one, server(3, mapOf(edit.file to changed, next.file to second.reversedArray())))
        }
        assertEquals(one, store().load())
        assertEquals(saved, dir.list()!!.toSet())
    }

    @Test fun aHigherRevisionCannotSilentlyDropChapters() {
        val store = store()
        val two = store.refresh(null, server(2, mapOf(first.file to original, next.file to second)))
        assertThrows(IllegalArgumentException::class.java) { store.refresh(two, server(4)) }
        assertEquals(two, store().load())
    }

    @Test fun staleResponsesAndStaleCallersCannotRollBackAnUpdate() {
        val store = store(bundled)
        val one = requireNotNull(store.load())
        val two = store.refresh(one, server(2, mapOf(next.file to second)))
        requests.clear()
        assertSame(two, store.refresh(two, server(1)))
        assertSame(two, store.refresh(two, server(2)))
        assertEquals(two, store.refresh(one, server(1)))
        assertEquals(two, store.refresh(null, server(1)))
        assertEquals(List(4) { INDEX_NAME }, requests)
        assertEquals(two, store(bundled).load())
    }

    @Test fun aNewerApkWinsAndCorruptStorageFallsBackToCompleteAssets() {
        assertNull(store().load())
        val one = store().refresh(null, server(1, mapOf(first.file to original)))
        val newer = bundled + mapOf(INDEX_NAME to byteArrayOf(2), next.file to second)
        val two = requireNotNull(store(newer).load())
        assertEquals(2, two.revision)
        assertEquals(two, store(newer).refresh(one, server(1)))
        assertEquals(one, store().refresh(null, server(1, mapOf(first.file to original))))
        dir.resolve("${first.sha}.txt").writeBytes(original.reversedArray())
        assertNull(store().load())
        assertEquals(one, store(bundled).load())
        assertNull(store(bundled + (INDEX_NAME to byteArrayOf(2))).load())
    }
}
