package dev.alezoex.burya

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.text.InputFilter
import android.view.WindowManager
import android.widget.Toast
import androidx.core.net.toUri
import androidx.core.view.isVisible
import dev.alezoex.burya.databinding.CorrectionEditBinding

class CorrectionDetailActivity : Activity() {
    private lateinit var ui: CorrectionEditBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        val dark = Progress(this).dark
        setTheme(if (dark) R.style.Theme_Burya else R.style.Theme_Burya_Light)
        super.onCreate(savedInstanceState)
        readerWindow(dark)
        ui = CorrectionEditBinding.inflate(layoutInflater)
        if (resources.configuration.screenWidthDp > 680) {
            for (view in listOf(ui.bar, ui.scroll, ui.proceed)) view.layoutParams.width = dp(640)
        }
        display(ui.root)
        ui.up.setOnClickListener { finish() }
        val id = intent.getStringExtra(EDIT)
        if (id != null) edit(id)
        else preview(CorrectionReport(intent.getStringExtra(Intent.EXTRA_SUBJECT).orEmpty(),
            intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()))
    }

    private fun edit(id: String) {
        val storage = Corrections(this)
        val item = storage.get(id) ?: return finish()
        ui.title.setText(R.string.correction_one)
        ui.detail.text = getString(R.string.correction_place, item.chapter, item.paragraph)
        ui.quote.text = item.quote
        ui.comment.apply {
            filters = arrayOf(InputFilter.LengthFilter(COMMENT_LIMIT))
            setText(item.comment)
            setSelection(length())
            requestFocus()
        }
        ui.save.setOnClickListener {
            storage.save(item.copy(comment = ui.comment.text.toString().trim()))
            finish()
        }
        ui.delete.setOnClickListener {
            AlertDialog.Builder(this).setMessage(R.string.correction_delete_one)
                .setNegativeButton(R.string.correction_cancel, null)
                .setPositiveButton(R.string.correction_delete) { _, _ ->
                    storage.remove(listOf(item))
                    finish()
                }.show()
        }
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
    }

    private fun preview(report: CorrectionReport) {
        ui.title.setText(R.string.correction_confirm)
        ui.save.isVisible = false
        ui.delete.isVisible = false
        ui.comment.isVisible = false
        ui.detail.setText(if (report.pasteRequired) R.string.correction_long else R.string.correction_privacy)
        ui.quote.apply {
            text = getString(R.string.correction_preview, report.title, report.body)
            textSize = 17f
        }
        ui.proceed.isVisible = true
        ui.proceed.setText(if (report.pasteRequired) R.string.correction_paste else R.string.correction_open)
        ui.proceed.setOnClickListener {
            if (report.pasteRequired) copyReport(report)
            launchReport(Intent(Intent.ACTION_VIEW, report.url.toUri()))
        }
    }

    internal companion object {
        private const val EDIT = "edit"

        fun edit(host: Activity, id: String) {
            host.startActivity(Intent(host, CorrectionDetailActivity::class.java).putExtra(EDIT, id))
        }

        fun preview(host: Activity, report: CorrectionReport) {
            host.startActivity(Intent(host, CorrectionDetailActivity::class.java)
                .putExtra(Intent.EXTRA_SUBJECT, report.title).putExtra(Intent.EXTRA_TEXT, report.body))
        }
    }
}

internal fun Activity.copyReport(report: CorrectionReport) {
    getSystemService(ClipboardManager::class.java)
        .setPrimaryClip(ClipData.newPlainText(report.title, report.body))
    if (Build.VERSION.SDK_INT < 33) Toast.makeText(this, R.string.correction_copied, Toast.LENGTH_SHORT).show()
}

internal fun Activity.launchReport(intent: Intent) {
    try {
        startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(this, R.string.correction_no_target, Toast.LENGTH_LONG).show()
    } catch (_: SecurityException) {
        Toast.makeText(this, R.string.correction_no_target, Toast.LENGTH_LONG).show()
    }
}
