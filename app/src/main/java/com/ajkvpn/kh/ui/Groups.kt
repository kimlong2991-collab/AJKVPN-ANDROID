package com.ajkvpn.kh.ui

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.LayerDrawable
import android.text.TextUtils
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.widget.ImageViewCompat
import com.ajkvpn.kh.R

/**
 * Horizontal, scrollable folder bar: "All" + one pill per group with its server count.
 * The picked pill is a gradient with a soft glow; picking scrolls it to the middle.
 */
class GroupChips @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) :
    HorizontalScrollView(ctx, attrs), Skinnable {

    class Item(val id: String?, val label: String, val count: Int)

    private val row = LinearLayout(ctx)
    private val chips = ArrayList<Chip>()
    private var ids: List<String?> = emptyList()
    private var items: List<Item> = emptyList()
    private var sel: String? = null
    private var pal: Palette = Themes.current

    var onPick: ((String?) -> Unit)? = null
    var onLong: ((String, View) -> Unit)? = null

    init {
        isHorizontalScrollBarEnabled = false
        overScrollMode = OVER_SCROLL_NEVER
        row.orientation = LinearLayout.HORIZONTAL
        addView(row, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    fun update(list: List<Item>, selected: String?) {
        val newIds = list.map { it.id }
        val prevSel = sel
        sel = selected
        items = list
        val rebuilt = newIds != ids
        if (rebuilt) {
            val old = ids.toSet()
            ids = newIds
            row.removeAllViews()
            chips.clear()
            list.forEachIndexed { i, item ->
                val c = Chip(context, item.id)
                c.setOnClickListener { onPick?.invoke(item.id) }
                c.setOnLongClickListener {
                    val gid = item.id
                    if (gid != null) {
                        onLong?.invoke(gid, c)
                        true
                    } else false
                }
                chips.add(c)
                val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                if (i > 0) lp.marginStart = context.dpi(8)
                row.addView(c, lp)
                if (old.isNotEmpty() && item.id !in old) pop(c)       // a new folder pops in
            }
        }
        chips.forEachIndexed { i, c -> c.bind(list[i], pal, c.gid == selected) }
        if (prevSel != selected) {
            chips.firstOrNull { it.gid == selected }?.let { pop(it) }
        }
        if (prevSel != selected || rebuilt) scrollToSelected()
    }

    /** Pills fall in one after another (shown when the bar first appears). */
    fun cascade() {
        Anim.waterfall(chips, 0L, 45L, context.dp(12), 0f, 420L, 0.88f)
    }

    private fun pop(c: View) {
        c.animate().cancel()
        c.scaleX = 0.88f
        c.scaleY = 0.88f
        c.animate().scaleX(1f).scaleY(1f).setDuration(340).setInterpolator(OvershootInterpolator(3f)).start()
    }

    private fun scrollToSelected() {
        val c = chips.firstOrNull { it.gid == sel } ?: return
        post { smoothScrollTo(maxOf(0, row.left + c.left + c.width / 2 - width / 2), 0) }
    }

    override fun skin(p: Palette) {
        pal = p
        chips.forEachIndexed { i, c -> items.getOrNull(i)?.let { c.bind(it, p, c.gid == sel) } }
    }

    private class Chip(ctx: Context, val gid: String?) : LinearLayout(ctx) {
        private val icon = ImageView(ctx)
        private val label = TextView(ctx)
        private val count = TextView(ctx)
        private var key = ""
        private var keyPal: Palette? = null

        init {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ctx.dpi(12), ctx.dpi(8), ctx.dpi(13), ctx.dpi(8))
            isClickable = true
            isFocusable = true
            icon.setImageResource(if (gid == null) R.drawable.ic_grid else R.drawable.ic_folder)
            addView(icon, LinearLayout.LayoutParams(ctx.dpi(15), ctx.dpi(15)))
            label.textSize = 13.5f
            label.typeface = Typeface.DEFAULT_BOLD
            label.maxLines = 1
            label.maxWidth = ctx.dpi(150)
            label.ellipsize = TextUtils.TruncateAt.END
            addView(label, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = ctx.dpi(7)
            })
            count.textSize = 11.5f
            addView(count, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = ctx.dpi(6)
            })
        }

        fun bind(item: Item, p: Palette, on: Boolean) {
            val k = "${item.label}|${item.count}|$on"
            if (k == key && p === keyPal) return
            key = k
            keyPal = p
            FlagText.set(label, item.label)
            count.text = item.count.toString()
            val r = context.dp(99)
            background = if (on) Ui.grad(p.a, p.b, r) else Ui.rrect(p.card, r)
            elevation = if (on) context.dp(3) else 0f
            if (on) Ui.glow(this, Ui.alpha(p.a, .45f))
            label.setTextColor(if (on) Themes.onAccent(p) else p.tx)
            count.setTextColor(if (on) Ui.alpha(Themes.onAccent(p), .8f) else p.mut)
            ImageViewCompat.setImageTintList(icon, ColorStateList.valueOf(if (on) Themes.onAccent(p) else p.a))
        }

        override fun setPressed(pressed: Boolean) {
            super.setPressed(pressed)
            animate().scaleX(if (pressed) 0.95f else 1f).scaleY(if (pressed) 0.95f else 1f).setDuration(110).start()
        }
    }
}

/** Round check mark for pick lists: ring when off, gradient disc with a tick that pops in when on. */
class CheckDot(ctx: Context) : View(ctx), Skinnable {
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = ctx.dp(2)
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val tick = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.WHITE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = ctx.dp(2)
    }
    private val path = Path()
    private var t = 0f
    private var pal: Palette = Themes.current
    private var anim: ValueAnimator? = null

    fun put(on: Boolean, animate: Boolean = true) {
        anim?.cancel()
        val target = if (on) 1f else 0f
        if (!animate) {
            t = target
            invalidate()
            return
        }
        val a = ValueAnimator.ofFloat(t, target)
        a.duration = 320
        a.interpolator = if (on) OvershootInterpolator(2.4f) else DecelerateInterpolator()
        a.addUpdateListener {
            t = it.animatedValue as Float
            invalidate()
        }
        anim = a
        a.start()
    }

    override fun skin(p: Palette) {
        pal = p
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val r = minOf(width, height) / 2f - context.dp(2)
        ring.color = Ui.alpha(pal.mut, .6f)
        c.drawCircle(cx, cy, r, ring)
        if (t > 0.01f) {
            c.save()
            c.scale(t, t, cx, cy)
            fill.shader = LinearGradient(cx - r, cy - r, cx + r, cy + r, pal.a, pal.b, Shader.TileMode.CLAMP)
            c.drawCircle(cx, cy, r + context.dp(1), fill)
            path.reset()
            path.moveTo(cx - r * 0.42f, cy + r * 0.02f)
            path.lineTo(cx - r * 0.1f, cy + r * 0.34f)
            path.lineTo(cx + r * 0.46f, cy - r * 0.3f)
            c.drawPath(path, tick)
            c.restore()
        }
    }
}

/** A row in a pick list: icon tile, title, optional sub line and a [CheckDot]. */
class PickRow(
    ctx: Context,
    iconRes: Int,
    label: String,
    sub: String?,
    showDot: Boolean = true
) : LinearLayout(ctx), Skinnable {
    private val box = FrameLayout(ctx)
    private val icon = ImageView(ctx)
    private val title = TextView(ctx)
    private val subtitle = FitTextView(ctx)
    private val dot = CheckDot(ctx)
    private var pal: Palette = Themes.current

    var checked: Boolean = false
        private set

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(ctx.dpi(12), ctx.dpi(10), ctx.dpi(12), ctx.dpi(10))
        isClickable = true
        isFocusable = true
        icon.setImageResource(iconRes)
        box.addView(icon, FrameLayout.LayoutParams(ctx.dpi(20), ctx.dpi(20), Gravity.CENTER))
        addView(box, LinearLayout.LayoutParams(ctx.dpi(38), ctx.dpi(38)))

        val col = LinearLayout(ctx)
        col.orientation = VERTICAL
        FlagText.set(title, label)
        title.textSize = 14.5f
        title.typeface = Typeface.DEFAULT_BOLD
        title.maxLines = 1
        title.ellipsize = TextUtils.TruncateAt.END
        col.addView(title, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        if (!sub.isNullOrEmpty()) {
            FlagText.set(subtitle, sub)
            subtitle.textSize = 12f
            subtitle.maxLines = 1
            subtitle.ellipsize = TextUtils.TruncateAt.END
            col.addView(subtitle, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = ctx.dpi(12) })
        if (showDot) {
            addView(dot, LinearLayout.LayoutParams(ctx.dpi(24), ctx.dpi(24)).apply { marginStart = ctx.dpi(10) })
        }
        paint()
    }

    fun setChecked(v: Boolean, animate: Boolean = true) {
        checked = v
        dot.put(v, animate)
        paint()
    }

    override fun skin(p: Palette) {
        pal = p
        paint()
    }

    private fun paint() {
        val ctx = context
        val r = ctx.dp(14)
        val base: Drawable = if (checked) {
            LayerDrawable(
                arrayOf<Drawable>(
                    Ui.rrect(pal.card2, r),
                    Ui.grad(Ui.alpha(pal.a, .22f), Ui.alpha(pal.b, .12f), r)
                )
            )
        } else {
            Ui.rrect(pal.card2, r)
        }
        background = Ui.ripple(Ui.alpha(pal.tx, .08f), r, base)
        box.background = if (checked) Ui.grad(pal.a, pal.b, ctx.dp(11)) else Ui.rrect(pal.card, ctx.dp(11))
        ImageViewCompat.setImageTintList(icon, ColorStateList.valueOf(if (checked) Themes.onAccent(pal) else pal.a))
        title.setTextColor(pal.tx)
        subtitle.setTextColor(pal.mut)
    }
}

/** ScrollView that stops growing at [maxH] (lists inside bottom sheets scroll instead of covering the screen). */
class MaxHeightScrollView(ctx: Context) : ScrollView(ctx) {
    var maxH = 0

    override fun onMeasure(w: Int, h: Int) {
        if (maxH > 0) {
            val size = MeasureSpec.getSize(h)
            val cap = if (size > 0) minOf(size, maxH) else maxH
            super.onMeasure(w, MeasureSpec.makeMeasureSpec(cap, MeasureSpec.AT_MOST))
        } else {
            super.onMeasure(w, h)
        }
    }
}
