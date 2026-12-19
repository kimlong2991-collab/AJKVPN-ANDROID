package com.ajkvpn.kh.ui

import android.content.Context
import android.text.Layout
import android.text.TextPaint
import android.util.AttributeSet
import android.util.TypedValue
import androidx.appcompat.widget.AppCompatTextView

/**
 * Text that shrinks a little (down to [MIN_SCALE]) to stay on one line when space is short.
 * Still too long: it uses its maxLines / ellipsize as usual.
 */
class FitTextView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : AppCompatTextView(ctx, attrs) {
    private var fullSize = 0f          // px, the size asked for in the layout / by setTextSize
    private var fitting = false

    init {
        fullSize = textSize
    }

    override fun setTextSize(unit: Int, size: Float) {
        super.setTextSize(unit, size)
        if (!fitting) fullSize = textSize
    }

    override fun onTextChanged(text: CharSequence?, start: Int, before: Int, after: Int) {
        super.onTextChanged(text, start, before, after)
        requestLayout()                // TextView may keep its size for a new text: the fit must be checked again
    }

    override fun onMeasure(w: Int, h: Int) {
        if (MeasureSpec.getMode(w) != MeasureSpec.UNSPECIFIED) fit(MeasureSpec.getSize(w) - compoundPaddingLeft - compoundPaddingRight)
        super.onMeasure(w, h)
    }

    private fun fit(room: Int) {
        if (room <= 0 || text.isNullOrEmpty()) return
        val full = TextPaint(paint)
        full.textSize = fullSize
        val need = Layout.getDesiredWidth(text, full) + 1f
        use(if (need > room) fullSize * (room / need).coerceAtLeast(MIN_SCALE) else fullSize)
    }

    private fun use(px: Float) {
        if (px == textSize) return
        fitting = true
        setTextSize(TypedValue.COMPLEX_UNIT_PX, px)
        fitting = false
    }

    private companion object {
        const val MIN_SCALE = 0.75f
    }
}
