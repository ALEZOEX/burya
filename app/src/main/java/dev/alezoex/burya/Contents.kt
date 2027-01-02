package dev.alezoex.burya

import android.graphics.Matrix
import android.graphics.Typeface
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.BaseAdapter
import android.widget.PopupMenu
import androidx.core.view.doOnLayout
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import dev.alezoex.burya.databinding.BookBinding
import dev.alezoex.burya.databinding.ChapterBinding
import dev.alezoex.burya.databinding.FrontBinding
import kotlin.math.roundToInt
import java.util.Locale

internal fun Book.search(query: String): List<ChapterInfo> {
    val term = query.trim().lowercase().replace('ё', 'е')
    if (term.isEmpty()) return chapters
    val number = term.toIntOrNull()
    return if (number != null) listOfNotNull(chapters.getOrNull(number - 1))
    else chapters.filter { term in it.title.lowercase().replace('ё', 'е') }
}

internal class Contents(
    private val activity: MainActivity,
    private val progress: Progress,
    state: Bundle?,
    private val open: (Int) -> Unit,
) {
    private val ui = BookBinding.inflate(activity.layoutInflater)
    private val front = FrontBinding.inflate(activity.layoutInflater, ui.list, false)
    val root get() = ui.root
    private var book: Book? = null
    private var items = emptyList<ChapterInfo>()
    private var first = state?.getInt("first") ?: 0
    private var offset = state?.getInt("offset") ?: 0
    private var searching = state?.getString("query") != null
    private val rows = Rows()
    private val compact = activity.resources.configuration.run { screenWidthDp / fontScale < 345 }

    init {
        if (activity.resources.configuration.screenWidthDp > 680) {
            ui.list.layoutParams.width = activity.dp(660)
            ui.bar.layoutParams.width = activity.dp(660)
        }
        val config = activity.resources.configuration
        val height = (config.screenWidthDp * 0.63f).roundToInt().coerceIn(192, 286)
        front.cover.layoutParams.height = activity.dp(height)
        front.art.doOnLayout {
            val art = front.art.drawable
            val scale = maxOf(it.width.toFloat() / art.intrinsicWidth, it.height.toFloat() / art.intrinsicHeight)
            // Keep the eyes of the mech visible when a wide screen crops the illustration.
            front.art.imageMatrix = Matrix().apply {
                setScale(scale, scale)
                postTranslate((it.width - art.intrinsicWidth * scale) / 2f,
                    (it.height - art.intrinsicHeight * scale) * 0.20f)
            }
        }
        if (compact) front.resume.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, 0, 0)
        ui.brand.contentDescription = activity.getString(R.string.to_top)
        ui.brand.setOnClickListener { ui.list.setSelection(0) }
        activity.bindTheme(ui.themeToggle)
        ui.retry.setOnClickListener { LibrarySession.refresh(manual = true) }
        ui.updateNotice.setOnClickListener { Updates.show(activity) }
        ui.menu.setOnClickListener { menu() }
        ui.list.itemsCanFocus = true
        ui.search.setOnClickListener { showSearch() }
        ui.closeSearch.setOnClickListener { closeSearch() }
        ui.query.setText(state?.getString("query"))
        ui.query.doAfterTextChanged { if (searching) filter() }
        ui.query.setOnEditorActionListener { _, _, _ ->
            if (items.size == 1) select(items.single().number) else hideKeyboard()
            true
        }
        if (searching) searchBar(true)
    }

    fun updates() = Updates.bindNotice(ui.updateNotice)

    private fun menu() {
        PopupMenu(activity, ui.menu).apply {
            menu.add(R.string.my_corrections).setOnMenuItemClickListener {
                CorrectionsActivity.open(activity)
                true
            }
            if (LibrarySession.hasSource) {
                menu.add(R.string.check_book).setOnMenuItemClickListener {
                    LibrarySession.refresh(manual = true)
                    true
                }
            }
            menu.add(R.string.updates).setOnMenuItemClickListener {
                Updates.show(activity)
                true
            }
            show()
        }
    }

    fun status(message: Int) {
        ui.status.isVisible = message != 0
        if (message != 0) ui.status.setText(message)
        ui.retry.isVisible = message == R.string.no_book
        ui.search.isVisible = book != null && !searching
    }

    fun display(next: Book) {
        if (book != null && !searching) remember()
        book = next
        front.title.text = next.title
        front.author.text = next.author
        status(0)
        if (searching) filter() else showList()
    }

    private fun showList() {
        val current = book ?: return
        items = current.chapters
        ui.list.adapter = null
        if (ui.list.headerViewsCount == 0) ui.list.addHeaderView(front.root, null, false)
        ui.list.adapter = rows
        ui.list.setSelectionFromTop(first, offset)
        refresh()
    }

    private fun refresh() {
        val current = book ?: return
        val count = current.chapters.count { progress.isRead(it.number) }
        val total = current.chapters.size
        val next = current.resumeNumber(progress.lastRead, progress::isRead)
        front.resume.text = when {
            count == total -> activity.getString(R.string.reread)
            progress.lastRead == 0 && next == 1 -> activity.getString(R.string.start)
            else -> activity.getString(R.string.resume, next)
        }
        front.resume.setOnClickListener { select(next) }
        front.count.text = activity.getString(if (compact) R.string.short_count else R.string.count,
            count, total)
        front.count.contentDescription = activity.getString(R.string.count, count, total)
        front.total.progress = count * 1000 / total
        rows.notifyDataSetChanged()
    }

    private fun remember() {
        val top = ui.list.getChildAt(0) ?: return
        first = ui.list.firstVisiblePosition
        offset = top.top
    }

    fun save(state: Bundle) {
        if (!searching) remember()
        state.putInt("first", first)
        state.putInt("offset", offset)
        if (searching) state.putString("query", ui.query.text.toString())
    }

    private fun showSearch() {
        if (book == null) return
        remember()
        searchBar(true)
        filter()
        ui.query.requestFocus()
        ui.query.post {
            activity.getSystemService(InputMethodManager::class.java)
                .showSoftInput(ui.query, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun searchBar(enabled: Boolean) {
        searching = enabled
        ui.brand.isVisible = !enabled
        ui.search.isVisible = !enabled
        ui.themeToggle.isVisible = !enabled
        ui.menu.isVisible = !enabled
        ui.query.isVisible = enabled
        ui.closeSearch.isVisible = enabled
    }

    private fun filter() {
        val current = book ?: return
        ui.list.removeHeaderView(front.root)
        items = current.search(ui.query.text.toString())
        if (ui.list.adapter !== rows) ui.list.adapter = rows
        rows.notifyDataSetChanged()
        ui.list.setSelection(0)
        status(if (items.isEmpty()) R.string.nothing_found else 0)
    }

    private fun hideKeyboard() {
        activity.getSystemService(InputMethodManager::class.java)
            .hideSoftInputFromWindow(ui.query.windowToken, 0)
    }

    fun closeSearch(): Boolean {
        if (!searching) return false
        hideKeyboard()
        searchBar(false)
        ui.query.text.clear()
        status(0)
        showList()
        return true
    }

    private fun select(number: Int) {
        closeSearch()
        open(number)
    }

    fun returnToChapter(number: Int) {
        refresh()
        ui.list.post {
            if (number < ui.list.firstVisiblePosition || number > ui.list.lastVisiblePosition) {
                ui.list.setSelectionFromTop(number, activity.dp(60))
            }
        }
    }

    private inner class Rows : BaseAdapter() {
        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = items[position].number.toLong()
        override fun hasStableIds() = true

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = convertView?.tag as? ChapterBinding
                ?: ChapterBinding.inflate(activity.layoutInflater, parent, false).also { it.root.tag = it }
            val chapter = items[position]
            val n = chapter.number
            val read = progress.isRead(n)
            val last = progress.lastRead == n
            val anchor = progress.anchor(n, chapter.length)
            val fraction = ((anchor - 1.0) / chapter.length).coerceIn(0.0, 1.0)
            row.number.text = String.format(Locale.ROOT, "%02d", n)
            row.title.text = chapter.title
            row.title.typeface = if (last && !read) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            row.position.isVisible = !read && anchor > 0 && anchor != END
            if (row.position.isVisible) row.position.text =
                activity.getString(if (last) R.string.reading else R.string.percent,
                    (fraction * 100).roundToInt().coerceIn(1, 99))
            row.open.contentDescription = activity.getString(R.string.open_chapter, n, chapter.title)
            row.open.setOnClickListener { select(n) }
            row.mark.setImageResource(if (read) R.drawable.ic_read else R.drawable.ic_unread)
            row.mark.contentDescription = activity.getString(
                if (read) R.string.unmark_chapter else R.string.mark_chapter, n)
            row.mark.setOnClickListener {
                progress.mark(n, !progress.isRead(n))
                refresh()
            }
            return row.root
        }
    }
}
