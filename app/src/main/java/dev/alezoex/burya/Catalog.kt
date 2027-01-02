package dev.alezoex.burya

import org.json.JSONObject
import java.io.File

private fun BookFile.sameContent(other: BookFile) =
    name == other.name && sha == other.sha && size == other.size

internal fun Chapter.retainedFiles(offered: Chapter) =
    files.filter { file -> file.available && offered.files.none(file::sameContent) }

private fun parseCatalog(json: JSONObject, directory: File): Book {
    require(json.getString("format") == "burya-1")
    val list = json.getJSONArray("chapters")
    require(list.length() in 1..999)
    val chapters = List(list.length()) { index ->
        val item = list.getJSONObject(index)
        val number = index + 1
        require(item.get("number") == number)
        val id = number.toString().padStart(3, '0')
        fun asset(prefix: String, ext: String): BookFile {
            val sha = item.getString(prefix + "Sha256")
            require(item.getString(prefix + "Key") == sha.take(16))
            val name = "$id.$ext"
            return BookFile(name, item.getLong(prefix + "Bytes"), sha, directory.resolve(name))
        }
        val title = item.getString("title").trim()
        require(title.length in 1..200)
        val duration = item.getLong("durationMs")
        val audio = if (duration == 0L) {
            require(item.getLong("audioBytes") == 0L && item.getString("audioKey").isEmpty() &&
                item.getString("audioSha256").isEmpty())
            null
        } else {
            when (item.optString("audioFormat", "wav")) {
                "wav" -> asset("audio", "wav").also { require(duration in 1..it.size / 48 + 1) }
                "mp3" -> asset("audio", "mp3").also { require(duration in 1..it.size) }
                else -> throw IllegalArgumentException()
            }
        }
        Chapter(number, title, duration, asset("text", "txt"), audio)
    }
    fun label(key: String): String {
        if (!json.has(key)) return ""
        val value = json.get(key)
        require(value is String)
        return value.trim().also { require(it.length in 1..200) }
    }
    return Book(label("title"), label("author"), json.getString("edition"),
        json.getString("description"), json.getString("voice"), chapters)
}

/** Keep current server metadata alongside the local view while previous editions are on disk. */
internal class Catalog private constructor(
    val book: Book,
    private val latest: JSONObject,
    private val visible: JSONObject,
) {
    val hasOverrides get() = latest !== visible

    fun save(directory: File) {
        val index = if (hasOverrides) JSONObject()
            .put("format", "burya-local-1").put("latest", latest).put("visible", visible)
        else latest
        val bytes = index.toString().toByteArray()
        require(bytes.size <= LOCAL_INDEX_LIMIT)
        val tmp = directory.resolve("book.json.part")
        try {
            tmp.outputStream().use { it.write(bytes); it.fd.sync() }
            check(tmp.renameTo(directory.resolve("book.json")))
        } finally {
            tmp.delete()
        }
    }

    fun afterRemoval(dir: File) = merge(latest, dir, this)

    companion object {
        private const val LOCAL_INDEX_LIMIT = INDEX_LIMIT * 3

        fun load(index: File): Catalog {
            require(index.length() in 1..LOCAL_INDEX_LIMIT.toLong())
            val data = JSONObject(index.readText())
            val dir = requireNotNull(index.parentFile)
            if (data.getString("format") != "burya-local-1") return merge(data, dir, null)
            val latest = data.getJSONObject("latest")
            val local = data.getJSONObject("visible")
            val saved = Catalog(parseCatalog(local, dir), latest, local)
            // A process may have been killed between deleting a file and updating the index.
            return saved.afterRemoval(dir).also { it.save(dir) }
        }

        fun read(bytes: ByteArray, dir: File, previous: Catalog?): Catalog {
            require(bytes.size <= INDEX_LIMIT)
            return merge(JSONObject(bytes.toString(Charsets.UTF_8)), dir, previous)
        }

        private fun merge(latest: JSONObject, dir: File, previous: Catalog?): Catalog {
            val offered = parseCatalog(latest, dir)
            if (previous == null) return Catalog(offered, latest, latest)
            val visible = JSONObject(latest.toString())
            val entries = visible.getJSONArray("chapters")
            val original = previous.visible.getJSONArray("chapters")
            var changed = false
            val lastLocal = previous.book.chapters.indexOfLast { chapter -> chapter.files.any { it.available } }
            for ((index, old) in previous.book.chapters.withIndex()) {
                val before = original.getJSONObject(index)
                val new = offered.chapters.getOrNull(index)
                if (new == null) {
                    if (index <= lastLocal) {
                        entries.put(before)
                        changed = true
                    }
                    continue
                }
                val after = entries.getJSONObject(index)
                for (file in old.retainedFiles(new)) {
                    val prefix = if (file.type == EditionFile.TEXT) "text" else "audio"
                    for (suffix in listOf("Bytes", "Key", "Sha256")) {
                        after.put(prefix + suffix, before.get(prefix + suffix))
                    }
                    if (prefix == "audio") {
                        after.put("durationMs", old.durationMs)
                        after.put("audioFormat", file.name.substringAfterLast('.'))
                    }
                    changed = true
                }
            }
            val selected = if (changed) parseCatalog(visible, dir) else offered
            // Active readers and the player protect these shared objects from cache eviction.
            val chapters = selected.chapters.mapIndexed { index, chapter ->
                val old = previous.book.chapters.getOrNull(index) ?: return@mapIndexed chapter
                fun reuse(file: BookFile) = old.files.firstOrNull(file::sameContent) ?: file
                chapter.copy(text = reuse(chapter.text), audio = chapter.audio?.let(::reuse))
            }
            val next = selected.copy(chapters = chapters)
            val book = if (previous.book == next) previous.book else next
            return Catalog(book, latest, if (changed) visible else latest)
        }
    }
}
