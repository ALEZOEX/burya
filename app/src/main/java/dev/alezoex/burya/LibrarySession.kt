package dev.alezoex.burya

import android.content.Context
import android.os.Handler
import android.os.Looper
import kotlin.concurrent.thread

/** Keep an open chapter stable while a new edition is being downloaded. */
internal object LibrarySession {
    private val main = Handler(Looper.getMainLooper())
    private var screen: ((Book?, Int) -> Unit)? = null
    private var busy = false
    private var reportResult = false
    private var lastAttempt = 0L
    private var book: Book? = null
    private lateinit var library: Library
    val hasSource get() = ::library.isInitialized && library.configured

    fun attach(context: Context, display: (Book?, Int) -> Unit) {
        screen = display
        val app = context.applicationContext
        if (!::library.isInitialized) library = Library(app)
        val current = book
        if (current != null) display(current, 0)
        if (busy) return
        if (current == null) {
            busy = true
            thread(name = "BuryaLocal") {
                val cached = runCatching { library.load() }.getOrNull()
                main.post {
                    busy = false
                    book = cached
                    if (cached != null) screen?.invoke(cached, 0)
                    if (hasSource) refresh(AutoUpdate.BOOK.connection(app))
                    else if (cached == null) screen?.invoke(null, R.string.no_source)
                }
            }
        } else if (hasSource && System.currentTimeMillis() - lastAttempt >= 3_600_000L) {
            refresh(AutoUpdate.BOOK.connection(app))
        }
    }

    fun detach(display: (Book?, Int) -> Unit) {
        if (screen === display) screen = null
    }

    fun read(chapter: ChapterInfo, display: (Chapter?) -> Unit) {
        thread(name = "BuryaPage") {
            val text = library.read(chapter)
            main.post { display(text) }
        }
    }

    fun checkNow() {
        if (!hasSource) return
        reportResult = true
        screen?.invoke(book, R.string.checking_book)
        refresh(::openManually)
    }

    private fun refresh(automatic: HttpsOpener?) {
        if (busy) return
        val old = book
        val connect = if (reportResult) ::openManually else automatic
        if (connect == null) {
            if (old == null) screen?.invoke(null, R.string.no_book)
            return
        }
        busy = true
        lastAttempt = System.currentTimeMillis()
        thread(name = "BuryaChapters", priority = Thread.MIN_PRIORITY) {
            val result = runCatching { library.refresh(old, connect) }.getOrNull()
            main.post {
                busy = false
                if (result != null) book = result
                val notice = when {
                    book == null -> R.string.no_book
                    !reportResult -> 0
                    result == null -> R.string.book_offline
                    result.revision == old?.revision -> R.string.book_current
                    else -> R.string.book_updated
                }
                reportResult = false
                screen?.invoke(book, notice)
            }
        }
    }
}
