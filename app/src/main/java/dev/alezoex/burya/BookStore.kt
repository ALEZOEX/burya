package dev.alezoex.burya

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import org.json.JSONException

private typealias OpenFile = (String) -> InputStream
private val contentFile = Regex("[0-9a-f]{64}\\.txt")

private fun InputStream.limited(limit: Int) = use {
    with(UpdateSource) { readNBytesLimited(limit) }
}

/** A broken local copy must not prevent fallback to the bundled book. */
private inline fun <T> local(block: () -> T): T? = try {
    block()
} catch (_: IOException) {
    null
} catch (_: IllegalArgumentException) {
    null
} catch (_: JSONException) {
    null
}

/** Names are derived from digests. The single atomic index replacement commits a whole book. */
internal class BookStore(
    private val directory: File,
    private val assets: OpenFile,
    private val decode: (ByteArray) -> Catalog = ::parseCatalog,
) {
    private val index = directory.resolve(INDEX_NAME)
    private fun content(entry: Entry) = directory.resolve("${entry.sha}.txt")

    private data class Copy(val catalog: Catalog, val open: (Entry) -> InputStream) {
        fun read() = catalog.book { entry -> open(entry).limited(entry.size) }
    }

    private fun installed(): Copy? = local {
        val catalog = decode(index.inputStream().limited(INDEX_LIMIT))
        Copy(catalog) { content(it).inputStream() }
    }

    private fun bundled(): Copy? = local {
        val catalog = decode(assets(INDEX_NAME).limited(INDEX_LIMIT))
        Copy(catalog) { assets(it.file) }
    }

    private fun copies(bundle: Copy?) =
        listOfNotNull(installed(), bundle).sortedByDescending { it.catalog.revision }

    fun load(): Book? = synchronized(lock) {
        copies(bundled()).firstNotNullOfOrNull { copy -> local { copy.read() } }
    }

    fun refresh(current: Book?, remote: OpenFile): Book = synchronized(lock) {
        val bytes = remote(INDEX_NAME).limited(INDEX_LIMIT)
        val next = decode(bytes)
        val bundle = bundled()
        val copies = copies(bundle)
        // Another reader or a newer APK may already have installed a more recent edition.
        for (copy in copies) {
            if (copy.catalog.revision <= (current?.revision ?: 0)) break
            if (copy.catalog.revision < next.revision) break
            local { copy.read() }?.let { return it }
        }
        if (current != null && next.revision <= current.revision) return current

        val previousCount = maxOf(current?.chapters?.size ?: 0, copies.firstOrNull()?.catalog?.entries?.size ?: 0)
        require(next.entries.size >= previousCount)

        check(directory.isDirectory || directory.mkdirs())
        val packaged = bundle?.catalog?.entries?.associateBy(Entry::sha).orEmpty()
        val added = mutableListOf<File>()
        try {
            val chapters = next.entries.map { entry ->
                val target = content(entry)
                if (target.isFile) {
                    local { entry.verify(target.inputStream().limited(entry.size)) }?.let { return@map it }
                }
                val existing = packaged[entry.sha]?.let { old ->
                    local {
                        val raw = assets(old.file).limited(entry.size)
                        raw to entry.verify(raw)
                    }
                }
                val (raw, chapter) = existing ?: remote(entry.file).limited(entry.size).let {
                    it to entry.verify(it)
                }
                if (!target.exists()) added += target
                replace(target, raw)
                chapter
            }
            replace(index, bytes)
            added.clear()
            val active = next.entries.mapTo(mutableSetOf()) { content(it).name }
            directory.listFiles()?.filter { contentFile.matches(it.name) && it.name !in active }
                ?.forEach { it.delete() }
            Book(next.title, next.author, next.revision, chapters)
        } finally {
            // Interrupted downloads can never remove a file referenced by the previous index.
            added.forEach { it.delete() }
        }
    }

    private fun replace(target: File, bytes: ByteArray) {
        val partial = directory.resolve("incoming.part")
        try {
            partial.outputStream().use {
                it.write(bytes)
                it.fd.sync()
            }
            Files.move(partial.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            partial.delete()
        }
    }

    private companion object {
        val lock = Any()
    }
}
