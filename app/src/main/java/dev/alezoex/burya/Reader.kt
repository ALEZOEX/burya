package dev.alezoex.burya

import android.app.AlertDialog
import android.graphics.Typeface
import android.text.SpannableString
import android.text.Spanned
import android.text.style.RelativeSizeSpan
import android.view.View
import android.widget.LinearLayout
import android.widget.SeekBar
import androidx.core.view.doOnPreDraw
import dev.alezoex.burya.databinding.ReaderBinding
import java.io.IOException
import kotlin.math.roundToInt

class Reader(
    private val activity: MainActivity,
    book: Book,
    val chapter: Chapter,
    private val progress: Progress,
    next: Chapter?,
    preview: String?,
    onBack: () -> Unit,
    onNext: () -> Unit,
    onToggle: () -> Unit,
    private val onSeek: (Long) -> Unit,
    private val onSpeed: (Float) -> Unit,
    private val onTimer: (Int) -> Unit,
) {
    private val hasText = chapter.hasText || preview != null
    private val view = ReaderBinding.inflate(activity.layoutInflater)
    private val audio = view.player
    val root get() = view.root
    private var dragging = false
    private var restoring = false
    private var displayedPosition = 0L
    private var timerMs = 0L

    init {
        view.readerTitle.text = book.title.ifEmpty { activity.getString(R.string.app_name) }
        view.up.setOnClickListener { onBack() }
        view.type.setOnClickListener { chooseFont() }
        view.kicker.text = activity.getString(R.string.chapter_label, chapter.number, book.edition)
        view.heading.text = chapter.title
        val content = if (!hasText) {
            view.type.visibility = View.INVISIBLE
            activity.getString(R.string.audio_only)
        } else try {
            preview ?: book.text(chapter)
        } catch (_: IOException) {
            activity.getString(R.string.missing_text)
        }
        val article = SpannableString(content)
        Regex("\n\n").findAll(content).forEach {
            val i = it.range.last
            article.setSpan(RelativeSizeSpan(0.50f), i, i + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        view.body.text = article
        val available = activity.resources.configuration.screenWidthDp
        if (available > 680) view.article.layoutParams.width = activity.dp(656)
        view.next.text = if (next == null) activity.getString(R.string.contents)
            else activity.getString(R.string.chapter_label, next.number, next.title)
        view.next.setOnClickListener { onNext() }
        applyType(progress.anchor(chapter))
        view.scroll.setOnScrollChangeListener { _, _, _, _, _ ->
            readingProgress()
        }
        if (chapter.audio == null) {
            view.noAudio.visibility = View.VISIBLE
            audio.root.visibility = View.GONE
        }
        if (chapter.audio != null && activity.resources.configuration.screenHeightDp < 460) {
            // Share the toolbar with the seek bar to keep several lines of text visible.
            audio.root.removeView(audio.timeline)
            view.toolbar.removeView(view.readerTitle)
            view.toolbar.addView(audio.timeline, 1, LinearLayout.LayoutParams(0, activity.dp(48), 1f))
            audio.root.setPadding(activity.dp(12), 0, activity.dp(12), 0)
            audio.play.layoutParams.width = activity.dp(52)
            audio.play.layoutParams.height = activity.dp(52)
            audio.play.setPadding(activity.dp(10), activity.dp(10), activity.dp(10), activity.dp(10))
            view.article.setPaddingRelative(activity.dp(24), activity.dp(8), activity.dp(24), activity.dp(16))
        }
        audio.play.setOnClickListener { onToggle() }
        audio.rewind.setOnClickListener { seek(displayedPosition - 15_000) }
        audio.forward.setOnClickListener { seek(displayedPosition + 15_000) }
        audio.speed.setOnClickListener { chooseRate() }
        audio.sleep.setOnClickListener { chooseTimer() }
        audio.duration.text = formatTime(chapter.durationMs + 500)
        audio.seek.max = chapter.durationMs.coerceAtLeast(1).toInt()
        audio.seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(bar: SeekBar) { dragging = true }
            override fun onStopTrackingTouch(bar: SeekBar) {
                dragging = false
                seek(bar.progress.toLong())
            }
            override fun onProgressChanged(bar: SeekBar, position: Int, fromUser: Boolean) {
                if (!fromUser) return
                audio.elapsed.text = formatTime(position.toLong())
                if (!dragging) seek(position.toLong())
            }
        })
    }

    private fun seek(position: Long) = onSeek(position.coerceIn(0, chapter.durationMs))

    fun update(position: Long, playing: Boolean, remaining: Long) {
        if (chapter.audio == null) return
        if (!dragging) {
            displayedPosition = position.coerceIn(0, chapter.durationMs)
            audio.seek.progress = displayedPosition.toInt()
            audio.elapsed.text = if (displayedPosition == chapter.durationMs) audio.duration.text
                else formatTime(displayedPosition)
        }
        val label = if (playing) R.string.pause else R.string.play
        if (audio.play.contentDescription != activity.getString(label)) {
            audio.play.setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
            audio.play.contentDescription = activity.getString(label)
        }
        val rate = speedLabel(progress.speed)
        if (audio.speed.text != rate) {
            audio.speed.text = rate
            audio.speed.contentDescription = activity.getString(R.string.choice_value,
                activity.getString(R.string.speed), rate)
        }
        timerMs = remaining
        val countdown = formatTime(remaining + 999)
        audio.sleep.imageAlpha = if (remaining > 0) 0 else 255
        audio.countdown.visibility = if (remaining > 0) View.VISIBLE else View.GONE
        audio.countdown.text = countdown
        audio.sleep.contentDescription = if (remaining > 0) activity.getString(R.string.choice_value,
            activity.getString(R.string.timer), countdown) else activity.getString(R.string.timer)
    }

    private fun readingProgress() {
        val max = view.article.height - view.scroll.height
        view.textProgress.progress = if (max <= 0) 0 else
            (1000.0 * view.scroll.scrollY / max).roundToInt().coerceIn(0, 1000)
    }

    // A character index survives a font/width change. A negative value means the
    // heading is still on screen. Int.MAX_VALUE represents the bottom of the page.
    private fun anchor(): Int {
        val text = view.body.layout ?: return progress.anchor(chapter)
        val y = view.scroll.scrollY
        if (y <= view.body.top) return -y
        if (!view.scroll.canScrollVertically(1)) return Int.MAX_VALUE
        return text.getLineStart(text.getLineForVertical(y - view.body.top)) + 1
    }

    fun save() {
        if (!restoring && hasText) progress.saveReading(chapter, anchor())
    }

    private fun applyType(offset: Int) {
        restoring = true
        view.body.textSize = progress.fontSize.toFloat()
        view.body.typeface = if (progress.serif) Typeface.SERIF else Typeface.SANS_SERIF
        root.doOnPreDraw {
            val text = view.body.layout
            val target = when {
                offset <= 0 -> (-offset).coerceIn(0, view.body.top)
                offset == Int.MAX_VALUE -> view.article.height
                else -> view.body.top + text.getLineTop(
                    text.getLineForOffset((offset - 1).coerceIn(0, text.text.length)))
            }
            view.scroll.scrollTo(0, target)
            restoring = false
            readingProgress()
        }
        view.body.requestLayout()
    }

    private fun chooseFont() {
        val choices = intArrayOf(16, 18, 20, 22, 24, 26, 28, 32)
        val toggle = if (progress.serif) R.string.sans else R.string.serif
        AlertDialog.Builder(activity)
            .setTitle(R.string.text_size)
            .setSingleChoiceItems(choices.map { it.toString() }.toTypedArray(),
                choices.indexOf(progress.fontSize)) { dialog, i ->
                val where = anchor()
                progress.fontSize = choices[i]
                applyType(where)
                dialog.dismiss()
            }.setNeutralButton(toggle) { _, _ ->
                val where = anchor()
                progress.serif = !progress.serif
                applyType(where)
            }.setPositiveButton(R.string.done, null).show()
    }

    private fun chooseRate() {
        val rates = floatArrayOf(0.75f, 0.9f, 1f, 1.1f, 1.25f, 1.5f, 1.75f, 2f)
        AlertDialog.Builder(activity).setTitle(R.string.speed)
            .setSingleChoiceItems(rates.map(::speedLabel).toTypedArray(),
                rates.indexOfFirst { it == progress.speed }) { dialog, i ->
                onSpeed(rates[i])
                dialog.dismiss()
            }.show()
    }

    private fun chooseTimer() {
        val minutes = intArrayOf(0, 1, 5, 10, 15, 30, 45, 60)
        val title = if (timerMs > 0) audio.sleep.contentDescription else activity.getString(R.string.timer)
        AlertDialog.Builder(activity).setTitle(title)
            .setItems(minutes.map {
                if (it == 0) activity.getString(R.string.off) else activity.getString(R.string.minutes, it)
            }.toTypedArray()) { _, index -> onTimer(minutes[index]) }
            .show()
    }
}
