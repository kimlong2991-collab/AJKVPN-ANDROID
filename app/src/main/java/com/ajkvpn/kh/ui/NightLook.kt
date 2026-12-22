package com.ajkvpn.kh.ui

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.TextView
import com.ajkvpn.kh.R

/**
 * The parts of the "AnajakVPN" theme that are more than colours: glass cards, night sheets, coloured menu tiles, the
 * glossy power button (red = off, amber = connecting, green = on) and its font. Every other theme is left as it is.
 */
object NightLook {
    const val ID = "anajak"

    val GOLD: Int = 0xFFFFD600.toInt()
    private val LINE = 0xFF232A38.toInt()

    /** off, connecting, on: start and end colour of the button (the start colour is also the light around it). */
    val ORB1 = intArrayOf(0xFFEF4444.toInt(), 0xFFF59E0B.toInt(), 0xFF44E286.toInt())
    val ORB2 = intArrayOf(0xFFFF6B6B.toInt(), 0xFFFFD54A.toInt(), 0xFF2FCB6F.toInt())

    fun on(p: Palette) = p.id == ID

    // ---- surfaces
    /** A card: glass in this theme, a plain rounded box in the others. */
    fun card(p: Palette, r: Float, density: Float): Drawable = if (on(p)) GlassCard(p.card, r, density) else Ui.rrect(p.card, r)

    /** Small header buttons: a soft sheen with a hairline. */
    fun tile(r: Float, density: Float): GradientDrawable =
        GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0x24FFFFFF, 0x0AFFFFFF)).apply {
            cornerRadius = r
            setStroke(Math.max(1, density.toInt()), 0x2EFFFFFF)
        }

    /** Bottom sheets and the side menu; corner radii: top left, top right, bottom right, bottom left. */
    fun sheet(tl: Float, tr: Float, br: Float, bl: Float, density: Float, see: Int): GradientDrawable =
        GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0xFF0B0E14.toInt(), 0xFF161B25.toInt())).apply {
            cornerRadii = floatArrayOf(tl, tl, tr, tr, br, br, bl, bl)
            setStroke(Math.max(1, density.toInt()), LINE)
            alpha = see
        }

    /** Inner rows and inputs. */
    fun row(color: Int, r: Float, density: Float): GradientDrawable =
        Ui.rrect(color, r).apply { setStroke(Math.max(1, density.toInt()), LINE) }

    /** The screen behind a sheet is blurred (Android 12+, when the phone can do it). */
    fun blurBehind(w: Window?) {
        if (w == null || Build.VERSION.SDK_INT < 31) return
        try {
            w.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
            val lp = w.attributes
            lp.blurBehindRadius = 36
            w.attributes = lp
        } catch (ignored: Exception) { }
    }

    /** Each menu entry has its own colour. */
    fun iconColor(res: Int): Int = when (res) {
        R.drawable.ic_paste -> 0xFF38BDF8
        R.drawable.ic_inbox -> 0xFF2DD4BF
        R.drawable.ic_add -> 0xFF22D3EE
        R.drawable.ic_palette -> 0xFFC084FC
        R.drawable.ic_sliders -> 0xFFF3B94D
        R.drawable.ic_refresh -> 0xFF3DDC97
        else -> 0xFF5B8CFF
    }.toInt()

    // ---- font: Dangrek (Khmer + Latin, assets/fonts/anajak.ttf, SIL Open Font License)
    private var font: Typeface? = null
    private var fontTried = false

    /** Puts the theme's font on [v], or gives back its own one. True = the theme's font is used. */
    fun font(v: TextView): Boolean {
        val own = v.getTag(R.id.own_typeface) as? Typeface
        if (Themes.shownId != ID) {
            if (own != null) {
                v.typeface = own
                v.setTag(R.id.own_typeface, null)
            }
            return false
        }
        if (v.typeface == Typeface.MONOSPACE) return false
        if (!fontTried) {
            fontTried = true
            font = try { Typeface.createFromAsset(v.context.applicationContext.assets, "fonts/anajak.ttf") } catch (e: Exception) { null }
        }
        val f = font ?: return false
        if (v.typeface !== f) {
            if (own == null) v.setTag(R.id.own_typeface, v.typeface ?: Typeface.DEFAULT)
            v.typeface = f
        }
        return true
    }

    /** [font] for a whole card of the server list. */
    fun fonts(v: View) {
        if (v is TextView) font(v)
        if (v is ViewGroup) for (i in 0 until v.childCount) fonts(v.getChildAt(i))
    }
}

/** Dark glass: a light edge from the upper left that fades out, and a reflection along the top. */
class GlassCard(private val color: Int, private val rad: Float, private val density: Float) : Drawable() {
    private val base = Paint(Paint.ANTI_ALIAS_FLAG)
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = Math.max(1f, density) }
    private val shine = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = Math.max(1f, density) }
    private val r = RectF()

    override fun onBoundsChange(b: android.graphics.Rect) {
        val l = b.left.toFloat(); val t = b.top.toFloat(); val rt = b.right.toFloat(); val bt = b.bottom.toFloat()
        if (rt <= l || bt <= t) return
        base.color = -1
        val a = Color.alpha(color)
        base.shader = LinearGradient(l, t, rt, bt, Ui.alpha(0xFF101218.toInt(), a / 255f), Ui.alpha(0xFF1A1C24.toInt(), a / 255f), Shader.TileMode.CLAMP)
        edge.shader = LinearGradient(l, t, rt, bt, intArrayOf(0x66FFFFFF, 0x1CFFFFFF, 0x10FFFFFF, 0x3DFFFFFF), floatArrayOf(0f, .35f, .65f, 1f), Shader.TileMode.CLAMP)
        val w = rt - l
        shine.shader = LinearGradient(l + w * .08f, 0f, l + w * .92f, 0f, intArrayOf(0x00FFFFFF, 0x59FFFFFF, 0x00FFFFFF), null, Shader.TileMode.CLAMP)
    }

    override fun draw(c: Canvas) {
        val h = edge.strokeWidth / 2f
        r.set(bounds)
        c.drawRoundRect(r, rad, rad, base)
        r.inset(h, h)
        c.drawRoundRect(r, rad - h, rad - h, edge)
        val w = bounds.width()
        c.drawLine(bounds.left + w * .08f, bounds.top + h, bounds.left + w * .92f, bounds.top + h, shine)
    }

    override fun getOutline(o: Outline) = o.setRoundRect(bounds, rad)
    override fun setAlpha(a: Int) { base.alpha = a; edge.alpha = a; shine.alpha = a }
    override fun setColorFilter(cf: ColorFilter?) { base.colorFilter = cf }
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/** The round power button: 145 degree gradient, a soft light at the upper left, a shade along the bottom. */
class Orb(private val c1: Int, private val c2: Int) : Drawable() {
    private val base = Paint(Paint.ANTI_ALIAS_FLAG)
    private val light = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shade = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onBoundsChange(b: android.graphics.Rect) {
        val w = b.width().toFloat(); val h = b.height().toFloat()
        if (w <= 0f || h <= 0f) return
        val l = b.left.toFloat(); val t = b.top.toFloat()
        base.shader = LinearGradient(l + w * .15f, t, l + w * .85f, t + h, c1, c2, Shader.TileMode.CLAMP)
        light.shader = RadialGradient(l + w * .32f, t + h * .25f, w * .41f, 0x73FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP)
        shade.shader = LinearGradient(0f, t + h * .6f, 0f, t + h, 0x00000000, 0x4D000000, Shader.TileMode.CLAMP)
    }

    override fun draw(c: Canvas) {
        val x = bounds.exactCenterX(); val y = bounds.exactCenterY(); val r = Math.min(bounds.width(), bounds.height()) / 2f
        c.drawCircle(x, y, r, base)
        c.drawCircle(x, y, r, light)
        c.drawCircle(x, y, r, shade)
    }

    override fun getOutline(o: Outline) = o.setOval(bounds)
    override fun setAlpha(a: Int) { base.alpha = a; light.alpha = a; shade.alpha = a }
    override fun setColorFilter(cf: ColorFilter?) { base.colorFilter = cf }
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
