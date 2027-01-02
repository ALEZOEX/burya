package dev.alezoex.burya

import android.content.Context
import android.content.res.Configuration
import androidx.core.content.edit
import kotlin.math.roundToInt

internal const val END = Int.MAX_VALUE

internal fun Book.resumeNumber(last: Int, read: (Int) -> Boolean): Int {
    val start = last.takeIf { it in 1..chapters.size } ?: 1
    return (start..chapters.size).firstOrNull { !read(it) }
        ?: (1 until start).firstOrNull { !read(it) } ?: 1
}

internal fun adjustedPosition(offset: Int, original: Int, length: Int): Int {
    if (offset <= 0 || offset == END) return offset
    if (original <= 0) return offset.coerceAtMost(length)
    return 1 + ((offset - 1).toDouble() / original * length).roundToInt().coerceIn(0, length - 1)
}

/** A read mark belongs to the chapter. The position and typography can change independently. */
internal class Progress(context: Context) {
    private val prefs = context.getSharedPreferences("burya", Context.MODE_PRIVATE)
    private val systemDark = context.resources.configuration.uiMode and
        Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES

    var dark: Boolean
        get() = prefs.getBoolean("dark", systemDark)
        set(value) = prefs.edit { putBoolean("dark", value) }
    var openChapter: Int
        get() = prefs.getInt("open", 0)
        set(value) = prefs.edit { putInt("open", value) }
    val lastRead get() = prefs.getInt("read", 0)
    var fontSize: Int
        get() = prefs.getInt("size", 20).coerceIn(16, 32)
        set(value) = prefs.edit { putInt("size", value.coerceIn(16, 32)) }
    var serif: Boolean
        get() = prefs.getBoolean("serif", true)
        set(value) = prefs.edit { putBoolean("serif", value) }
    var spacing: Int
        get() = prefs.getInt("spacing", 13).coerceIn(10, 18)
        set(value) = prefs.edit { putInt("spacing", value.coerceIn(10, 18)) }

    // Version 0.2 kept a character offset per text hash, including an explicit end sentinel.
    fun migrate(book: Book) {
        if (prefs.getBoolean("migrated", false)) return
        val old = prefs.all
        prefs.edit {
            for (chapter in book.chapters) {
                val n = chapter.number
                val prefix = "char.$n."
                val position = old[prefix + chapter.textKey] as? Int
                    ?: old.filterKeys { it.startsWith(prefix) }.values.singleOrNull() as? Int
                    ?: continue
                putInt("place.$n", position)
                if (position == END) putBoolean("done.$n", true)
            }
            putBoolean("migrated", true)
        }
    }

    fun anchor(chapter: Chapter): Int {
        val n = chapter.number
        val position = prefs.getInt("place.$n", 0)
        return adjustedPosition(position, prefs.getInt("length.$n", 0), chapter.text.length)
    }

    fun saveReading(chapter: Chapter, offset: Int) = prefs.edit {
        putInt("read", chapter.number)
        putInt("place.${chapter.number}", offset)
        putInt("length.${chapter.number}", chapter.text.length)
    }

    fun isRead(number: Int) = prefs.getBoolean("done.$number", false)

    fun mark(number: Int, read: Boolean) = prefs.edit { putBoolean("done.$number", read) }
}
