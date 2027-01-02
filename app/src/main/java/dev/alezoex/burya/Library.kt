package dev.alezoex.burya

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.edit
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.net.URI
import kotlin.concurrent.thread

internal data class Transfer(val chapter: Int, val name: String, val done: Long, val size: Long)

/** One job at a time. Downloaded chapters remain usable while the queue runs. */
internal object Library {
    private val main = Handler(Looper.getMainLooper())
    lateinit var source: BookSource
        private set
    val configured get() = ::source.isInitialized && source.configured
    private var catalog: Catalog? = null
    private val empty = Book()
    val book get() = catalog?.book ?: empty
    private lateinit var directory: File
    private var lastCheck = -60_000L
    private var checking = false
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
        if (!initialized || (!busy && configured && catalog == null)) {
            initialized = true
            load(context)
        } else {
            changed()
            checkForChanges()
        }
    }

    fun detach(callback: () -> Unit) {
        if (observer === callback) observer = null
    }

    fun cancel() { cancelled = true }

    private fun start(removal: Boolean = false, initial: Boolean = false, block: () -> Unit) {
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
            } catch (_: CacheFull) {
                R.string.cache_full
            } catch (_: org.json.JSONException) {
                R.string.library_invalid
            } catch (_: IllegalArgumentException) {
                R.string.library_invalid
            } catch (_: IOException) {
                R.string.library_offline
            } catch (_: Exception) {
                R.string.library_failure
            }
            main.post {
                error = if (cancelled) 0 else result
                busy = false
                removing = false
                transfer = null
                observer?.invoke()
                if (initial) checkForChanges()
            }
        }
    }

    fun load(context: Context) {
        val app = context.applicationContext
        start(initial = true) {
            val dir = recoverBook(app.noBackupFilesDir)
            directory = dir
            recoverDownloads(dir)
            val index = dir.resolve("book.json")
            val url = app.getSharedPreferences("downloads", Context.MODE_PRIVATE)
                .getString("source", null) ?: BuildConfig.CATALOG_BASE
            source = BookSource(app, url.takeIf { it.isNotEmpty() }?.let(::catalogBase))
            val cached = if (index.isFile) try {
                Catalog.load(index)
            } catch (_: org.json.JSONException) {
                index.delete()
                null
            } catch (_: IllegalArgumentException) {
                index.delete()
                null
            } else null
            if (cached == null && !source.configured) return@start
            val loaded = cached ?: run {
                lastCheck = SystemClock.elapsedRealtime()
                updateCatalog(readIndex(source))
            }
            if (source.embedded) fetch(source, loaded.book.chapters, null, save = true)
            main.post { catalog = loaded }
        }
    }

    private fun readIndex(origin: BookSource) = origin.open("book.json").use {
        with(UpdateSource) { it.readNBytesLimited(INDEX_LIMIT) }
    }

    private fun updateCatalog(bytes: ByteArray): Catalog {
        val loaded = Catalog.read(bytes, directory, catalog)
        if (cancelled) throw InterruptedIOException()
        loaded.save(directory)
        return loaded
    }

    /** Refresh in the background without blocking a tap or clearing the offline screen on failure. */
    fun checkForChanges() {
        val now = SystemClock.elapsedRealtime()
        if (busy || checking || !configured || catalog == null || reading != null ||
            now - lastCheck < 60_000) return
        lastCheck = now
        checking = true
        val origin = source
        val previous = catalog
        thread(name = "BuryaCatalog", priority = Thread.MIN_PRIORITY) {
            val bytes = try { readIndex(origin) } catch (_: Exception) { null }
            main.post {
                checking = false
                if (bytes == null || source !== origin || previous !== catalog || busy || reading != null) return@post
                start {
                    val loaded = try { updateCatalog(bytes) } catch (_: Exception) { return@start }
                    main.post {
                        if (book.chapters.size < loaded.book.chapters.size) notice = R.string.catalog_extended
                        catalog = loaded
                    }
                }
            }
        }
    }

    fun refresh(context: Context, override: URI? = null) {
        val app = context.applicationContext
        lastCheck = SystemClock.elapsedRealtime()
        start {
            val origin = if (override == null) source else BookSource(app, override)
            val loaded = updateCatalog(readIndex(origin))
            if (override != null) {
                app.getSharedPreferences("downloads", Context.MODE_PRIVATE).edit {
                    putString("source", override.toString())
                }
            }
            main.post {
                notice = if (loaded.book.chapters.size > book.chapters.size) R.string.catalog_extended
                    else R.string.catalog_current
                source = origin
                catalog = loaded
            }
        }
    }

    private fun reconcileFiles() {
        val previous = catalog?.takeIf { it.hasOverrides } ?: return
        val updated = previous.afterRemoval(directory)
        if (updated.book.chapters != previous.book.chapters) {
            updated.save(directory)
            main.post { catalog = updated }
        }
    }

    private fun protected() = setOf(reading?.text, playing?.audio, reading?.audio)

    var preview: Pair<Chapter, String>? = null
        private set

    fun preview(chapter: Chapter) {
        start {
            val file = chapter.text
            val text = source.open(file.name, size = file.size).use(file::transientText)
            if (!cancelled) main.post { preview = chapter to text }
        }
    }

    fun clearPreview() { preview = null }

    fun buffer(chapter: Chapter) {
        val audio = chapter.audio ?: return
        if (busy || audio.available || audio.size > audio.type.capacity) return
        val live = LiveDownload(audio)
        audio.live = live
        start {
            try {
                fetch(source, listOf(chapter), EditionFile.AUDIO, save = false)
            } finally {
                live.finish()
                audio.live = null
            }
        }
    }

    fun obtain(chapters: List<Chapter>, type: EditionFile?, save: Boolean) {
        start { fetch(source, chapters, type, save) }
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
                file.live?.advance(done)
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
            source.open(file.name, size = file.size).use {
                file.receive(it, save, chapter.durationMs, beforeCommit = {
                    if (cancelled) throw InterruptedIOException()
                    if (!save) makeRoom(book.files, file.type, file.size, ::protected)
                }, progress = ::report)
            }
            if (!save) reconcileFiles()
            completed += file.size
        }
    }

    fun remove(files: List<BookFile>) {
        start(removal = true) {
            for (file in files) {
                if (file !in protected()) file.discard()
            }
            reconcileFiles()
        }
    }
}
