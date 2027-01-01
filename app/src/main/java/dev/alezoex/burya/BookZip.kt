package dev.alezoex.burya

import java.io.File
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream

/** Recover an interrupted, same-filesystem directory swap. Only these private names are owned here. */
internal fun recoverBook(root: File): File {
    val current = root.resolve("book-1")
    val previous = root.resolve("book-previous")
    if (previous.isDirectory) {
        if (current.exists()) previous.deleteRecursively() else check(previous.renameTo(current))
    }
    root.resolve("book-incoming").deleteRecursively()
    return current
}

/** Streaming ZIP_STORED. Paths always come from generated chapter IDs, never from ZIP entry names. */
internal fun importBook(
    root: File, previous: Book, input: InputStream,
    parse: (ByteArray, File) -> Book,
    report: (Transfer) -> Unit,
): Book {
    val current = recoverBook(root)
    val incoming = root.resolve("book-incoming")
    val backup = root.resolve("book-previous")
    check(incoming.mkdir() && !backup.exists())
    try {
        ZipInputStream(input.buffered()).use { zip ->
            val index = requireNotNull(zip.nextEntry)
            require(index.name == "book.json" && index.method == ZipEntry.STORED)
            require(index.size in 1..INDEX_LIMIT.toLong())
            val data = with(UpdateSource) { zip.readNBytesLimited(INDEX_LIMIT) }
            require(data.size.toLong() == index.size)
            val staged = parse(data, incoming)
            val pending = staged.chapters.flatMap { c -> c.files.map { it.name to (c to it) } }.toMap().toMutableMap()
            val total = pending.values.sumOf { it.second.size }
            require(total <= 2_048 * MIB)
            var completed = 0L
            fun verify(chapter: Chapter, file: BookFile, bytes: InputStream) {
                file.receive(bytes, true, chapter.durationMs) { done ->
                    report(Transfer(chapter.number, file.name, completed + done, total))
                }
                completed += file.size
            }
            while (true) {
                val entry = zip.nextEntry ?: break
                val (chapter, file) = requireNotNull(pending.remove(entry.name))
                require(entry.method == ZipEntry.STORED && entry.size == file.size)
                verify(chapter, file, zip)
            }
            // A later local bundle may omit previously downloaded, unchanged files.
            require(completed > 0L)
            val existing = previous.files.filter { it.available }.associateBy { it.name }
            for ((chapter, file) in pending.values) {
                val old = requireNotNull(existing[file.name])
                require(old.sha == file.sha && old.size == file.size)
                old.path.inputStream().use { verify(chapter, file, it) }
            }
            incoming.resolve("book.json").writeBytes(data)
            val verified = parse(data, incoming)
            require(verified.files.all { it.saved })
            if (current.exists()) check(current.renameTo(backup))
            if (!incoming.renameTo(current)) {
                check(backup.renameTo(current))
                throw java.io.IOException()
            }
            val result = parse(data, current)
            backup.deleteRecursively()
            return result
        }
    } finally {
        incoming.deleteRecursively()
    }
}

internal fun Book.includesExisting(old: Book): Boolean {
    val offered = files.associateBy { it.name }
    return chapters.size >= old.chapters.size && old.files.all {
        val candidate = offered[it.name]
        candidate?.sha == it.sha && candidate.size == it.size
    }
}
