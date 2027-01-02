package dev.alezoex.burya

data class Chapter(
    val number: Int,
    val title: String,
    val textKey: String,
    val text: String,
)

data class Book(
    val title: String,
    val author: String,
    val revision: Int,
    val chapters: List<Chapter>,
) {
    fun chapter(number: Int): Chapter = chapters.getOrNull(number - 1) ?: chapters.first()
}
