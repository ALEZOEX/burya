package dev.alezoex.burya

import java.net.URLEncoder
import kotlin.math.max
import kotlin.math.min

internal const val QUOTE_LIMIT = 1000
internal const val COMMENT_LIMIT = 600
private const val ISSUE_URL = "https://github.com/ALEZOEX/burya/issues/new"
private const val LINK_BUDGET = 6000
private const val REPORT_BUDGET = 40000

/** The quote belongs to the edition actually on screen, even during a book refresh. */
internal data class Correction(
    val chapter: Int,
    val revision: Int,
    val textKey: String,
    val paragraph: Int,
    val offset: Int,
    val quote: String,
    val comment: String = "",
) {
    val id get() = "$chapter.$textKey.$offset.${quote.length}"

    companion object {
        fun selection(chapter: Chapter, revision: Int, anchor: Int, cursor: Int): Correction? {
            val text = chapter.text
            var start = min(anchor, cursor)
            var end = max(anchor, cursor)
            if (start < 0 || end > text.length) return null
            while (start < end && text[start].isWhitespace()) start++
            while (end > start && text[end - 1].isWhitespace()) end--
            if (start == end || text[start].isLowSurrogate() || text[end - 1].isHighSurrogate()) return null
            // Reject long selections explicitly: never silently cut a quote.
            require(end - start <= QUOTE_LIMIT)
            var paragraph = 1
            var at = 0
            while (at < start) {
                val gap = text.indexOf("\n\n", at)
                if (gap < 0 || gap >= start) break
                paragraph++
                at = gap + 2
            }
            return Correction(chapter.number, revision, chapter.textKey, paragraph, start,
                text.substring(start, end))
        }
    }
}

private fun encode(value: String) = URLEncoder.encode(value, "UTF-8")

/** Indented text stays literal in GitHub Markdown, including links, HTML and @mentions. */
private fun Correction.report(): String = buildString {
    append("Глава $chapter · абзац $paragraph · ред. $revision\n\n")
    fun literal(text: String) {
        text.lineSequence().forEach { append("    ").append(it).append('\n') }
    }
    literal(quote)
    if (comment.isNotBlank()) {
        append("\nКомментарий\n\n")
        literal(comment)
    }
}

internal data class CorrectionReport(val title: String, val body: String) {
    private val form = "$ISSUE_URL?title=${encode(title)}"
    private val prefilled = "$form&body=${encode(body)}"
    // A conservative link budget protects long Cyrillic quotes from URL truncation.
    val pasteRequired get() = prefilled.length > LINK_BUDGET
    val url get() = if (pasteRequired) form else prefilled
}

/** Split on whole entries so very long walks fit the clipboard, Android intents and the issue form. */
internal fun reports(items: List<Correction>): List<CorrectionReport> {
    val reports = mutableListOf<CorrectionReport>()
    val body = StringBuilder()
    var first = 0
    var last = 0
    fun finish() {
        if (body.isEmpty()) return
        val range = if (first == last) "глава $first" else "главы $first–$last"
        reports.add(CorrectionReport("Правки перевода · $range", body.toString().trimEnd()))
        body.clear()
    }
    for (item in items.sortedWith(compareBy(Correction::chapter, Correction::offset))) {
        val section = item.report()
        if (body.length + section.length + 2 > REPORT_BUDGET) finish()
        if (body.isEmpty()) first = item.chapter else body.append("\n\n")
        last = item.chapter
        body.append(section)
    }
    finish()
    return reports
}
