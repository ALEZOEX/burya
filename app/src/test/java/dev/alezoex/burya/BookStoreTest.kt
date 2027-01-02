package dev.alezoex.burya

import java.io.FileNotFoundException
import java.io.IOException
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

    @Test fun onlyChangedTextsAreFetchedAndTheSavedBookIsSelfContained() {
        val store = store(bundled)
        val one = requireNotNull(store.load())
        val two = store.refresh(one, server(2, mapOf(next.file to second)))
        assertEquals(listOf(INDEX_NAME, next.file), requests)
        assertEquals(two, store().load())
        requests.clear()
        val three = store.refresh(two, server(3, mapOf(edit.file to changed)))
        assertEquals(listOf(INDEX_NAME, edit.file), requests)
        assertEquals(three, store().load())
        assertEquals(two.chapter(2), three.chapter(2))
        assertNotEquals(two.chapter(1).textKey, three.chapter(1).textKey)
        assertEquals(3, dir.list()!!.size)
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
        val store = store(bundled)
        val two = store.refresh(store.load(), server(2, mapOf(next.file to second)))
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
        assertEquals(two, store().load())
    }

    @Test fun aNewerApkWinsAndCorruptStorageFallsBackToCompleteAssets() {
        assertNull(store().load())
        val one = store().refresh(null, server(1, mapOf(first.file to original)))
        val newer = bundled + mapOf(INDEX_NAME to byteArrayOf(2), next.file to second)
        val two = requireNotNull(store(newer).load())
        assertEquals(2, two.revision)
        assertEquals(two, store(newer).refresh(one, server(1)))
        dir.resolve("${first.sha}.txt").writeBytes(original.reversedArray())
        assertNull(store().load())
        assertEquals(one, store(bundled).load())
        assertNull(store(bundled + (INDEX_NAME to byteArrayOf(2))).load())
    }
}
