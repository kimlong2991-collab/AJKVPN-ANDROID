package com.ajkvpn.kh.ui

import com.ajkvpn.kh.L10n
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView

/**
 * Small popup menu painted from the selected theme (replaces the system PopupMenu, which is always dark).
 * Rounded card, soft shadow, icon + label rows, a red "danger" row, scale/fade in from the anchor.
 */
class ThemedMenu(private val ctx: Context, private val anchor: View) {
    private class Item(val label: String, val icon: Int, val danger: Boolean, val onClick: () -> Unit)

    private val items = ArrayList<Item>()
    private var popup: PopupWindow? = null

    fun item(label: String, icon: Int, danger: Boolean = false, onClick: () -> Unit): ThemedMenu {
        items.add(Item(label, icon, danger, onClick))
        return this
    }

    fun show() {
        if (items.isEmpty()) return
        val p = Themes.current
        val pad = ctx.dpi(12)                                   // room around the card for its shadow

        val card = LinearLayout(ctx)
        card.orientation = LinearLayout.VERTICAL
        card.setPadding(0, ctx.dpi(6), 0, ctx.dpi(6))
        val bg = Ui.plain(p.card, ctx.dp(16))
        bg.setStroke(ctx.dpi(1), Ui.alpha(p.tx, if (p.dark) .10f else .07f))
        card.background = bg
        card.elevation = ctx.dp(10)
        Ui.glow(card, Ui.alpha(if (p.dark) Color.BLACK else p.a, if (p.dark) 1f else .45f))

        for ((i, m) in items.withIndex()) {
            if (m.danger && i > 0) {                           // thin separator above the red row
                val line = View(ctx)
                line.setBackgroundColor(Ui.alpha(p.tx, .08f))
                card.addView(line, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ctx.dpi(1)).apply {
                    topMargin = ctx.dpi(4); bottomMargin = ctx.dpi(4); marginStart = ctx.dpi(14); marginEnd = ctx.dpi(14)
                })
            }
            val col = if (m.danger) Ui.BAD else p.tx
            val row = LinearLayout(ctx)
            row.orientation = LinearLayout.HORIZONTAL
            row.gravity = Gravity.CENTER_VERTICAL
            row.setPadding(ctx.dpi(14), 0, ctx.dpi(18), 0)
            row.minimumWidth = ctx.dpi(164)
            row.background = Ui.ripple(Ui.alpha(if (m.danger) Ui.BAD else p.a, .14f), ctx.dp(10))
            val ic = ImageView(ctx)
            ic.setImageResource(m.icon)
            Ui.tint(ic, if (m.danger) Ui.BAD else p.a)
            row.addView(ic, LinearLayout.LayoutParams(ctx.dpi(18), ctx.dpi(18)))
            val tv = TextView(ctx)
            tv.text = m.label
            tv.textSize = 14f
            tv.setTextColor(col)
            tv.includeFontPadding = L10n.isKm       // Khmer needs room above and below the line
            L10n.style(tv)
            row.addView(tv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = ctx.dpi(12) })
            row.setOnClickListener { popup?.dismiss(); m.onClick() }
            card.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ctx.dpi(42)).apply {
                marginStart = ctx.dpi(6); marginEnd = ctx.dpi(6)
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

        // place: right side of the card, below it; flip above when there is no room
        frame.measure(View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        val mw = frame.measuredWidth
        val mh = frame.measuredHeight
        val loc = IntArray(2)
        anchor.getLocationOnScreen(loc)
        val dm = ctx.resources.displayMetrics
        val below = dm.heightPixels - (loc[1] + anchor.height)
        val flip = below < mh && loc[1] > below
        val xOff = anchor.width - mw + pad - ctx.dpi(8)
        val yOff = if (flip) -(anchor.height + mh) + pad - ctx.dpi(2) else -pad + ctx.dpi(2)
        // grow from the corner nearest the anchor
        card.pivotX = card.measuredWidth.toFloat()
        card.pivotY = if (flip) card.measuredHeight.toFloat() else 0f
        card.scaleX = .88f; card.scaleY = .88f; card.alpha = 0f
        try {
            pw.showAsDropDown(anchor, xOff, yOff)
        } catch (e: Exception) { return }                      // anchor was detached meanwhile
        card.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(150).setInterpolator(DecelerateInterpolator()).start()
    }
}
