package dev.alezoex.burya

import java.io.File
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.MessageDigest

internal const val MIB = 1024L * 1024
internal const val INDEX_LIMIT = 512 * 1024
internal val assetName = Regex("""[0-9]{3}\.(txt|wav|mp3)""")

enum class EditionFile(val limit: Long, val capacity: Long) {
    TEXT(4 * MIB, 8 * MIB),
    AUDIO(512 * MIB, 128 * MIB)
}

/** Files keep the same path when promoted from temporary to saved, even during playback. */
class BookFile(
    val name: String,
    val size: Long,
    val sha: String,
    val path: File,
) {
    val type = if (name.endsWith(".txt")) EditionFile.TEXT else EditionFile.AUDIO
    init {
        require(assetName.matches(name) && size in 1..type.limit && sha.matches(Regex("[a-f0-9]{64}")))
    }
    internal val partial = path.resolveSibling("$name.part")
    @Volatile internal var live: LiveDownload? = null
    private val pin = path.resolveSibling("$name.saved")
    @Volatile var available = path.isFile && path.length() == size
        private set
    @Volatile var saved = available && pin.isFile
        private set

    private fun matches(digest: ByteArray) =
        digest.contentEquals(sha.chunked(2).map { it.toInt(16).toByte() }.toByteArray())

    internal fun transientText(input: InputStream): String {
        require(type == EditionFile.TEXT)
        val bytes = with(UpdateSource) { input.readNBytesLimited(size.toInt()) }
        require(bytes.size.toLong() == size && matches(MessageDigest.getInstance("SHA-256").digest(bytes)))
        return StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes))
            .toString().trim().also { require(it.isNotEmpty()) }
    }

    fun touch() {
        if (available && !saved) path.setLastModified(System.currentTimeMillis())
    }

    fun persist() {
        check(available)
        check(pin.createNewFile() || pin.isFile)
        saved = true
    }

    fun discard() {
        check(path.delete() || !path.exists())
        available = false
        saved = false
        check(pin.delete() || !pin.exists())
    }

    /** The final filename appears only once the complete, verified bytes are on disk. */
    fun receive(input: InputStream, permanent: Boolean, duration: Long,
                beforeCommit: () -> Unit = {}, progress: (Long) -> Unit) {
        if (available) {
            if (permanent) persist()
            return
        }
        try {
            val hash = MessageDigest.getInstance("SHA-256")
            var total = 0L
            partial.outputStream().use { output ->
                val bytes = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(bytes)
                    if (n == -1) break
                    total += n
                    require(total <= size)
                    hash.update(bytes, 0, n)
                    output.write(bytes, 0, n)
                    progress(total)
                }
                require(total == size)
                output.fd.sync()
            }
            require(matches(hash.digest()))
            if (name.endsWith(".mp3")) checkMp3(partial, duration)
            else if (type == EditionFile.AUDIO) checkChapterAudio(partial, duration)
            else require(StandardCharsets.UTF_8.newDecoder().decode(
                java.nio.ByteBuffer.wrap(partial.readBytes())).isNotBlank())
            beforeCommit()
            if (permanent) check(pin.createNewFile() || pin.isFile)
            else check(!pin.exists() || pin.delete())
            check(partial.renameTo(path))
            saved = permanent
            available = true
        } finally {
            partial.delete()
            if (!available) pin.delete()
        }
    }
}

internal fun recoverDownloads(directory: File) {
    require(!Files.isSymbolicLink(directory.toPath()))
    check(directory.isDirectory || directory.mkdirs())
    directory.listFiles()?.forEach { file ->
        val name = file.name
        when {
            Files.isSymbolicLink(file.toPath()) -> file.delete()
            name == "book.json.part" || name.endsWith(".part") &&
                assetName.matches(name.removeSuffix(".part")) -> file.delete()
            name.endsWith(".saved") && assetName.matches(name.removeSuffix(".saved")) &&
                !directory.resolve(name.removeSuffix(".saved")).isFile -> file.delete()
        }
    }
}

internal class CacheFull : Exception()

/** Evict only unpinned files of the same format. The current chapter is protected. */
internal fun makeRoom(files: List<BookFile>, type: EditionFile, incoming: Long,
                      protected: () -> Set<BookFile?>) {
    val cached = files.filter { it.available && !it.saved && it.type == type }
    var excess = cached.sumOf { it.size } + incoming - type.capacity
    if (excess <= 0) return
    if (incoming > type.capacity) throw CacheFull()
    val eligible = cached.filterNot { it in protected() }
    if (eligible.sumOf { it.size } < excess) throw CacheFull()
    for (file in eligible.sortedBy { it.path.lastModified() }) {
        if (file in protected()) continue
        file.discard()
        excess -= file.size
        if (excess <= 0) return
    }
    throw CacheFull()
}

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
