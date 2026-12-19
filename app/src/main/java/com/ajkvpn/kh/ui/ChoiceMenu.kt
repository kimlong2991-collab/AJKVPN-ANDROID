package com.ajkvpn.kh.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import com.ajkvpn.kh.L10n

/**
 * Compact single-choice picker in the selected theme: a rounded card under the anchor with one row per option
 * (title + one-line description), the current option tinted with an accent check. Grows from the anchor's corner.
 */
class ChoiceMenu(private val ctx: Context, private val anchor: View) {
    private class Opt(val title: String, val sub: String)

    private val opts = ArrayList<Opt>()

    fun option(title: String, sub: String): ChoiceMenu {
        opts.add(Opt(title, sub))
        return this
    }

    fun show(selected: Int, onPick: (Int) -> Unit) {
        if (opts.isEmpty()) return
        val p = Themes.current
        val pad = ctx.dpi(12)
        var popup: PopupWindow? = null

        val card = LinearLayout(ctx)
        card.orientation = LinearLayout.VERTICAL
        card.setPadding(ctx.dpi(6), ctx.dpi(6), ctx.dpi(6), ctx.dpi(6))
        val bg = Ui.plain(p.card, ctx.dp(18))
        bg.setStroke(ctx.dpi(1), Ui.alpha(p.tx, if (p.dark) .10f else .07f))
        card.background = bg
        card.elevation = ctx.dp(12)
        Ui.glow(card, Ui.alpha(if (p.dark) Color.BLACK else p.a, if (p.dark) 1f else .45f))

        for ((i, o) in opts.withIndex()) {
            val on = i == selected
            val row = LinearLayout(ctx)
            row.orientation = LinearLayout.HORIZONTAL
            row.gravity = Gravity.CENTER_VERTICAL
            row.setPadding(ctx.dpi(14), ctx.dpi(9), ctx.dpi(14), ctx.dpi(9))
            row.minimumWidth = ctx.dpi(236)
            row.background = if (on) Ui.rrect(Ui.alpha(p.a, if (p.dark) .22f else .12f), ctx.dp(12))
                             else Ui.ripple(Ui.alpha(p.a, .14f), ctx.dp(12))

            val col = LinearLayout(ctx)
            col.orientation = LinearLayout.VERTICAL
            val t = TextView(ctx)
            t.text = L10n.t(o.title)
            t.textSize = 14.5f
            t.setTextColor(if (on) p.a else p.tx)
            t.setTypeface(t.typeface, Typeface.BOLD)
            t.includeFontPadding = L10n.isKm
            L10n.style(t)
            col.addView(t)
            val s = TextView(ctx)
            s.text = L10n.t(o.sub)
            s.textSize = 11.5f
            s.setTextColor(p.mut)
            s.includeFontPadding = L10n.isKm
            L10n.style(s)
            col.addView(s)
            row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

            val mark = TextView(ctx)                            // accent check on the current option
            mark.text = if (on) "✓" else ""
            mark.textSize = 16f
            mark.setTextColor(p.a)
            mark.setTypeface(mark.typeface, Typeface.BOLD)
            mark.gravity = Gravity.CENTER
            row.addView(mark, LinearLayout.LayoutParams(ctx.dpi(22), ctx.dpi(22)).apply { marginStart = ctx.dpi(10) })

            row.setOnClickListener {
                popup?.dismiss()
                if (i != selected) onPick(i)
            }
            card.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                if (i > 0) topMargin = ctx.dpi(2)
            })
        }

        val frame = FrameLayout(ctx)
        frame.setPadding(pad, pad, pad, pad)
        frame.clipToPadding = false
        frame.clipChildren = false
        frame.addView(card, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val w = ViewGroup.LayoutParams.WRAP_CONTENT
        val pw = PopupWindow(frame, w, w, true)
        pw.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        pw.isOutsideTouchable = true
        popup = pw

        // right-aligned under the anchor; above it when there is no room below
        frame.measure(View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        val mw = frame.measuredWidth
        val mh = frame.measuredHeight
        val loc = IntArray(2)
        anchor.getLocationOnScreen(loc)
        val dm = ctx.resources.displayMetrics
        val below = dm.heightPixels - (loc[1] + anchor.height)
        val flip = below < mh && loc[1] > below
        val xOff = anchor.width - mw + pad
        val yOff = if (flip) -(anchor.height + mh) + pad - ctx.dpi(4) else -pad + ctx.dpi(4)
        card.pivotX = card.measuredWidth.toFloat()
        card.pivotY = if (flip) card.measuredHeight.toFloat() else 0f
        card.scaleX = .9f; card.scaleY = .9f; card.alpha = 0f
        try {
            pw.showAsDropDown(anchor, xOff, yOff)
        } catch (e: Exception) { return }
        card.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(150).setInterpolator(DecelerateInterpolator()).start()
    }
}
