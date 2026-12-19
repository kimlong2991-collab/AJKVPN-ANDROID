package com.ajkvpn.kh.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.widget.ImageViewCompat
import com.ajkvpn.kh.R

/** Menu card for the device ID: small "HWID" caption, the ID on one line and a copy icon. A tap copies it. */
class HwidCard(ctx: Context, id: String) : LinearLayout(ctx), Skinnable {
    private val caption = TextView(ctx)
    private val value = FitTextView(ctx)
    private val copy = ImageView(ctx)
    private var pal: Palette = Themes.current

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(ctx.dpi(12), ctx.dpi(8), ctx.dpi(12), ctx.dpi(8))
        isClickable = true
        isFocusable = true
        contentDescription = "HWID $id"
        val col = LinearLayout(ctx)
        col.orientation = VERTICAL
        caption.text = "HWID"
        caption.textSize = 10f
        caption.typeface = Typeface.DEFAULT_BOLD
        col.addView(caption)
        value.text = id
        value.textSize = 11.5f
        value.typeface = Typeface.MONOSPACE
        value.maxLines = 1
        value.ellipsize = TextUtils.TruncateAt.MIDDLE
        col.addView(value)
        addView(col, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        copy.setImageResource(R.drawable.ic_copy)
        addView(copy, LayoutParams(ctx.dpi(16), ctx.dpi(16)).apply { marginStart = ctx.dpi(10) })
        paint()
    }

    override fun skin(p: Palette) {
        pal = p
        paint()
    }

    override fun setPressed(pressed: Boolean) {
        super.setPressed(pressed)
        paint()
    }

    private fun paint() {
        val r = context.dp(12)                              // pressed = soft tint (view alpha belongs to the menu animation)
        background = if (isPressed) Ui.grad(Ui.alpha(pal.a, .22f), Ui.alpha(pal.b, .12f), r) else Ui.rrect(pal.card2, r)
        caption.setTextColor(pal.a)
        value.setTextColor(pal.tx)
        ImageViewCompat.setImageTintList(copy, ColorStateList.valueOf(pal.mut))
    }
}
