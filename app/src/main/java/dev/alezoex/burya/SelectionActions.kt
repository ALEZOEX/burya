package dev.alezoex.burya

import android.os.Build
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.view.accessibility.AccessibilityManager
import android.widget.Toast
import androidx.core.view.isVisible
import dev.alezoex.burya.databinding.ReaderBinding

/** One tap saves a selection. The keyboard only appears when the reader asks to add a comment. */
internal class SelectionActions(
    private val host: MainActivity,
    private val ui: ReaderBinding,
    private val chapter: Chapter,
    private val revision: Int,
) : ActionMode.Callback {
    private val notes = Corrections(host)
    private val hide = Runnable { ui.savedNotice.isVisible = false }

    init {
        ui.body.customSelectionActionModeCallback = this
        ui.corrections.setOnClickListener { CorrectionsActivity.open(host) }
        if (host.resources.configuration.screenWidthDp > 680) ui.savedNotice.layoutParams.width = host.dp(540)
        refresh()
    }

    fun refresh() {
        dismissNotice()
        val count = notes.count
        ui.hasCorrections.isVisible = count > 0
        ui.corrections.contentDescription = if (count > 0) host.getString(R.string.my_corrections_count, count)
            else host.getString(R.string.my_corrections)
    }

    fun dismissNotice() {
        ui.savedNotice.removeCallbacks(hide)
        hide.run()
    }

    override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
        dismissNotice()
        menu.add(Menu.NONE, R.id.suggest_correction, 0, R.string.suggest_correction)
            .setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
        return true
    }

    override fun onPrepareActionMode(mode: ActionMode, menu: Menu) = false
    override fun onDestroyActionMode(mode: ActionMode) {
        // A selectable TextView otherwise keeps keyboard focus and can jump to the end
        // of a freshly inflated chapter when Android restores that focus.
        ui.body.clearFocus()
    }

    override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
        if (item.itemId != R.id.suggest_correction) return false
        val note = try {
            Correction.selection(chapter, revision, ui.body.selectionStart, ui.body.selectionEnd)
        } catch (_: IllegalArgumentException) {
            Toast.makeText(host, host.getString(R.string.correction_too_long, QUOTE_LIMIT),
                Toast.LENGTH_SHORT).show()
            return true
        } ?: return true
        val exists = notes.get(note.id) != null
        if (!exists) notes.save(note)
        mode.finish()
        refresh()
        ui.noticeText.setText(if (exists) R.string.correction_duplicate else R.string.correction_added)
        ui.undo.isVisible = !exists
        ui.undo.setOnClickListener {
            notes.remove(listOf(note))
            refresh()
        }
        ui.explain.setOnClickListener { CorrectionDetailActivity.edit(host, note.id) }
        ui.savedNotice.isVisible = true
        val timeout = if (Build.VERSION.SDK_INT >= 29) {
            host.getSystemService(AccessibilityManager::class.java).getRecommendedTimeoutMillis(
                5000, AccessibilityManager.FLAG_CONTENT_TEXT or AccessibilityManager.FLAG_CONTENT_CONTROLS)
        } else 5000
        ui.savedNotice.postDelayed(hide, timeout.toLong())
        return true
    }
}
