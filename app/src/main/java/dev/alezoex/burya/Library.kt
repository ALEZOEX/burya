package dev.alezoex.burya

import android.content.Context
import java.io.IOException

/** Blocking API for the reader's worker thread. Never contact the network during load(). */
internal class Library(context: Context) {
    private val assets = context.applicationContext.assets
    private val store = BookStore(context.noBackupFilesDir.resolve("reader"), { assets.open(it) })
    private val base = BuildConfig.CATALOG_BASE.takeIf { it.isNotBlank() }?.let(::catalogBase)
    val configured: Boolean get() = base != null

    fun load(): Book? = store.load()

    fun read(chapter: ChapterInfo): Chapter? = store.read(chapter)

    fun refresh(current: Book?, connect: HttpsOpener): Book {
        val remote = BookSource(base ?: throw IOException("Не задан источник глав"), connect)
        return store.refresh(current, remote::open)
    }
}
