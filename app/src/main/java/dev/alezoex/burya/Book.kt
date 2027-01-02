package dev.alezoex.burya

data class Chapter(
    val number: Int,
    val title: String,
    val textKey: String,
    val text: String,
)

/** A table-of-contents row never retains the chapter's text. */
internal data class ChapterInfo(val entry: Entry, val length: Int) {
    val number get() = entry.number
    val title get() = entry.title
    val textKey get() = entry.sha.take(16)
}

internal data class Book(
    val title: String,
    val author: String,
    val revision: Int,
    val chapters: List<ChapterInfo>,
) {
    fun chapter(number: Int): ChapterInfo = chapters.getOrNull(number - 1) ?: chapters.first()
}
