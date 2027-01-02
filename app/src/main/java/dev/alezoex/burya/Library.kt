package dev.alezoex.burya

import android.content.Context
import java.io.IOException

/** Blocking API for the reader's worker thread. Never contact the network during load(). */
internal class Library(context: Context) {
    private val assets = context.applicationContext.assets
    private val store = BookStore(context.noBackupFilesDir.resolve("reader"), { assets.open(it) })
    private val source = BuildConfig.CATALOG_BASE.takeIf { it.isNotBlank() }?.let { BookSource(catalogBase(it)) }
    val configured: Boolean get() = source != null

    fun load(): Book? = store.load()

    fun read(chapter: ChapterInfo): Chapter? = store.read(chapter)

    fun refresh(current: Book?): Book {
        val remote = source ?: throw IOException("Не задан источник глав")
        return store.refresh(current, remote::open)
    }
}
