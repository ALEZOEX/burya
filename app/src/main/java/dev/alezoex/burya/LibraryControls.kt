package dev.alezoex.burya

import android.app.AlertDialog
import android.content.Context
import android.view.View
import android.widget.Toast
import android.widget.EditText
import android.text.InputType
import androidx.core.content.edit
import dev.alezoex.burya.databinding.BookBinding
import dev.alezoex.burya.databinding.ChapterBinding

internal class LibraryControls(
    private val screen: MainActivity,
    private val open: (Chapter) -> Unit,
    private val play: (Chapter) -> Unit,
    private val stop: () -> Unit,
) {
    private val prefs = screen.getSharedPreferences("downloads", Context.MODE_PRIVATE)
    private val book get() = Library.book
    private var requested: Chapter? = null
    private fun text(id: Int, vararg args: Any) = screen.getString(id, *args)
    private fun size(bytes: Long) = if (bytes < MIB) text(R.string.library_kb, (bytes + 1023) / 1024)
        else text(R.string.library_bytes, bytes / MIB.toDouble())

    private fun state(file: BookFile) = text(when {
        file.saved -> R.string.file_saved_state
        file.available -> R.string.file_cached_state
        else -> R.string.file_remote_state
    })

    private val automatic get() = prefs.getBoolean("auto", true)

    fun read(chapter: Chapter) {
        if (Library.removing) return
        if (chapter.hasText) {
            requested = null
            chapter.text.touch()
            open(chapter)
        } else if (Library.busy) {
            Toast.makeText(screen, R.string.file_wait, Toast.LENGTH_SHORT).show()
        } else {
            requested = chapter
            if (automatic) Library.obtain(listOf(chapter), EditionFile.TEXT, save = false)
            else Library.preview(chapter)
        }
    }

    fun listen(chapter: Chapter) {
        if (Library.removing || chapter.audio == null) return
        requested = null
        chapter.audio.touch()
        play(chapter)
    }

    fun prepareAudio(chapter: Chapter) {
        if (automatic && chapter != Library.playing) Library.buffer(chapter)
    }

    fun complete() {
        if (Library.busy) return
        val chapter = requested ?: return
        requested = null
        if (chapter.hasText || Library.preview?.first == chapter) open(chapter)
    }

    fun bind(view: BookBinding) {
        view.obtain.setOnClickListener {
            when {
                Library.busy -> Library.cancel()
                book.chapters.isEmpty() && !Library.configured -> selectSource()
                book.chapters.isEmpty() -> Library.load(screen)
                else -> download(book.chapters)
            }
        }
        view.storage.setOnClickListener {
            if (book.chapters.isEmpty()) selectSource() else manage(book.chapters)
        }
    }

    fun bindRow(chapter: Chapter, row: ChapterBinding) {
        row.number.text = chapter.number.toString().padStart(2, '0')
        row.chapterTitle.text = chapter.title
        row.chapterTitle.setOnClickListener { read(chapter) }
        row.rowRead.setOnClickListener { read(chapter) }
        row.rowPlay.setOnClickListener { listen(chapter) }
        row.rowPlay.visibility = if (chapter.audio != null) View.VISIBLE else View.GONE
        row.more.contentDescription = text(R.string.file_more, chapter.number)
        row.more.setOnClickListener { manage(listOf(chapter)) }
        row.audioProgress.max = chapter.durationMs.coerceAtLeast(1).toInt()
    }

    fun display(view: BookBinding) {
        val empty = book.chapters.isEmpty()
        val status = Library.transfer
        val files = book.files
        val complete = files.all { it.saved }
        view.section.visibility = if (empty) View.GONE else View.VISIBLE
        view.actions.visibility = if (!empty) View.VISIBLE else View.GONE
        view.emptyTitle.visibility = if (empty) View.VISIBLE else View.GONE
        view.storage.visibility = if (empty && !Library.configured) View.GONE else View.VISIBLE
        view.storage.setText(if (empty) R.string.source else R.string.files)
        view.loading.visibility = if (Library.busy) View.VISIBLE else View.GONE
        view.loading.isIndeterminate = status == null
        if (status != null) view.loading.progress = (status.done * 1000 / status.size).toInt()
        view.libraryStatus.text = when {
            Library.error != 0 -> text(Library.error)
            Library.notice != 0 -> text(Library.notice)
            status != null -> text(R.string.download_progress, status.chapter, size(status.done), size(status.size))
            Library.busy && Library.transfer == null && !empty -> text(R.string.library_saving)
            Library.busy -> text(if (empty) R.string.library_retrieving else R.string.library_wait)
            empty -> text(R.string.library_intro)
            complete -> text(R.string.library_all)
            else -> text(R.string.library_total, files.count { it.available }, files.size)
        }
        view.obtain.visibility = if (!empty && complete && !Library.busy) View.GONE else View.VISIBLE
        view.obtain.setText(when {
            empty && !Library.busy && !Library.configured -> R.string.source_open
            empty -> R.string.library_check
            Library.busy -> R.string.stop_transfer
            else -> R.string.bulk_download
        })
        view.obtain.isEnabled = !empty || !Library.busy
        view.storage.isEnabled = !Library.busy
    }

    fun displayRow(c: Chapter, row: ChapterBinding, active: Boolean, position: Long) {
        val time = when {
            c.audio == null -> text(R.string.no_audio)
            position >= c.durationMs -> text(R.string.finished)
            position > 0 -> text(R.string.progress, formatTime(position), formatTime(c.durationMs + 500))
            else -> formatTime(c.durationMs + 500)
        }
        val audio = c.audio
        row.chapterMeta.text = when {
            audio == null -> text(R.string.text_available, state(c.text))
            !c.hasText && !c.hasAudio -> text(R.string.library_unloaded, time)
            c.hasText && !c.hasAudio -> text(R.string.text_available, state(c.text)) + "  ·  " + time
            !c.hasText -> text(R.string.audio_available, state(audio)) + "  ·  " + time
            c.text.saved == audio.saved -> state(audio).replaceFirstChar { it.titlecase() } + "  ·  " + time
            else -> text(R.string.chapter_files_summary, text(R.string.text_available, state(c.text)),
                text(R.string.audio_available, state(audio))) + "  ·  " + time
        }

        row.rowPlay.text = when {
            active -> text(R.string.pause)
            else -> text(R.string.play)
        }
        row.rowPlay.setCompoundDrawablesRelativeWithIntrinsicBounds(
            if (active) R.drawable.ic_pause else R.drawable.ic_play, 0, 0, 0)
        row.audioProgress.visibility = if (position in 1 until c.durationMs) View.VISIBLE else View.GONE
        row.audioProgress.progress = position.toInt()
    }

    private fun choose(title: String, eligible: List<BookFile>, action: (EditionFile?) -> Unit) {
        val types = listOf(EditionFile.TEXT, EditionFile.AUDIO, null).filter { kind ->
            if (kind == null) eligible.any { it.type == EditionFile.TEXT } &&
                eligible.any { it.type == EditionFile.AUDIO }
            else eligible.any { it.type == kind }
        }
        val labels = types.map { type ->
            val caption = text(when (type) {
                EditionFile.TEXT -> R.string.text_only
                EditionFile.AUDIO -> R.string.audio_choice
                null -> R.string.both
            })
            val bytes = eligible.filter { type == null || type == it.type }.sumOf { it.size }
            text(R.string.choose_file, caption, size(bytes))
        }
        if (labels.isEmpty()) {
            Toast.makeText(screen, R.string.files_empty, Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(screen).setTitle(title)
            .setItems(labels.toTypedArray()) { _, i -> action(types[i]) }
            .setNegativeButton(R.string.library_cancel, null).show()
    }

    private fun download(chapters: List<Chapter>) {
        val pending = chapters.flatMap { it.files }.filterNot { it.saved }
        val title = if (chapters.size == 1) chapters.single().title else text(R.string.download_title)
        choose(title, pending) { type -> Library.obtain(chapters, type, save = true) }
    }

    private fun selectSource() {
        val input = EditText(screen).apply {
            setHint(R.string.source_example)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            isSingleLine = true
        }
        val dialog = AlertDialog.Builder(screen).setTitle(R.string.source)
            .setMessage(R.string.source_hint).setView(input)
            .setNegativeButton(R.string.library_cancel, null)
            .setPositiveButton(R.string.source_open, null).show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val base = try {
                catalogBase(input.text.toString())
            } catch (_: IllegalArgumentException) {
                input.error = text(R.string.source_invalid)
                return@setOnClickListener
            }
            Library.refresh(screen, base)
            dialog.dismiss()
        }
    }

    private fun manage(chapters: List<Chapter>) {
        if (Library.busy) {
            Toast.makeText(screen, R.string.file_wait, Toast.LENGTH_SHORT).show()
            return
        }
        val files = chapters.flatMap { it.files }
        val scope = if (chapters.size == 1) chapters.single().title else text(R.string.files)
        val menu = mutableListOf<Pair<String, () -> Unit>>()
        if (chapters.size == book.chapters.size) {
            if (Library.configured) menu += text(R.string.check_new) to { Library.refresh(screen) }
            menu += text(R.string.source) to ::selectSource
        }
        val current = Library.playing
        if (current != null && current in chapters) {
            menu += text(R.string.library_stop_player) to {
                stop()
                manage(chapters)
            }
        }
        if (files.any { !it.saved }) {
            menu += text(R.string.download_title) to { download(chapters) }
        }
        for (permanent in listOf(false, true)) {
            val local = files.filter { it.available && it.saved == permanent }
            if (local.isEmpty()) continue
            val name = text(if (permanent) R.string.remove_saved else R.string.manage_cache)
            menu += text(R.string.choose_file, name, size(local.sumOf { it.size })) to {
                choose(name, local) { type ->
                    val selected = local.filter { type == null || it.type == type }
                    AlertDialog.Builder(screen).setTitle(name)
                        .setMessage(text(R.string.remove_confirm, size(selected.sumOf { it.size })))
                        .setNegativeButton(R.string.library_cancel, null)
                        .setPositiveButton(R.string.delete) { _, _ -> Library.remove(selected) }.show()
                }
            }
        }
        val auto = prefs.getBoolean("auto", true)
        menu += ((if (auto) "✓  " else "○  ") + text(R.string.cache_auto)) to {
            prefs.edit { putBoolean("auto", !auto) }
            manage(chapters)
        }
        menu += text(R.string.cache_help) to {
            AlertDialog.Builder(screen).setTitle(R.string.files)
                .setMessage(R.string.cache_hint).setPositiveButton(R.string.done, null).show()
        }
        AlertDialog.Builder(screen).setTitle(scope)
            .setItems(menu.map { it.first }.toTypedArray()) { _, i -> menu[i].second() }
            .setPositiveButton(R.string.done, null).show()
    }
}
