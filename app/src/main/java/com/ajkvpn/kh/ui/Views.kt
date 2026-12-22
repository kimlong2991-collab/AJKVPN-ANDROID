package com.ajkvpn.kh.ui

import com.ajkvpn.kh.L10n
import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.graphics.drawable.ColorDrawable
import android.widget.FrameLayout
import android.widget.PopupWindow
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.widget.ImageViewCompat
import com.ajkvpn.kh.R

/** Hamburger icon: the lower two bars grow to full width (web: #menuBtn:hover .bars). */
class BarsView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs), Skinnable {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()

    var spread: Float = 0f
        set(v) {
            field = v
            invalidate()
        }

    init {
        paint.color = Themes.current.tx
    }

    override fun skin(p: Palette) {
        paint.color = p.tx
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = context.dp(2)
        fun bar(y: Float, f: Float) {
            rect.set(0f, y, w * f, y + h)
            c.drawRoundRect(rect, h / 2, h / 2, paint)
        }
        bar(0f, 1f)
        bar(context.dp(6), 0.68f + 0.32f * spread)
        bar(context.dp(12), 0.84f + 0.16f * spread)
    }
}

/** 50x30 pill switch with gradient "on" track (web: .sw). */
class SwitchView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs), Skinnable {
    private val off = Paint(Paint.ANTI_ALIAS_FLAG)
    private val on = Paint(Paint.ANTI_ALIAS_FLAG)
    private val thumb = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private var t = 0f
    private var pal: Palette = Themes.current

    var checked: Boolean = false
        private set
    var onChange: ((Boolean) -> Unit)? = null

    init {
        off.color = 0x558791B1
        thumb.color = Color.WHITE
        thumb.setShadowLayer(ctx.dp(2), 0f, ctx.dp(1), 0x44000000)
        isClickable = true
        isFocusable = true
        setOnClickListener {
            put(!checked, true)
            onChange?.invoke(checked)
        }
    }

    fun put(v: Boolean, animate: Boolean = true) {
        checked = v
        val target = if (v) 1f else 0f
        if (!animate) {
            t = target
            invalidate()
            return
        }
        val a = ValueAnimator.ofFloat(t, target)
        a.duration = 250
        a.addUpdateListener {
            t = it.animatedValue as Float
            invalidate()
        }
        a.start()
    }

    override fun skin(p: Palette) {
        pal = p
        invalidate()
    }

    override fun onMeasure(w: Int, h: Int) {
        setMeasuredDimension(context.dpi(50), context.dpi(30))
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        rect.set(0f, 0f, w, h)
        c.drawRoundRect(rect, h / 2, h / 2, off)
        if (t > 0f) {
            on.shader = LinearGradient(0f, 0f, w, h, pal.a, pal.b, Shader.TileMode.CLAMP)
            on.alpha = (t * 255f).toInt()
            c.drawRoundRect(rect, h / 2, h / 2, on)
        }
        val r = context.dp(12)
        c.drawCircle(context.dp(3) + r + context.dp(20) * t, h / 2, r, thumb)
    }
}

/** Pill chips, single choice. selected == -1 means none (web: .chip / .chip.sel). */
class Segmented @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : LinearLayout(ctx, attrs), Skinnable {
    private val chips = ArrayList<TextView>()
    private var pal: Palette = Themes.current
    var onPick: ((Int) -> Unit)? = null

    var selected: Int = -1
        set(v) {
            field = v
            refresh()
        }

    init {
        orientation = HORIZONTAL
    }

    fun setItems(labels: List<String>, sel: Int) {
        removeAllViews()
        chips.clear()
        labels.forEachIndexed { i, s ->
            val tv = TextView(context)
            tv.text = s
            tv.textSize = 13f
            tv.gravity = Gravity.CENTER
            tv.setPadding(context.dpi(14), context.dpi(7), context.dpi(14), context.dpi(7))
            tv.isClickable = true
            tv.isFocusable = true
            tv.setOnClickListener {
                selected = i
                onPick?.invoke(i)
            }
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            if (i > 0) lp.marginStart = context.dpi(8)
            addView(tv, lp)
            chips.add(tv)
        }
        selected = sel
    }

    override fun skin(p: Palette) {
        pal = p
        refresh()
    }

    private fun refresh() {
        val r = context.dp(99)
        chips.forEachIndexed { i, c ->
            val sel = i == selected
            c.background = if (sel) Ui.grad(pal.a, pal.b, r) else Ui.rrect(pal.card2, r)
            c.setTextColor(if (sel) Themes.onAccent(pal) else pal.mut)
        }
    }
}

/**
 * Spinner-style picker: a slim pill with the current choice and a chevron; a tap opens a small,
 * themed dropdown right under it. Same API as [Segmented] (setItems / selected / onPick).
 */
class SpinnerSelect @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : LinearLayout(ctx, attrs), Skinnable {
    private val label = FitTextView(ctx)
    private val arrow = ImageView(ctx)
    private var items: List<String> = emptyList()
    private var pal: Palette = Themes.current
    private var popup: PopupWindow? = null
    private var open = false
    var onPick: ((Int) -> Unit)? = null

    var selected: Int = -1
        set(v) {
            field = v
            refresh()
        }

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(ctx.dpi(14), ctx.dpi(9), ctx.dpi(10), ctx.dpi(9))
        label.textSize = 14f
        label.maxLines = 1
        label.ellipsize = android.text.TextUtils.TruncateAt.END
        label.typeface = android.graphics.Typeface.DEFAULT_BOLD
        addView(label, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        arrow.setImageResource(R.drawable.ic_chevron_down)
        addView(arrow, LinearLayout.LayoutParams(ctx.dpi(18), ctx.dpi(18)))
        isClickable = true
        isFocusable = true
        setOnClickListener { if (open) popup?.dismiss() else showPopup() }
        refresh()
    }

    fun setItems(labels: List<String>, sel: Int) {
        items = labels
        selected = sel
    }

    override fun skin(p: Palette) {
        pal = p
        refresh()
    }

    private fun setOpen(o: Boolean) {
        open = o
        arrow.animate().cancel()
        arrow.animate().rotation(if (o) 180f else 0f).setDuration(200).start()
        refresh()
    }

    private fun refresh() {
        val r = context.dp(12)
        val box = Ui.rrect(pal.card2, r)
        box.setStroke(context.dpi(1), Ui.alpha(pal.a, if (open) .75f else .2f))
        background = Ui.ripple(Ui.alpha(pal.tx, .08f), r, box)
        label.text = items.getOrNull(selected) ?: ""
        label.setTextColor(pal.tx)
        Ui.tint(arrow, if (open) pal.a else pal.mut)
    }

    private fun showPopup() {
        if (items.isEmpty()) return
        val ctx = context
        val col = LinearLayout(ctx)
        col.orientation = VERTICAL
        col.setPadding(ctx.dpi(4), ctx.dpi(4), ctx.dpi(4), ctx.dpi(4))
        val bg = Ui.rrect(pal.card, ctx.dp(12))
        bg.setStroke(ctx.dpi(1), Ui.alpha(pal.a, .28f))
        col.background = bg
        col.elevation = ctx.dp(8)

        val wrap = FrameLayout(ctx)
        wrap.setPadding(ctx.dpi(8), ctx.dpi(2), ctx.dpi(8), ctx.dpi(12))
        wrap.addView(col, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val scroll = android.widget.ScrollView(ctx)
        scroll.isVerticalScrollBarEnabled = false
        scroll.overScrollMode = View.OVER_SCROLL_NEVER
        scroll.addView(wrap, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val popW = width + ctx.dpi(16)
        val pw = PopupWindow(scroll, popW, ViewGroup.LayoutParams.WRAP_CONTENT, true)
        pw.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        pw.isOutsideTouchable = true
        pw.inputMethodMode = PopupWindow.INPUT_METHOD_NOT_NEEDED      // the keyboard never pushes / hides the list

        items.forEachIndexed { i, s ->
            val on = i == selected
            val row = LinearLayout(ctx)
            row.orientation = HORIZONTAL
            row.gravity = Gravity.CENTER_VERTICAL
            row.setPadding(ctx.dpi(12), ctx.dpi(9), ctx.dpi(12), ctx.dpi(9))
            val rr = ctx.dp(9)
            row.background = if (on) Ui.grad(Ui.alpha(pal.a, .2f), Ui.alpha(pal.b, .12f), rr)
            else Ui.ripple(Ui.alpha(pal.tx, .08f), rr)
            val tv = TextView(ctx)
            tv.text = s
            tv.textSize = 14f
            tv.setTextColor(if (on) pal.tx else pal.mut)
            if (on) tv.typeface = android.graphics.Typeface.DEFAULT_BOLD
            row.addView(tv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            val dot = View(ctx)
            dot.background = Ui.gradOval(pal.a, pal.b)
            dot.visibility = if (on) View.VISIBLE else View.INVISIBLE
            row.addView(dot, LinearLayout.LayoutParams(ctx.dpi(8), ctx.dpi(8)))
            row.setOnClickListener {
                selected = i
                onPick?.invoke(i)
                pw.dismiss()
            }
            col.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        pw.setOnDismissListener {
            popup = null
            setOpen(false)
        }
        popup = pw

        // short sheet / keyboard open / picker near the bottom: open the list ABOVE the pill (or shrink + scroll it)
        // instead of letting it fall below the screen edge where it is cut off or hidden
        val frame = android.graphics.Rect()
        rootView.getWindowVisibleDisplayFrame(frame)
        val loc = IntArray(2)
        getLocationOnScreen(loc)
        wrap.measure(View.MeasureSpec.makeMeasureSpec(popW, View.MeasureSpec.EXACTLY), View.MeasureSpec.UNSPECIFIED)
        val need = wrap.measuredHeight
        val gap = ctx.dpi(8)
        val below = frame.bottom - (loc[1] + height) - gap + ctx.dpi(4)
        val above = loc[1] - frame.top - gap + ctx.dpi(4)
        val up = need > below && above > below
        val room = if (up) above else below
        val ph = need.coerceAtMost(room.coerceAtLeast(ctx.dpi(96)))
        pw.height = ph
        val x = loc[0] - ctx.dpi(8)
        val y = if (up) loc[1] + ctx.dpi(4) - ph else loc[1] + height - ctx.dpi(4)
        scroll.alpha = 0f
        scroll.translationY = if (up) ctx.dp(6) else -ctx.dp(6)
        pw.showAtLocation(this, Gravity.TOP or Gravity.START, x, y)
        scroll.animate().alpha(1f).translationY(0f).setDuration(160).start()
        setOpen(true)
    }

    override fun onDetachedFromWindow() {
        popup?.dismiss()
        super.onDetachedFromWindow()
    }
}

/** Closes itself on a left swipe, even when the swipe starts on a child button. */
class SwipeCloseLayout @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : LinearLayout(ctx, attrs) {
    var onClose: (() -> Unit)? = null
    private val slop = ViewConfiguration.get(ctx).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var fired = false

    override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x
                downY = e.y
                fired = false
            }
            MotionEvent.ACTION_MOVE -> if (!fired) {
                val dx = e.x - downX
                val dy = e.y - downY
                if (dx < -slop * 3 && Math.abs(dx) > Math.abs(dy)) {
                    fired = true
                    onClose?.invoke()
                    return true
                }
            }
        }
        return false
    }

    override fun onTouchEvent(e: MotionEvent): Boolean = true
}

/** Drawer row: icon tile + label; pressed state fills the tile with the gradient (web: .dlist button). */
class DrawerItem(ctx: Context, private val iconRes: Int, label: String) : LinearLayout(ctx), Skinnable {
    private val box = FrameLayout(ctx)
    private val icon = ImageView(ctx)
    private val text = TextView(ctx)
    private var pal: Palette = Themes.current

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(ctx.dpi(10), ctx.dpi(9), ctx.dpi(10), ctx.dpi(9))
        isClickable = true
        isFocusable = true
        icon.setImageResource(iconRes)
        box.addView(icon, FrameLayout.LayoutParams(ctx.dpi(20), ctx.dpi(20), Gravity.CENTER))
        addView(box, LinearLayout.LayoutParams(ctx.dpi(34), ctx.dpi(34)))
        text.text = label
        text.textSize = 14.5f
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.marginStart = ctx.dpi(14)
        addView(text, lp)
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
        val down = isPressed
        background = if (down) Ui.rrect(pal.card2, context.dp(14)) else null
        val own = if (NightLook.on(pal)) NightLook.iconColor(iconRes) else 0        // AnajakVPN theme: every entry in its own colour
        box.background = if (down) Ui.grad(pal.a, pal.b, context.dp(11)) else Ui.rrect(if (own != 0) Ui.alpha(own, .18f) else pal.card2, context.dp(11))
        box.scaleX = if (down) 0.92f else 1f
        box.scaleY = if (down) 0.92f else 1f
        ImageViewCompat.setImageTintList(icon, ColorStateList.valueOf(if (down) Themes.onAccent(pal) else if (own != 0) own else pal.a))
        text.setTextColor(pal.tx)
    }
}

/** Theme picker tile: mini preview of the theme plus a check badge that pops in when picked. */
class ThemeTile(ctx: Context, val pal: Palette) : LinearLayout(ctx), Skinnable {
    private val preview = Preview(ctx)
    private val label = FitTextView(ctx)
    private var cur: Palette = Themes.current

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        isClickable = true
        isFocusable = true
        addView(preview, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        label.text = L10n.theme(pal.name)
        label.maxLines = 1
        label.ellipsize = android.text.TextUtils.TruncateAt.END
        label.textSize = 12f
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.topMargin = ctx.dpi(7)
        addView(label, lp)
        skin(cur)
    }

    fun pick(on: Boolean, animate: Boolean) {
        label.setTypeface(label.typeface, if (on) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
        label.setTextColor(if (on) cur.tx else cur.mut)
        val target = if (on) 1f else 0f
        if (!animate) {
            preview.ck = target
            return
        }
        val a = ValueAnimator.ofFloat(preview.ck, target)
        a.duration = 350
        a.interpolator = PathInterpolator(0.3f, 1.6f, 0.5f, 1f)
        a.addUpdateListener { preview.ck = it.animatedValue as Float }
        a.start()
    }

    override fun skin(p: Palette) {
        cur = p
        preview.ga = p.a
        preview.gb = p.b
        preview.invalidate()
        label.setTextColor(if (preview.ck > 0.5f) p.tx else p.mut)
    }

    override fun setPressed(pressed: Boolean) {
        super.setPressed(pressed)
        animate().scaleX(if (pressed) 0.95f else 1f).scaleY(if (pressed) 0.95f else 1f).setDuration(120).start()
    }

    private inner class Preview(ctx: Context) : View(ctx) {
        private val art = HolidayArt.kindOf(pal.id)?.let { HolidayArt(it, ctx.resources.displayMetrics.density * 0.42f) }
        private val clip = Path()
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1f
            color = 0x28888888
        }
        private val barP = Paint(Paint.ANTI_ALIAS_FLAG)
        private val badge = Paint(Paint.ANTI_ALIAS_FLAG)
        private val tick = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = Color.WHITE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val rect = RectF()
        private val path = Path()
        var ga: Int = Themes.current.a
        var gb: Int = Themes.current.b
        var ck: Float = 0f
            set(v) {
                field = v
                invalidate()
            }

        override fun onMeasure(w: Int, h: Int) {
            val width = MeasureSpec.getSize(w)
            setMeasuredDimension(width, (width * if (art != null) 0.72f else 1.02f).toInt())        // holiday tiles are 2 per row
        }

        override fun onDraw(c: Canvas) {
            val ctx = context
            val w = width.toFloat()
            val h = height.toFloat()
            rect.set(0f, 0f, w, h)
            fill.shader = null
            fill.color = pal.bg
            c.drawRoundRect(rect, ctx.dp(16), ctx.dp(16), fill)
            if (art != null) {                                  // holiday theme: its scene instead of the colour bars
                clip.reset()
                clip.addRoundRect(rect, ctx.dp(16), ctx.dp(16), Path.Direction.CW)
                c.save()
                c.clipPath(clip)
                art.thumb(c, width, height)
                c.restore()
            }
            rect.set(0.5f, 0.5f, w - 0.5f, h - 0.5f)
            c.drawRoundRect(rect, ctx.dp(16), ctx.dp(16), line)
            if (art != null) { drawCheck(c, w); return }

            val pad = ctx.dp(9)
            rect.set(pad, pad, w - pad, h - pad)
            fill.color = pal.card
            c.drawRoundRect(rect, ctx.dp(10), ctx.dp(10), fill)

            val ip = ctx.dp(8)
            val x0 = pad + ip
            val cw = w - pad * 2 - ip * 2
            var y = pad + ip
            barP.shader = LinearGradient(x0, y, x0 + cw * 0.68f, y, pal.a, pal.b, Shader.TileMode.CLAMP)
            rect.set(x0, y, x0 + cw * 0.68f, y + ctx.dp(8))
            c.drawRoundRect(rect, ctx.dp(4), ctx.dp(4), barP)
            y += ctx.dp(14)
            fill.color = pal.card2
            rect.set(x0, y, x0 + cw, y + ctx.dp(6))
            c.drawRoundRect(rect, ctx.dp(3), ctx.dp(3), fill)
            y += ctx.dp(12)
            rect.set(x0, y, x0 + cw * 0.6f, y + ctx.dp(6))
            c.drawRoundRect(rect, ctx.dp(3), ctx.dp(3), fill)

            drawCheck(c, w)
        }

        private fun drawCheck(c: Canvas, w: Float) {
            val ctx = context
            if (ck > 0.01f) {
                val r = ctx.dp(10.5f)
                val cx = w - ctx.dp(6) - r
                val cy = ctx.dp(6) + r
                c.save()
                c.scale(ck, ck, cx, cy)
                badge.shader = LinearGradient(cx - r, cy - r, cx + r, cy + r, ga, gb, Shader.TileMode.CLAMP)
                c.drawCircle(cx, cy, r, badge)
                tick.strokeWidth = ctx.dp(1.6f)
                path.reset()
                path.moveTo(cx - ctx.dp(3.5f), cy)
                path.lineTo(cx - ctx.dp(1f), cy + ctx.dp(2.5f))
                path.lineTo(cx + ctx.dp(3.5f), cy - ctx.dp(2.5f))
                c.drawPath(path, tick)
                c.restore()
            }
        }
    }
}
