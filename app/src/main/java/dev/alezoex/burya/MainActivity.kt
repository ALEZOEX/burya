package dev.alezoex.burya

import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.ImageButton
import android.widget.Toast
import android.window.OnBackInvokedDispatcher
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import kotlin.math.roundToInt

class MainActivity : Activity() {
    private val progress by lazy { Progress(this) }
    private lateinit var contents: Contents
    private var book: Book? = null
    private var reader: Reader? = null
    private var opening: ChapterInfo? = null
    private var resumeChapter = 0
    private val changed: (Book?, Int) -> Unit = { current, notice ->
        if (current == null) contents.status(notice)
        else {
            if (current !== book) {
                book = current
                progress.migrate(current)
                contents.display(current)
                if (resumeChapter != 0) {
                    val number = resumeChapter
                    resumeChapter = 0
                    if (number in 1..current.chapters.size) open(number, restoring = true)
                    else progress.openChapter = 0
                }
            }
            if (notice != 0) Toast.makeText(this, getString(notice, current.chapters.size),
                Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val dark = progress.dark
        setTheme(if (dark) R.style.Theme_Burya else R.style.Theme_Burya_Light)
        super.onCreate(savedInstanceState)
        readerWindow(dark)
        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT, ::back
            )
        }
        resumeChapter = progress.openChapter
        contents = Contents(this, progress, savedInstanceState) { open(it) }
        display(contents.root)
    }

    override fun onStart() {
        super.onStart()
        LibrarySession.attach(this, changed)
        Updates.attach(this, contents::updates)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        reader?.beforeRecreate()
        contents.save(outState)
        super.onSaveInstanceState(outState)
    }

    override fun onPause() {
        reader?.save()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        reader?.refreshCorrections()
    }

    override fun onStop() {
        LibrarySession.detach(changed)
        Updates.detach(this)
        super.onStop()
    }

    @android.annotation.SuppressLint("GestureBackNavigation")
    @Deprecated("Android 8–12")
    override fun onBackPressed() = back()

    private fun back() {
        opening = null
        if (reader != null) {
            reader?.close()
            reader = null
            progress.openChapter = 0
            display(contents.root)
            contents.returnToChapter(progress.lastRead)
        } else if (!contents.closeSearch()) {
            finish()
        }
    }

    private fun open(number: Int, restoring: Boolean = false) {
        val current = book ?: return
        val info = current.chapters.getOrNull(number - 1) ?: return
        if (opening === info) return
        opening = info
        LibrarySession.read(info) { chapter ->
            if (opening !== info || isFinishing || isDestroyed || isChangingConfigurations) return@read
            opening = null
            when {
                book !== current -> open(number, restoring)
                chapter == null -> Toast.makeText(this, R.string.chapter_unavailable, Toast.LENGTH_SHORT).show()
                else -> showChapter(current, chapter, restoring)
            }
        }
    }

    private fun showChapter(current: Book, chapter: Chapter, restoring: Boolean) {
        val number = chapter.number
        reader?.close()
        progress.openChapter = number
        val offset = progress.anchor(number, chapter.text.length).let {
            if (!restoring && it == END && progress.isRead(number)) 0 else it
        }
        progress.saveReading(chapter, offset)
        val page = Reader(this, current, chapter, progress, offset, ::back) { open(it) }
        reader = page
        display(page.root)
    }

    internal fun bindTheme(button: ImageButton) {
        val dark = progress.dark
        button.setImageResource(if (dark) R.drawable.ic_sun else R.drawable.ic_moon)
        button.contentDescription = getString(if (dark) R.string.day else R.string.night)
        button.setOnClickListener {
            reader?.beforeRecreate()
            progress.dark = !dark
            recreate()
        }
    }

}

internal fun Activity.dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()

internal fun Activity.readerWindow(dark: Boolean) {
    WindowCompat.setDecorFitsSystemWindows(window, false)
    val controller = WindowCompat.getInsetsController(window, window.decorView)
    controller.isAppearanceLightStatusBars = !dark
    controller.isAppearanceLightNavigationBars = !dark
}

internal fun Activity.display(root: View) {
    setContentView(root)
    ViewCompat.setOnApplyWindowInsetsListener(root) { view, window ->
        val bars = window.getInsets(WindowInsetsCompat.Type.systemBars() or
            WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
        view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
        window
    }
    ViewCompat.requestApplyInsets(root)
}
