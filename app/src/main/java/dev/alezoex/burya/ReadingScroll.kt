package dev.alezoex.burya

import android.content.Context
import android.graphics.Rect
import android.util.AttributeSet
import android.widget.ScrollView

/** Taking touch focus for selection must not scroll an entire chapter to its first line. */
class ReadingScroll(context: Context, attrs: AttributeSet) : ScrollView(context, attrs) {
    override fun computeScrollDeltaToGetChildRectOnScreen(rect: Rect): Int {
        if (isInTouchMode && rect.height() > height) return 0
        return super.computeScrollDeltaToGetChildRectOnScreen(rect)
    }
}
