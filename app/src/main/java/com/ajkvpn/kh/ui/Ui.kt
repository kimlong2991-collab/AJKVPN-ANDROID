package com.ajkvpn.kh.ui

import com.ajkvpn.kh.L10n
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.core.widget.ImageViewCompat

fun Context.dp(v: Number): Float = v.toFloat() * resources.displayMetrics.density
fun Context.dpi(v: Number): Int = Math.round(dp(v))

/** Views that repaint themselves from a palette. */
interface Skinnable {
    fun skin(p: Palette)
}

object Ui {
    val OK: Int = 0xFF2EE6A6.toInt()
    val OK2: Int = 0xFF19C98F.toInt()
    val BAD: Int = 0xFFFF5D7A.toInt()
    val WARN: Int = 0xFFFFC857.toInt()

    fun alpha(c: Int, f: Float): Int = ColorUtils.setAlphaComponent(c, (f * 255f).toInt())

    fun rrect(color: Int, r: Float): GradientDrawable {
        depth(color, FloatArray(8) { r })?.let { return it }
        val d = GradientDrawable()
        d.shape = GradientDrawable.RECTANGLE
        d.cornerRadius = r
        d.setColor(color)
        return d
    }

    fun corners(color: Int, tl: Float, tr: Float, br: Float, bl: Float): GradientDrawable {
        val radii = floatArrayOf(tl, tl, tr, tr, br, br, bl, bl)
        depth(color, radii)?.let { return it }
        val d = GradientDrawable()
        d.shape = GradientDrawable.RECTANGLE
        d.cornerRadii = radii
        d.setColor(color)
        return d
    }

    /** Popups, dialogs, small boxes: a plain rounded shape in every theme (they float with their own elevation). */
    fun plain(color: Int, r: Float): GradientDrawable = panel(color, r, r, r, r)

    /** Edge-to-edge panels (footer, drawer, sheets): always a plain shape, also in the depth themes. */
    fun panel(color: Int, tl: Float, tr: Float, br: Float, bl: Float): GradientDrawable {
        val d = GradientDrawable()
        d.shape = GradientDrawable.RECTANGLE
        d.cornerRadii = floatArrayOf(tl, tl, tr, tr, br, br, bl, bl)
        d.setColor(color)
        val p = Themes.current
        if (p.style == Palette.STYLE_SPATIAL) {        // Spatial: a thin light rim on the panel's edge
            val px = Math.max(1, Math.round(android.content.res.Resources.getSystem().displayMetrics.density))
            d.setStroke(px, if (p.dark) alpha(Color.WHITE, .10f) else alpha(Color.BLACK, .06f))
        }
        return d
    }

    /**
     * Spatial / Neumorphism: the theme's own card colours become depth surfaces (card = raised, card2 = flat / pressed in).
     * Any other colour (ripple masks, chips, overlays) stays a plain shape.
     */
    private fun depth(color: Int, radii: FloatArray): GradientDrawable? {
        val p = Themes.current
        if (!p.depth) return null
        if (color != p.card && color != p.card2) return null
        val raised = color == p.card                  // card: raised / floating; card2: pressed in (Neumorphism) or flat (Spatial)
        return DepthDrawable(p.style, color, radii, p.dark, raised)
    }

    /** Room a raised surface of the current theme leaves around its face (for overlays drawn on top of it). */
    fun depthInset(raised: Boolean = true): Int = Math.round(DepthDrawable.insetOf(Themes.current.style, raised))

    /** [base] (a theme card) with [overlay] on its face: in the depth themes the overlay keeps off the shadow area. */
    fun onFace(base: Drawable, overlay: Drawable): LayerDrawable {
        val l = LayerDrawable(arrayOf(base, overlay))
        val i = depthInset()
        if (i > 0) l.setLayerInset(1, i, i, i, i)
        return l
    }

    /** Touch ripple of a card, kept on its face in the depth themes. */
    fun faceRipple(color: Int, r: Float): Drawable {
        val i = depthInset()
        val rp = ripple(color, r)
        return if (i > 0) android.graphics.drawable.InsetDrawable(rp, i) else rp
    }

    /** Spatial: a card sinks a little while pressed (no effect on other themes). */
    fun pressDepth(v: View) {
        if (Themes.current.style != Palette.STYLE_SPATIAL) { v.stateListAnimator = null; return }
        val sl = android.animation.StateListAnimator()
        fun to(s: Float) = android.animation.AnimatorSet().apply {
            playTogether(android.animation.ObjectAnimator.ofFloat(v, View.SCALE_X, s), android.animation.ObjectAnimator.ofFloat(v, View.SCALE_Y, s))
            duration = 140
            interpolator = android.view.animation.DecelerateInterpolator()
        }
        sl.addState(intArrayOf(android.R.attr.state_pressed), to(0.975f))
        sl.addState(intArrayOf(), to(1f))
        v.stateListAnimator = sl
    }

    /** The web UI's --g: 135deg gradient from a to b. */
    fun grad(a: Int, b: Int, r: Float): GradientDrawable {
        val d = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(a, b))
        d.shape = GradientDrawable.RECTANGLE
        d.cornerRadius = r
        return d
    }

    fun gradOval(a: Int, b: Int): GradientDrawable {
        val d = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(a, b))
        d.shape = GradientDrawable.OVAL
        return d
    }

    fun oval(color: Int): GradientDrawable {
        val d = GradientDrawable()
        d.shape = GradientDrawable.OVAL
        d.setColor(color)
        return d
    }

    /** Selected-card marker: 4dp wide, rounded on the right. */
    fun bar(a: Int, b: Int, r: Float): GradientDrawable {
        val d = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(a, b))
        d.shape = GradientDrawable.RECTANGLE
        d.cornerRadii = floatArrayOf(0f, 0f, r, r, r, r, 0f, 0f)
        return d
    }

    fun ripple(color: Int, r: Float, content: Drawable? = null): RippleDrawable =
        RippleDrawable(ColorStateList.valueOf(color), content, rrect(Color.WHITE, r))

    fun tint(v: View, color: Int) {
        if (v is ImageView) ImageViewCompat.setImageTintList(v, ColorStateList.valueOf(color))
    }

    /** Coloured glow (box-shadow in the web UI). API 28+; older versions keep the default shadow. */
    fun glow(v: View, color: Int) {
        if (Build.VERSION.SDK_INT >= 28) {
            v.outlineSpotShadowColor = color
            v.outlineAmbientShadowColor = color
        }
    }

    /**
     * Paints a view tree from tags set in the layouts:
     * bg, tx, mut, ic_tx, ic_mut, ic_a, icon, input, btn, ghost, logo, logo_l, logo_ring, row, banner, link.
     */
    fun skin(v: View, p: Palette) {
        if (v is Skinnable) v.skin(p)
        L10n.style(v)                       // Khmer: no letter spacing, Khmer font
        val c = v.context
        when (v.tag) {
            "bg" -> v.setBackgroundColor(if (p.style == Palette.STYLE_SPATIAL) Color.TRANSPARENT else p.bg)   // Spatial: the window's spotlight background shows
            "tx" -> (v as? TextView)?.setTextColor(p.tx)
            "mut" -> (v as? TextView)?.setTextColor(p.mut)
            "ic_tx" -> tint(v, p.tx)
            "ic_mut" -> tint(v, p.mut)
            "ic_a" -> if (v is TextView) v.setTextColor(p.a) else tint(v, p.a)
            "icon" -> v.background = ripple(p.card, c.dp(12))
            "input" -> if (v is EditText) skinInput(v, p)
            "btn" -> {
                (v as? TextView)?.setTextColor(Color.WHITE)
                v.background = ripple(alpha(Color.WHITE, .25f), c.dp(14), grad(p.a, p.b, c.dp(14)))
            }
            "ghost" -> {
                (v as? TextView)?.setTextColor(p.tx)
                v.background = ripple(alpha(p.tx, .12f), c.dp(14), rrect(p.card2, c.dp(14)))
            }
            "logo" -> {
                (v as? TextView)?.setTextColor(Color.WHITE)
                v.background = grad(p.a, p.b, c.dp(12))
                glow(v, alpha(p.a, .33f))
            }
            "logo_l" -> {
                (v as? TextView)?.setTextColor(Color.WHITE)
                v.background = grad(p.a, p.b, c.dp(20))
                glow(v, alpha(p.a, .33f))
            }
            "logo_ring", "logo_ring_card" -> {
                // round logo: 2 dp gradient ring (theme colours), thin gap in the background colour, logo clipped to a circle
                val gap = c.dpi(2)
                val ring = LayerDrawable(arrayOf<Drawable>(gradOval(p.a, p.b), oval(if (v.tag == "logo_ring_card") p.card else p.bg)))
                ring.setLayerInset(1, gap, gap, gap, gap)
                v.background = ring
                glow(v, alpha(p.a, .33f))
                (v as? ViewGroup)?.getChildAt(0)?.let { img ->
                    img.outlineProvider = object : android.view.ViewOutlineProvider() {
                        override fun getOutline(view: View, outline: android.graphics.Outline) {
                            outline.setOval(0, 0, view.width, view.height)
                        }
                    }
                    img.clipToOutline = true
                }
            }
            "row" -> v.background = rrect(p.card2, c.dp(14))
            "banner" -> v.background = LayerDrawable(
                arrayOf<Drawable>(
                    rrect(p.card, c.dp(14)),
                    grad(alpha(p.a, .18f), alpha(p.b, .11f), c.dp(14))
                )
            ).also { val i = depthInset(); if (i > 0) it.setLayerInset(1, i, i, i, i) }
            "link" -> {
                (v as? TextView)?.setTextColor(p.mut)
                v.background = rrect(p.card2, c.dp(12))
            }
        }
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) skin(v.getChildAt(i), p)
        }
    }

    private fun skinInput(e: EditText, p: Palette) {
        val c = e.context
        e.setTextColor(p.tx)
        e.setHintTextColor(alpha(p.mut, .7f))
        e.highlightColor = alpha(p.a, .3f)
        val ring = rrect(p.card2, c.dp(12))
        ring.setStroke(c.dpi(2), alpha(p.a, .53f))
        val sl = StateListDrawable()
        sl.addState(intArrayOf(android.R.attr.state_focused), ring)
        sl.addState(intArrayOf(), rrect(p.card2, c.dp(12)))
        e.background = sl
    }
}
