package dev.alezoex.burya

import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.View
import android.widget.Toast
import android.window.OnBackInvokedDispatcher
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import dev.alezoex.burya.databinding.BookBinding
import dev.alezoex.burya.databinding.ChapterBinding
import kotlin.math.roundToInt

class MainActivity : Activity() {
    private val book get() = Library.book
    private var displayed: Book? = null
    private var pageIndex = 0
    private var resumeChapter = 0
    private val library by lazy { LibraryControls(this, ::open, ::listen) { service?.stopOther(null) } }
    private val changed: () -> Unit = {
        if (displayed !== book) {
            val restore = book.chapters.getOrNull(resumeChapter - 1)
            if (restore?.accessible == true) {
                displayed = book
                resumeChapter = 0
                open(restore)
            } else showBook()
        }
        home?.let { library.display(it) }
        if (!Library.busy) {
            if (reader != null && Library.error != 0) {
                Toast.makeText(this, Library.error, Toast.LENGTH_LONG).show()
            }
            library.complete()
        }
        render()
    }
    private val progress by lazy { Progress(this) }
    private val ui = Handler(Looper.getMainLooper())
    private var home: BookBinding? = null
    private var rows = emptyList<Pair<Chapter, ChapterBinding>>()
    private var reader: Reader? = null
    private var service: PlaybackService? = null
    private var bound = false
    private var requested: Chapter? = null
    private var foreground = false
    private var pendingTimer = 0

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            val music = (binder as PlaybackService.LocalBinder).service
            service = music
            music.onChange = ::render
            reader?.let { music.stopOther(it.chapter) }
            requested?.let { start(it) }
            requested = null
            render()
        }

        override fun onServiceDisconnected(name: ComponentName) {
            service = null
            render()
        }
    }

    private val tick = Runnable { render() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT, ::back
            )
        }
        resumeChapter = if (intent.action == PlaybackService.OPEN_PLAYER) progress.lastListened
                     else progress.openChapter
        showBook()
    }

    fun pickBook() {
        if (Library.busy) return
        if (Library.playing != null || reader != null) {
            android.widget.Toast.makeText(this, R.string.import_active, Toast.LENGTH_LONG).show()
            return
        }
        AlertDialog.Builder(this).setTitle(R.string.import_book)
            .setMessage(R.string.import_hint)
            .setNegativeButton(R.string.library_cancel, null)
            .setPositiveButton(R.string.select_zip) { _, _ ->
                val pick = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("application/zip")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                try {
                    startActivityForResult(pick, 34)
                } catch (_: android.content.ActivityNotFoundException) {
                    Toast.makeText(this, R.string.import_picker, Toast.LENGTH_LONG).show()
                }
            }.show()
    }

    @Deprecated("The platform file picker returns a temporary content URI")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 34 || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        if (uri.scheme != "content" || reader != null || Library.busy || Library.playing != null) {
            Toast.makeText(this, R.string.import_active, Toast.LENGTH_LONG).show()
            return
        }
        Library.importZip(this, uri)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == PlaybackService.OPEN_PLAYER) {
            resumeChapter = progress.lastListened
            book.chapters.getOrNull(resumeChapter - 1)?.takeIf { it.accessible }?.let(::open)
        }
    }

    override fun onStart() {
        super.onStart()
        foreground = true
        Library.attach(this, changed)
        Updates.attach(this) { home?.let { Updates.bindNotice(it.updateNotice) } }
        if (PlaybackService.running) connect()
        render()
    }

    override fun onPause() {
        reader?.save()
        service?.checkpoint()
        super.onPause()
    }

    override fun onStop() {
        foreground = false
        Library.detach(changed)
        Updates.detach(this)
        ui.removeCallbacks(tick)
        service?.onChange = null
        service = null
        requested = null
        if (bound) unbindService(connection)
        bound = false
        super.onStop()
    }

    // API 33+ uses the OnBackInvokedDispatcher registered in onCreate.
    @android.annotation.SuppressLint("GestureBackNavigation")
    @Deprecated("Used on Android 8 through 12")
    override fun onBackPressed() = back()

    private fun back() {
        if (reader != null) showBook() else finish()
    }

    private fun connect() {
        if (bound) return
        val intent = Intent(this, PlaybackService::class.java).setAction(PlaybackService.BIND_LOCAL)
        bound = bindService(intent, connection, BIND_AUTO_CREATE)
        if (!bound) {
            requested = null
            Toast.makeText(this, R.string.failed, Toast.LENGTH_SHORT).show()
        }
    }

    private fun start(chapter: Chapter) {
        val playback = service
        if (playback == null) {
            requested = if (requested == chapter) null else chapter
            connect()
            return
        }
        playback.toggle(chapter)
        if (pendingTimer > 0) {
            playback.setTimer(pendingTimer)
            pendingTimer = 0
        }
        render()
    }

    private fun showBook() {
        reader?.save()
        reader = null
        requested = null
        pendingTimer = 0
        Library.reading = null
        displayed = book
        if (book.chapters.isNotEmpty()) progress.openChapter = 0
        val view = BookBinding.inflate(layoutInflater)
        home = view
        val fraction = if (book.chapters.isEmpty()) 0.59f else 0.445f
        val height = (resources.configuration.screenHeightDp * fraction).roundToInt().coerceIn(280, 525)
        view.hero.layoutParams.height = dp(height)
        Updates.bindNotice(view.updateNotice)
        view.updateNotice.setOnClickListener { Updates.show(this) }
        view.info.setOnClickListener {
            AlertDialog.Builder(this).setTitle(R.string.title)
                .setMessage(if (book.chapters.isEmpty()) getString(R.string.empty_info) else
                    getString(R.string.info_text, getString(R.string.author), book.description, book.voice))
                .setNeutralButton(R.string.updates) { _, _ -> Updates.show(this) }
                .setPositiveButton(R.string.done, null).show()
        }
        // The ScrollView keeps at most 20 chapter layouts, even for a large catalog.
        val pages = book.chapters.chunked(20)
        fun bindPage(index: Int) {
            pageIndex = index
            view.chapters.removeAllViews()
            rows = pages[index].map { chapter ->
                val row = ChapterBinding.inflate(layoutInflater, view.chapters, true)
                library.bindRow(chapter, row)
                chapter to row
            }
        }
        if (pages.isNotEmpty()) bindPage(pageIndex.coerceAtMost(pages.lastIndex))
        if (pages.size > 1) {
            val labels = pages.map { page ->
                getString(R.string.range_label, page.first().number, page.last().number, book.chapters.size)
            }
            view.range.visibility = View.VISIBLE
            view.range.text = labels[pageIndex]
            view.range.setOnClickListener {
                AlertDialog.Builder(this).setTitle(R.string.contents)
                    .setItems(labels.toTypedArray()) { _, i ->
                        bindPage(i)
                        view.range.text = labels[i]
                        render()
                        view.root.post { view.root.scrollTo(0, view.range.top) }
                    }.show()
            }
        }
        library.bind(view)
        library.display(view)
        view.edition.text = book.edition
        view.read.setOnClickListener { library.read(book.chapter(progress.lastRead)) }
        view.listen.setOnClickListener {
            val selected = service?.chapter ?: book.chapter(progress.lastListened)
            val target = if (selected.audio != null) selected else book.chapters.firstOrNull { it.audio != null }
            target?.let(library::listen)
        }
        if (book.chapters.none { it.audio != null }) {
            view.listen.visibility = View.GONE
            view.actionGap.visibility = View.GONE
        }
        view.bookPage.layoutParams.width = dp(resources.configuration.screenWidthDp.coerceAtMost(620))
        setContentView(view.root)
        insets(view.root, view.coverToolbar)
        render()
    }

    private fun listen(chapter: Chapter) {
        val alreadyPlaying = service?.chapter == chapter && service?.playing == true
        if (!alreadyPlaying) open(chapter)
        start(chapter)
    }

    private fun open(chapter: Chapter) {
        if (!chapter.accessible || reader?.chapter == chapter) return
        resumeChapter = 0
        pageIndex = (chapter.number - 1) / 20
        Library.reading = chapter
        reader?.save()
        reader = null
        home = null
        rows = emptyList()
        requested = null
        pendingTimer = 0
        service?.stopOther(chapter)
        progress.openChapter = chapter.number
        val next = book.chapters.getOrNull(chapter.number)
        val page = Reader(this, book, chapter, progress, next,
            onBack = ::showBook,
            onNext = { when {
                next == null -> showBook()
                chapter.hasText -> library.read(next)
                next.audio != null -> library.listen(next)
                else -> library.read(next)
            } },
            onToggle = { start(chapter) },
            onSeek = { pos ->
                val active = service
                if (active?.chapter == chapter) active.seekTo(pos)
                else progress.saveAudio(chapter, pos)
                render()
            },
            onSpeed = { rate ->
                progress.speed = rate
                service?.setSpeed(rate)
                render()
            },
            onTimer = { minutes ->
                val active = service
                if (active?.chapter == chapter) active.setTimer(minutes)
                else pendingTimer = minutes
                render()
            },
        )
        reader = page
        setContentView(page.root)
        insets(page.root)
        render()
    }

    private fun insets(root: View, overlay: View? = null) {
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, window ->
            val bars = window.getInsets(WindowInsetsCompat.Type.systemBars() or
                WindowInsetsCompat.Type.displayCutout())
            view.setPadding(bars.left, if (overlay == null) bars.top else 0, bars.right, bars.bottom)
            overlay?.setPadding(dp(12), bars.top + dp(8), dp(12), 0)
            window
        }
        ViewCompat.requestApplyInsets(root)
    }

    private fun render() {
        ui.removeCallbacks(tick)
        val music = service
        val playing = music?.playing == true
        val current = music?.chapter
        val timer = music?.remaining?.takeIf { it > 0 } ?: pendingTimer * 60_000L
        reader?.let {
            val pos = if (current == it.chapter) music.position else progress.position(it.chapter)
            it.update(pos, current == it.chapter && playing, timer)
        }
        home?.takeIf { book.chapters.isNotEmpty() }?.let { view ->
            val selected = current ?: book.chapter(progress.lastListened).takeIf { it.hasAudio }
                ?: book.chapters.firstOrNull { it.hasAudio } ?: book.chapters.first()
            val pos = progress.position(selected)
            val label = when {
                playing -> R.string.pause
                pos in 1 until selected.durationMs -> R.string.resume
                else -> R.string.play
            }
            if (view.listen.text != getString(label)) {
                view.listen.setText(label)
                view.listen.setCompoundDrawablesRelativeWithIntrinsicBounds(
                    if (playing) R.drawable.ic_pause else R.drawable.ic_play, 0, 0, 0
                )
            }
            rows.forEach { (c, row) ->
                val active = playing && current == c
                val p = if (current == c) music.position else progress.position(c)
                library.displayRow(c, row, active, p)
            }
        }
        if (foreground && (playing || music?.remaining?.let { it > 0 } == true)) {
            ui.postDelayed(tick, if (reader != null && playing) 400 else 1000)
        }
    }

    fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()
}
