package dev.alezoex.burya

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import org.json.JSONException

private typealias OpenFile = (String) -> InputStream
private val contentFile = Regex("[0-9a-f]{64}\\.txt")

private fun InputStream.indexBytes() = use {
    with(UpdateSource) { readNBytesLimited(INDEX_LIMIT) }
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

/** The current index references immutable APK assets and only the extra files on disk. */
internal class BookStore(
    private val directory: File,
    private val assets: OpenFile,
    private val decode: (ByteArray) -> Catalog = ::parseCatalog,
) {
    private val index = directory.resolve(INDEX_NAME)
    private val partial = directory.resolve("incoming.part")
    private fun content(entry: Entry) = directory.resolve("${entry.sha}.txt")
    @Volatile private var unreadable: Entry? = null

    private val bundle by lazy { local { decode(assets(INDEX_NAME).indexBytes()) } }
    private val packaged by lazy { bundle?.entries?.associateBy(Entry::sha).orEmpty() }
    private fun installed() = local { decode(Files.newInputStream(index.toPath(), NOFOLLOW_LINKS).indexBytes()) }
    private fun copies(saved: Catalog?) =
        listOfNotNull(bundle, saved).sortedByDescending { it.revision }

    private fun asset(entry: Entry, buffer: ChapterBuffer): CharSequence? =
        packaged[entry.sha]?.let { old -> local { buffer.read(entry, assets(old.file)) } }

    /** Opening an already available chapter must never wait for network I/O. */
    fun read(info: ChapterInfo): Chapter? {
        val buffer = ChapterBuffer()
        val entry = info.entry
        val text = asset(entry, buffer)
            ?: local {
                require(!Files.isSymbolicLink(directory.toPath()))
                buffer.read(entry, Files.newInputStream(content(entry).toPath(), NOFOLLOW_LINKS))
            }
        if (text == null) {
            unreadable = entry
            return null
        }
        return Chapter(info.number, info.title, info.textKey, text.toString())
    }

    private fun prepare(
        catalog: Catalog,
        keep: MutableSet<String>,
        allowDisk: Boolean = true,
        missing: ((Entry, ChapterBuffer) -> Int)? = null,
    ): Book {
        val buffer = ChapterBuffer()
        val chapters = catalog.entries.map { entry ->
            val length = asset(entry, buffer)?.length ?: run {
                if (!allowDisk) throw IOException("Missing asset ${entry.number}")
                val file = content(entry)
                keep += file.name
                local { buffer.read(entry, Files.newInputStream(file.toPath(), NOFOLLOW_LINKS)).length }
                    ?: missing?.invoke(entry, buffer)
                    ?: throw IOException("Missing chapter ${entry.number}")
            }
            ChapterInfo(entry, length)
        }
        return Book(catalog.title, catalog.author, catalog.revision, chapters)
    }

    /** Only prune our own digest files after checking every replacement, including APK bytes. */
    private fun prune(keep: Set<String>) {
        directory.listFiles()?.forEach { file ->
            if (file.name !in keep && contentFile.matches(file.name) &&
                Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) file.delete()
        }
    }

    fun load(): Book? = synchronized(lock) {
        val allowDisk = Files.isDirectory(directory.toPath(), NOFOLLOW_LINKS)
        if (allowDisk) partial.delete()
        val saved = if (allowDisk) installed() else null
        val candidates = copies(saved)
        candidates.firstNotNullOfOrNull { catalog ->
            val keep = mutableSetOf<String>()
            val verified = local { prepare(catalog, keep, allowDisk) } ?: return@firstNotNullOfOrNull null
            // Preserve a damaged newer edition for a later repair when only the fallback opens.
            if (allowDisk && catalog === candidates.first() && (saved != null || !index.exists())) {
                if (catalog === bundle && keep.isEmpty()) index.delete()
                prune(keep)
                if (keep.isEmpty()) directory.delete() // Only succeeds when empty.
            }
            verified
        }
    }

    fun refresh(current: Book?, remote: OpenFile): Book = synchronized(lock) {
        check(!Files.isSymbolicLink(directory.toPath()))
        val bytes = remote(INDEX_NAME).indexBytes()
        val next = decode(bytes)
        val copies = copies(installed())
        for (copy in copies) {
            if (copy.revision <= (current?.revision ?: 0)) break
            if (copy.revision < next.revision) break
            local { prepare(copy, mutableSetOf()) }?.let { return it }
        }
        if (current != null && next.revision <= current.revision) {
            val failed = unreadable
            if (next.revision < current.revision || failed == null ||
                current.chapters.getOrNull(failed.number - 1)?.entry != failed) return current
            // A file disappeared after opening the index. Only repair the exact same edition.
            require(current.title == next.title && current.author == next.author &&
                current.chapters.map { it.entry } == next.entries)
        }
        val previousCount = maxOf(current?.chapters?.size ?: 0, copies.firstOrNull()?.entries?.size ?: 0)
        require(next.entries.size >= previousCount)

        check(directory.isDirectory || directory.mkdirs())
        val added = mutableListOf<File>()
        val keep = mutableSetOf<String>()
        try {
            val book = prepare(next, keep) { entry, buffer ->
                val length = buffer.read(entry, remote(entry.file)).length
                val target = content(entry)
                if (!target.exists()) added += target
                replace(target, buffer::writeTo)
                length
            }
            replace(index) { it.write(bytes) }
            unreadable = null
            added.clear()
            prune(keep)
            book
        } finally {
            // Interrupted downloads can never remove a file referenced by the previous index.
            added.forEach { it.delete() }
        }
    }

    private fun replace(target: File, write: (OutputStream) -> Unit) {
        check(!Files.isSymbolicLink(partial.toPath()))
        try {
            partial.outputStream().use {
                write(it)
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
