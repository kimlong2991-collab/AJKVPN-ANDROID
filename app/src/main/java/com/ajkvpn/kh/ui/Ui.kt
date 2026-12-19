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
        val d = GradientDrawable()
        d.shape = GradientDrawable.RECTANGLE
        d.cornerRadius = r
        d.setColor(color)
        glassEdge(d, color)
        return d
    }

    fun corners(color: Int, tl: Float, tr: Float, br: Float, bl: Float): GradientDrawable {
        val d = GradientDrawable()
        d.shape = GradientDrawable.RECTANGLE
        d.cornerRadii = floatArrayOf(tl, tl, tr, tr, br, br, bl, bl)
        d.setColor(color)
        glassEdge(d, color)
        return d
    }

    /**
     * Liquid Glass: a see-through surface (a theme card colour with alpha) gets a thin light edge, like the rim of glass.
     * Solid colours (other themes, ripple masks) are left alone.
     */
    private fun glassEdge(d: GradientDrawable, color: Int) {
        val p = Themes.current
        val a = Color.alpha(color)
        if (!p.glass || a == 0 || a == 255) return
        val px = Math.max(1, Math.round(android.content.res.Resources.getSystem().displayMetrics.density))
        d.setStroke(px, if (p.dark) alpha(Color.WHITE, .16f) else alpha(Color.WHITE, .75f))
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
            "bg" -> v.setBackgroundColor(if (p.glass) Color.TRANSPARENT else p.bg)   // glass: the window's moving background shows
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
            )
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
