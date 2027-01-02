package dev.alezoex.burya

import org.json.JSONObject
import java.nio.ByteBuffer
import java.security.MessageDigest

internal const val INDEX_NAME = "reader.json"
internal const val INDEX_LIMIT = 512 * 1024
internal const val CHAPTER_LIMIT = 4 * 1024 * 1024
internal const val BOOK_LIMIT = 24 * 1024 * 1024
private val chapterName = Regex("""([0-9]{3})(?:-r([1-9][0-9]{0,9}))?\.txt""")
private val digest = Regex("[a-f0-9]{64}")

internal fun chapterNumber(name: String, revision: Int = Int.MAX_VALUE): Int? {
    val match = chapterName.matchEntire(name) ?: return null
    val suffix = match.groups[2]?.value
    if (suffix != null && (suffix.toIntOrNull() ?: return null) > revision) return null
    return match.groupValues[1].toInt().takeIf { it > 0 }
}

private fun ByteArray.utf8() = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(this)).toString()

private fun String.validLabel(): Boolean {
    val label = trim()
    return label.codePointCount(0, label.length) in 1..200 &&
        none { it.isISOControl() || it == '\u2028' || it == '\u2029' }
}

internal data class Entry(
    val number: Int,
    val title: String,
    val file: String,
    val size: Int,
    val sha: String,
) {
    init {
        require(title.validLabel())
        require(size in 1..CHAPTER_LIMIT && digest.matches(sha))
    }

    /** The digest and byte count describe the original file, including its final newline. */
    fun verify(bytes: ByteArray): Chapter {
        require(bytes.size == size)
        val actual = MessageDigest.getInstance("SHA-256").digest(bytes)
        require(actual.indices.all { i ->
            (actual[i].toInt() and 255) == sha.substring(2 * i, 2 * i + 2).toInt(16)
        })
        val text = bytes.utf8().trim()
        require(text.isNotEmpty() && '\u0000' !in text)
        return Chapter(number, title, sha.take(16), text)
    }
}

internal class Catalog(
    val title: String,
    val author: String,
    val revision: Int,
    val entries: List<Entry>,
) {
    init {
        require(title.validLabel() && author.validLabel())
        require(revision > 0 && entries.size in 1..999)
        require(entries.sumOf { it.size.toLong() } <= BOOK_LIMIT)
        entries.forEachIndexed { index, entry ->
            require(entry.number == index + 1 && chapterNumber(entry.file, revision) == entry.number)
        }
    }

    fun book(read: (Entry) -> ByteArray) =
        Book(title, author, revision, entries.map { it.verify(read(it)) })
}

internal fun parseCatalog(bytes: ByteArray): Catalog {
    require(bytes.size in 1..INDEX_LIMIT)
    val root = JSONObject(bytes.utf8())
    fun JSONObject.string(key: String) = requireNotNull(get(key) as? String)
    fun JSONObject.integer(key: String) = requireNotNull(get(key) as? Int)
    require(root.length() == 5 && root.string("format") == "burya-reader-1")
    val rows = root.getJSONArray("chapters")
    require(rows.length() in 1..999)
    val entries = List(rows.length()) { i ->
        val item = rows.getJSONObject(i)
        require(item.length() == 5)
        Entry(item.integer("number"), item.string("title"), item.string("file"),
            item.integer("textBytes"), item.string("textSha256"))
    }
    return Catalog(root.string("title"), root.string("author"),
        root.integer("revision"), entries)
}
