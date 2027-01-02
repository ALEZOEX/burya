package dev.alezoex.burya

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.PopupMenu
import android.widget.TextView
import androidx.core.view.isVisible
import dev.alezoex.burya.databinding.CorrectionRowBinding
import dev.alezoex.burya.databinding.CorrectionsBinding

class CorrectionsActivity : Activity() {
    private lateinit var ui: CorrectionsBinding
    private val storage by lazy { Corrections(this) }
    private var items = emptyList<Correction>()
    private val rows = Rows()

    override fun onCreate(savedInstanceState: Bundle?) {
        val dark = Progress(this).dark
        setTheme(if (dark) R.style.Theme_Burya else R.style.Theme_Burya_Light)
        super.onCreate(savedInstanceState)
        readerWindow(dark)
        ui = CorrectionsBinding.inflate(layoutInflater)
        if (resources.configuration.screenWidthDp > 680) {
            for (view in listOf(ui.bar, ui.actions, ui.empty, ui.list)) view.layoutParams.width = dp(660)
        }
        display(ui.root)
        ui.up.setOnClickListener { finish() }
        ui.menu.setOnClickListener { menu() }
        val header = TextView(this).apply {
            textSize = 15f
            setText(R.string.correction_local)
            setPadding(dp(22), dp(6), dp(22), dp(18))
        }
        ui.list.addHeaderView(header, null, false)
        ui.list.adapter = rows
        ui.list.setOnItemClickListener { parent, _, position, _ ->
            (parent.getItemAtPosition(position) as? Correction)?.let { CorrectionDetailActivity.edit(this, it.id) }
        }
        ui.github.setOnClickListener { chooseReport { CorrectionDetailActivity.preview(this, it) } }
        ui.share.setOnClickListener { chooseReport(::share) }
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        items = storage.all()
        val empty = items.isEmpty()
        ui.title.text = if (empty) getString(R.string.my_corrections)
            else getString(R.string.my_corrections_count, items.size)
        ui.empty.isVisible = empty
        ui.list.isVisible = !empty
        ui.menu.isVisible = !empty
        ui.actions.isVisible = !empty
        rows.notifyDataSetChanged()
    }

    private fun menu() {
        PopupMenu(this, ui.menu).apply {
            menu.add(R.string.correction_copy).setOnMenuItemClickListener {
                chooseReport(::copyReport)
                true
            }
            menu.add(R.string.correction_clear).setOnMenuItemClickListener {
                AlertDialog.Builder(this@CorrectionsActivity)
                    .setMessage(R.string.correction_clear_confirm)
                    .setNegativeButton(R.string.correction_cancel, null)
                    .setPositiveButton(R.string.correction_clear) { _, _ ->
                        storage.remove(items)
                        refresh()
                    }.show()
                true
            }
            show()
        }
    }

    private fun chooseReport(action: (CorrectionReport) -> Unit) {
        val parts = reports(items)
        if (parts.size == 1) return action(parts.single())
        val choices = Array(parts.size) { i ->
            getString(R.string.correction_part, i + 1, parts.size) + "\n" + parts[i].title
        }
        AlertDialog.Builder(this).setTitle(R.string.correction_batch)
            .setItems(choices) { _, i -> action(parts[i]) }.show()
    }

    private fun share(report: CorrectionReport) {
        val message = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, report.title)
            putExtra(Intent.EXTRA_TEXT, report.body)
        }
        launchReport(Intent.createChooser(message, getString(R.string.correction_share)))
    }

    private fun location(item: Correction) = getString(R.string.correction_place, item.chapter, item.paragraph)

    private inner class Rows : BaseAdapter() {
        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = convertView?.tag as? CorrectionRowBinding
                ?: CorrectionRowBinding.inflate(layoutInflater, parent, false).also { it.root.tag = it }
            val item = getItem(position)
            row.location.text = location(item)
            row.quote.text = item.quote
            row.comment.text = item.comment
            row.comment.isVisible = item.comment.isNotBlank()
            return row.root
        }
    }

    internal companion object {
        fun open(host: Activity) {
            host.startActivity(Intent(host, CorrectionsActivity::class.java))
        }
    }
}
