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
    private val book by lazy { Book(assets) }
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
        val number = if (intent.action == PlaybackService.OPEN_PLAYER) progress.lastListened
                     else progress.openChapter
        if (number != 0) open(book.chapter(number)) else showBook()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == PlaybackService.OPEN_PLAYER) open(book.chapter(progress.lastListened))
    }

    override fun onStart() {
        super.onStart()
        foreground = true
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
        progress.openChapter = 0
        val view = BookBinding.inflate(layoutInflater)
        home = view
        val height = (resources.configuration.screenHeightDp * 0.515f).roundToInt().coerceIn(290, 495)
        view.hero.layoutParams.height = dp(height)
        Updates.bindNotice(view.updateNotice)
        view.updateNotice.setOnClickListener { Updates.show(this) }
        view.info.setOnClickListener {
            AlertDialog.Builder(this).setTitle(R.string.title)
                .setMessage(getString(R.string.info_text, getString(R.string.author), book.description, book.voice))
                .setNeutralButton(R.string.updates) { _, _ -> Updates.show(this) }
                .setPositiveButton(R.string.done, null).show()
        }
        rows = book.chapters.map { chapter ->
            val row = ChapterBinding.inflate(layoutInflater, view.chapters, true)
            row.number.text = chapter.id.takeLast(2)
            row.chapterTitle.text = chapter.title
            row.root.setOnClickListener { open(chapter) }
            row.root.contentDescription = getString(R.string.read_chapter, chapter.number, chapter.title)
            row.rowPlay.setOnClickListener { listen(chapter) }
            row.rowPlay.visibility = if (chapter.hasAudio) View.VISIBLE else View.GONE
            row.audioProgress.max = chapter.durationMs.toInt().coerceAtLeast(1)
            chapter to row
        }
        view.edition.text = book.edition
        view.read.setOnClickListener { open(book.chapter(progress.lastRead)) }
        view.listen.setOnClickListener {
            val selected = service?.chapter ?: book.chapter(progress.lastListened)
            val target = if (selected.hasAudio) selected else book.chapters.firstOrNull { it.hasAudio }
            target?.let(::listen)
        }
        if (book.chapters.none { it.hasAudio }) {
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
        if (reader?.chapter == chapter) return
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
            onNext = { if (next != null) open(next) else showBook() },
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
        home?.let { view ->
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
                row.rowPlay.setImageResource(if (active) R.drawable.ic_pause else R.drawable.ic_play)
                row.rowPlay.contentDescription = if (active) getString(R.string.pause)
                    else getString(R.string.listen_chapter, c.number, c.title)
                row.chapterMeta.text = when {
                    !c.hasAudio -> getString(R.string.no_audio)
                    p >= c.durationMs -> getString(R.string.finished)
                    p > 0 -> getString(R.string.progress, formatTime(p), formatTime(c.durationMs + 500))
                    else -> formatTime(c.durationMs + 500)
                }
                row.audioProgress.visibility = if (p in 1 until c.durationMs) View.VISIBLE else View.GONE
                row.audioProgress.progress = p.toInt()
            }
        }
        if (foreground && (playing || music?.remaining?.let { it > 0 } == true)) {
            ui.postDelayed(tick, if (reader != null && playing) 400 else 1000)
        }
    }

    fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()
}
