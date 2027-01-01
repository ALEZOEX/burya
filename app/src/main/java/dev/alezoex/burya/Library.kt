package dev.alezoex.burya

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.UnknownHostException
import kotlin.concurrent.thread

private fun parseCatalog(bytes: ByteArray, directory: File): Book {
    require(bytes.size <= INDEX_LIMIT)
    val json = JSONObject(bytes.toString(Charsets.UTF_8))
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
            asset("audio", "wav").also { require(duration in 1..it.size / 48 + 1) }
        }
        Chapter(number, title, duration, asset("text", "txt"), audio)
    }
    return Book(json.getString("edition"), json.getString("description"), json.getString("voice"), chapters)
}

/** No arbitrary origins. A debug-only private fixture can supply a test release in airplane mode. */
private class BookSource(private val app: Context) {
    private val debug = app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
    private val fixture = app.filesDir.resolve("debug-book").takeIf { debug && it.isDirectory }
    val embedded = debug && app.assets.list("")?.contains("book.json") == true

    fun <T> read(name: String, block: (InputStream) -> T): T {
        if (embedded) return app.assets.open(name).use(block)
        if (fixture != null) return fixture.resolve(name).inputStream().use(block)
        return UpdateSource.bookFile(name, block)
    }
}

internal data class Transfer(val chapter: Int, val name: String, val done: Long, val size: Long)

/** One job at a time. Downloaded chapters remain usable while the queue runs. */
internal object Library {
    private val main = Handler(Looper.getMainLooper())
    var book = Book()
        private set
    var replacing = false
        private set
    var notice = 0
        private set
    var busy = false
        private set
    var removing = false
        private set
    var error = 0
        private set
    var transfer: Transfer? = null
        private set
    private var observer: (() -> Unit)? = null
    private var initialized = false
    @Volatile private var cancelled = false
    @Volatile var playing: Chapter? = null
    @Volatile var reading: Chapter? = null

    fun attach(context: Context, changed: () -> Unit) {
        observer = changed
        if (!initialized) {
            initialized = true
            load(context)
        } else changed()
    }

    fun detach(callback: () -> Unit) {
        if (observer === callback) observer = null
    }

    fun cancel() { cancelled = true }

    private fun start(removal: Boolean = false, block: () -> Unit) {
        if (busy) return
        busy = true
        notice = 0
        removing = removal
        cancelled = false
        error = 0
        observer?.invoke()
        thread(name = "BuryaLibrary", priority = Thread.MIN_PRIORITY) {
            val result = try {
                block()
                0
            } catch (_: CatalogUnavailable) {
                if (book.chapters.isEmpty()) R.string.library_private else R.string.library_retry
            } catch (_: UnknownHostException) {
                R.string.library_offline
            } catch (_: CacheFull) {
                R.string.cache_full
            } catch (_: org.json.JSONException) {
                R.string.library_invalid
            } catch (_: IllegalArgumentException) {
                R.string.library_invalid
            } catch (_: IOException) {
                if (replacing) R.string.import_error else R.string.library_offline
            } catch (_: Exception) {
                R.string.library_failure
            }
            main.post {
                error = when {
                    cancelled -> 0
                    replacing && result != 0 -> R.string.import_error
                    else -> result
                }
                busy = false
                replacing = false
                removing = false
                transfer = null
                observer?.invoke()
            }
        }
    }

    fun load(context: Context) {
        val app = context.applicationContext
        start {
            val dir = recoverBook(app.noBackupFilesDir)
            recoverDownloads(dir)
            val index = dir.resolve("book.json")
            val source = BookSource(app)
            val cached = if (index.isFile) try {
                require(index.length() in 1..INDEX_LIMIT.toLong())
                parseCatalog(index.readBytes(), dir)
            } catch (_: org.json.JSONException) {
                index.delete()
                null
            } catch (_: IllegalArgumentException) {
                index.delete()
                null
            } else null
            val loaded = cached ?: run {
                val data = source.read("book.json") { with(UpdateSource) { it.readNBytesLimited(INDEX_LIMIT) } }
                val parsed = parseCatalog(data, dir)
                val tmp = dir.resolve("book.json.part")
                try {
                    tmp.writeBytes(data)
                    check(tmp.renameTo(index))
                } finally {
                    tmp.delete()
                }
                parsed
            }
            if (source.embedded) fetch(source, loaded.chapters, null, save = true)
            main.post { book = loaded }
        }
    }

    fun importZip(context: Context, uri: android.net.Uri) {
        if (busy || playing != null || reading != null) return
        replacing = true
        val app = context.applicationContext
        start {
            var last = -500L
            val stream = requireNotNull(app.contentResolver.openInputStream(uri))
            val loaded = stream.use {
                importBook(app.noBackupFilesDir, book, it, ::parseCatalog) { state ->
                    if (cancelled) throw InterruptedIOException()
                    val now = SystemClock.elapsedRealtime()
                    if (now - last >= 200) {
                        last = now
                        main.post {
                            transfer = state
                            observer?.invoke()
                        }
                    }
                }
            }
            main.post {
                book = loaded
                notice = R.string.import_ready
            }
        }
    }

    fun refresh(context: Context) {
        val app = context.applicationContext
        start {
            val dir = app.noBackupFilesDir.resolve("book-1")
            val bytes = BookSource(app).read("book.json") {
                with(UpdateSource) { it.readNBytesLimited(INDEX_LIMIT) }
            }
            val offered = parseCatalog(bytes, dir)
            require(offered.includesExisting(book))
            if (offered.chapters.size == book.chapters.size) {
                main.post { notice = R.string.catalog_current }
                return@start
            }
            val tmp = dir.resolve("book.json.part")
            try {
                tmp.writeBytes(bytes)
                if (cancelled) return@start
                check(tmp.renameTo(dir.resolve("book.json")))
                main.post {
                    book = offered
                    notice = R.string.catalog_extended
                }
            } finally {
                tmp.delete()
            }
        }
    }

    private fun protected() = setOf(reading?.text, playing?.audio, reading?.audio)

    fun obtain(context: Context, chapters: List<Chapter>, type: EditionFile?, save: Boolean) {
        val app = context.applicationContext
        start { fetch(BookSource(app), chapters, type, save) }
    }

    private fun fetch(source: BookSource, chapters: List<Chapter>, type: EditionFile?, save: Boolean) {
        val queue = chapters.flatMap { chapter ->
            chapter.files.filter { type == null || it.type == type }.map { chapter to it }
        }
        val total = queue.sumOf { if (it.second.available) 0L else it.second.size }
        var completed = 0L
        var last = -500L
        for ((chapter, file) in queue) {
            if (cancelled) return
            if (file.available) {
                if (save && !file.saved) file.persist()
                continue
            }
            if (!save && file.size > file.type.capacity) throw CacheFull()
            fun report(done: Long) {
                if (cancelled) throw InterruptedIOException()
                val now = SystemClock.elapsedRealtime()
                if (now - last >= 200 || done == file.size) {
                    last = now
                    val status = Transfer(chapter.number, file.name, completed + done, total)
                    main.post {
                        transfer = status
                        observer?.invoke()
                    }
                }
            }
            report(0L)
            source.read(file.name) {
                file.receive(it, save, chapter.durationMs, beforeCommit = {
                    if (cancelled) throw InterruptedIOException()
                    if (!save) makeRoom(book.files, file.type, file.size, ::protected)
                }, progress = ::report)
            }
            completed += file.size
        }
    }

    fun remove(files: List<BookFile>) {
        start(removal = true) {
            for (file in files) {
                if (file !in protected()) file.discard()
            }
        }
    }
}
