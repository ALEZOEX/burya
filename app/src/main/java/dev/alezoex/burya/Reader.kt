package dev.alezoex.burya

import android.app.AlertDialog
import android.graphics.Typeface
import android.text.SpannableString
import android.text.Spanned
import android.text.style.RelativeSizeSpan
import android.widget.ImageButton
import androidx.core.view.doOnPreDraw
import androidx.core.view.isVisible
import dev.alezoex.burya.databinding.ReaderBinding
import dev.alezoex.burya.databinding.ReaderSettingsBinding
import kotlin.math.roundToInt
import java.util.Locale

internal class Reader(
    private val activity: MainActivity,
    book: Book,
    private val chapter: Chapter,
    private val progress: Progress,
    start: Int,
    back: () -> Unit,
    open: (Int) -> Unit,
) {
    private val ui = ReaderBinding.inflate(activity.layoutInflater)
    private val selection = SelectionActions(activity, ui, chapter, book.revision)
    val root get() = ui.root
    private var restoring = true
    private var endVisible = false
    private val checkpoint = Runnable { save() }

    init {
        ui.up.setOnClickListener { back() }
        activity.bindTheme(ui.themeToggle)
        ui.type.setOnClickListener { settings() }
        ui.readerTitle.text = activity.getString(R.string.chapter, chapter.number)
        ui.heading.text = chapter.title
        val article = SpannableString(chapter.text)
        Regex("\n\n").findAll(chapter.text).forEach {
            val i = it.range.last
            article.setSpan(RelativeSizeSpan(0.45f), i, i + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        ui.body.text = article
        with(activity.resources.configuration) {
            if (screenWidthDp > 680) {
                ui.article.layoutParams.width = activity.dp(660)
                ui.toolbar.layoutParams.width = activity.dp(660)
            }
            if (screenWidthDp / fontScale < 340) ui.percent.isVisible = false
            if (screenWidthDp < 355 || fontScale > 1.2f) {
                ui.article.setPaddingRelative(activity.dp(16), activity.dp(18), activity.dp(16), activity.dp(18))
            }
        }
        ui.top.setOnClickListener { ui.scroll.scrollTo(0, 0) }
        ui.previous.isVisible = chapter.number > 1
        ui.previous.setOnClickListener { open(chapter.number - 1) }
        ui.finished.isChecked = progress.isRead(chapter.number)
        ui.finished.setOnClickListener { progress.mark(chapter.number, ui.finished.isChecked) }
        val next = book.chapters.getOrNull(chapter.number)
        if (next != null) {
            ui.next.contentDescription = activity.getString(R.string.next_named, next.title)
            ui.next.setOnClickListener { open(next.number) }
        } else {
            ui.next.setText(R.string.to_index)
            ui.next.setOnClickListener { back() }
        }
        applyType(start)
        ui.scroll.setOnScrollChangeListener { _, _, y, _, previous ->
            if (!restoring) {
                measureProgress(y > previous)
                root.removeCallbacks(checkpoint)
                root.postDelayed(checkpoint, 600)
            }
        }
    }

    private fun measureProgress(forward: Boolean) {
        val maximum = (ui.body.bottom - ui.scroll.height).coerceAtLeast(0)
        val y = ui.scroll.scrollY
        val value = if (maximum == 0) 1000 else (1000.0 * y / maximum).roundToInt().coerceIn(0, 1000)
        ui.textProgress.progress = value
        ui.percent.text = activity.getString(R.string.percent, value / 10)
        // Restoring a page, switching theme or reflowing text must never undo a manual choice.
        val reached = y >= maximum
        if (forward && reached && !endVisible && !ui.finished.isChecked) {
            progress.mark(chapter.number, true)
            ui.finished.isChecked = true
        }
        endVisible = reached
    }

    private fun anchor(): Int {
        val text = ui.body.layout ?: return progress.anchor(chapter.number, chapter.text.length)
        val y = ui.scroll.scrollY
        if (y <= 0) return 0
        if (endVisible && !ui.scroll.canScrollVertically(1)) return END
        if (y <= ui.body.top) return -y
        return text.getLineStart(text.getLineForVertical(y - ui.body.top)) + 1
    }

    fun save() {
        if (!restoring) progress.saveReading(chapter, anchor())
    }

    fun refreshCorrections() = selection.refresh()

    fun beforeRecreate() {
        save()
        ui.body.clearFocus()
    }

    fun close() {
        selection.dismissNotice()
        root.removeCallbacks(checkpoint)
        ui.scroll.setOnScrollChangeListener(null)
        save()
    }

    private fun applyType(offset: Int) {
        restoring = true
        ui.body.textSize = progress.fontSize.toFloat()
        ui.body.typeface = if (progress.serif) Typeface.SERIF else Typeface.SANS_SERIF
        ui.body.setLineSpacing(0f, progress.spacing / 10f)
        root.doOnPreDraw {
            val text = ui.body.layout
            val target = when {
                offset <= 0 -> (-offset).coerceIn(0, ui.body.top)
                offset == END -> ui.article.height
                else -> ui.body.top + text.getLineTop(
                    text.getLineForOffset((offset - 1).coerceIn(0, text.text.length)))
            }
            ui.scroll.scrollTo(0, target)
            measureProgress(false)
            restoring = false
        }
        ui.body.requestLayout()
    }

    private fun settings() {
        val panel = ReaderSettingsBinding.inflate(activity.layoutInflater)
        val where = anchor()
        fun reflect() {
            panel.size.text = String.format(Locale.ROOT, "%d", progress.fontSize)
            panel.spacing.text = String.format(Locale.forLanguageTag("ru"), "%.1f", progress.spacing / 10f)
            fun ImageButton.enable(value: Boolean) {
                isEnabled = value
                alpha = if (value) 1f else 0.35f
            }
            panel.smaller.enable(progress.fontSize > 16)
            panel.larger.enable(progress.fontSize < 32)
            panel.tighter.enable(progress.spacing > 10)
            panel.looser.enable(progress.spacing < 18)
        }
        fun adjust(button: ImageButton, change: () -> Unit) {
            button.setOnClickListener {
                change()
                reflect()
                applyType(where)
            }
        }
        reflect()
        adjust(panel.smaller) { progress.fontSize -= 2 }
        adjust(panel.larger) { progress.fontSize += 2 }
        adjust(panel.tighter) { progress.spacing-- }
        adjust(panel.looser) { progress.spacing++ }
        panel.serif.isChecked = progress.serif
        panel.serif.setOnCheckedChangeListener { _, checked ->
            progress.serif = checked
            applyType(where)
        }
        AlertDialog.Builder(activity)
            .setTitle(R.string.reader_settings)
            .setView(panel.root)
            .setPositiveButton(R.string.done, null)
            .show()
    }
}
