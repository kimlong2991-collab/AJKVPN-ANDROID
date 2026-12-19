package com.ajkvpn.kh.ui

import android.content.res.Resources
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import androidx.core.graphics.ColorUtils

/**
 * Surfaces of the depth themes, drawn instead of a flat rounded rectangle (Ui.rrect / Ui.corners pick it for the theme's
 * card colours). It stays a GradientDrawable, so code that adds a stroke (focused input) keeps working.
 *
 *  SPATIAL, raised (card):  floats above the background: a soft shadow below it, light falling from above (the face is a
 *                           little lighter at the top) and a thin bright rim on the upper edge, like visionOS windows.
 *  SPATIAL, flat (card2):   inputs / rows inside a card: same light from above and rim, no shadow.
 *  NEU, raised (card):      Neumorphism: pushed out of the same-coloured surface, a light shadow up-left and a dark
 *                           shadow down-right, a slightly convex face.
 *  NEU, inset (card2):      pressed into the surface (inputs, rows): inner shadows on the opposite sides.
 *
 * Shadows are drawn as a few stacked, fading rounded rectangles inside the drawable's own bounds (the face is inset by
 * [inset]), so they need no software layer and look the same from Android 5 to 16.
 */
class DepthDrawable(
    private val style: Int,
    private val face: Int,
    private val radii: FloatArray,
    private val dark: Boolean,
    private val raised: Boolean
) : GradientDrawable() {
    private val d = Resources.getSystem().displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val r = RectF()
    private val tmp = RectF()
    private var strokeW = 0
    private var strokeC = 0

    init {
        shape = RECTANGLE
        cornerRadii = radii
        setColor(face)
    }

    /** Space between the drawable's bounds and the face (the shadow lives there). */
    val inset: Float get() = insetOf(style, raised, d)

    override fun setStroke(width: Int, color: Int) {
        super.setStroke(width, color)
        strokeW = width
        strokeC = color
    }

    override fun draw(c: Canvas) {
        val b = bounds
        val i = inset
        r.set(b.left + i, b.top + i, b.right - i, b.bottom - i)
        if (style == Palette.STYLE_SPATIAL && raised) r.bottom -= 2 * d     // more room below: the shadow falls downwards
        if (r.width() <= 0f || r.height() <= 0f) return
        when (style) {
            Palette.STYLE_NEU -> if (raised) neuRaised(c) else neuInset(c)
            else -> spatial(c)
        }
        if (strokeW > 0) {
            paint.shader = null
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = strokeW.toFloat()
            paint.color = strokeC
            tmp.set(r); tmp.inset(strokeW / 2f, strokeW / 2f)
            path.reset(); path.addRoundRect(tmp, radii, Path.Direction.CW)
            c.drawPath(path, paint)
            paint.style = Paint.Style.FILL
        }
    }

    private fun roundRect(c: Canvas, rect: RectF, color: Int, grow: Float = 0f) {
        tmp.set(rect); tmp.inset(-grow, -grow)
        val g = radii.map { if (it > 0f) it + grow else it }.toFloatArray()
        path.reset(); path.addRoundRect(tmp, g, Path.Direction.CW)
        paint.shader = null
        paint.color = color
        c.drawPath(path, paint)
    }

    /** Soft shadow of the face shape moved by (dx, dy): [layers] growing, fading rounded rectangles. */
    private fun softShadow(c: Canvas, dx: Float, dy: Float, spread: Float, color: Int, layers: Int = 6) {
        val base = Color.alpha(color)
        for (k in layers - 1 downTo 0) {
            val f = (k + 1).toFloat() / layers
            val a = (base * (1f - f + 1f / layers) / layers * 2.2f).toInt().coerceIn(0, 255)
            tmp.set(r); tmp.offset(dx, dy)
            val rect = RectF(tmp)
            roundRect(c, rect, ColorUtils.setAlphaComponent(color, a), spread * f)
        }
    }

    // ------------------------------------------------------------------ Spatial & Depth
    private fun spatial(c: Canvas) {
        if (raised) softShadow(c, 0f, 3 * d, 6 * d, if (dark) 0x8C000000.toInt() else 0x30101830)
        // face: light from above
        val top = ColorUtils.blendARGB(face, Color.WHITE, if (dark) 0.07f else 0.02f)
        val bottom = ColorUtils.blendARGB(face, Color.BLACK, if (dark) 0.04f else 0.015f)
        path.reset(); path.addRoundRect(r, radii, Path.Direction.CW)
        paint.style = Paint.Style.FILL
        paint.shader = LinearGradient(0f, r.top, 0f, r.bottom, top, bottom, Shader.TileMode.CLAMP)
        c.drawPath(path, paint)
        // rim: bright on the upper edge, gone by the middle
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = Math.max(1f, d)
        tmp.set(r); tmp.inset(paint.strokeWidth / 2, paint.strokeWidth / 2)
        path.reset(); path.addRoundRect(tmp, radii, Path.Direction.CW)
        val rim = if (dark) 0x40FFFFFF else 0xE6FFFFFF.toInt()
        val low = if (dark) 0x0AFFFFFF else 0x14000000
        paint.shader = LinearGradient(0f, r.top, 0f, r.bottom, intArrayOf(rim, low, low), floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP)
        c.drawPath(path, paint)
        paint.style = Paint.Style.FILL
        paint.shader = null
    }

    // ------------------------------------------------------------------ Neumorphism
    private fun neuRaised(c: Canvas) {
        // each shadow stays on its own side (spread no wider than the offset), as in CSS neumorphism:
        // dark down-right, light up-left
        val o = 3.5f * d
        softShadow(c, -o, -o, 3.5f * d, ColorUtils.setAlphaComponent(ColorUtils.blendARGB(face, Color.WHITE, if (dark) 0.09f else 0.90f), if (dark) 200 else 235))
        softShadow(c, o, o, 3.5f * d, ColorUtils.setAlphaComponent(ColorUtils.blendARGB(face, Color.BLACK, if (dark) 0.50f else 0.22f), if (dark) 210 else 170))
        // slightly convex face: lighter up-left, darker down-right
        path.reset(); path.addRoundRect(r, radii, Path.Direction.CW)
        paint.style = Paint.Style.FILL
        paint.shader = LinearGradient(r.left, r.top, r.right, r.bottom,
            ColorUtils.blendARGB(face, Color.WHITE, if (dark) 0.03f else 0.25f),
            ColorUtils.blendARGB(face, Color.BLACK, if (dark) 0.08f else 0.03f), Shader.TileMode.CLAMP)
        c.drawPath(path, paint)
        paint.shader = null
    }

    private fun neuInset(c: Canvas) {
        path.reset(); path.addRoundRect(r, radii, Path.Direction.CW)
        paint.shader = null
        paint.style = Paint.Style.FILL
        paint.color = face
        c.drawPath(path, paint)
        // inner shadows: dark from the top-left edge, light from the bottom-right edge, clipped to the face
        c.save()
        c.clipPath(path)
        val darkC = ColorUtils.blendARGB(face, Color.BLACK, if (dark) 0.50f else 0.22f)
        val lightC = ColorUtils.blendARGB(face, Color.WHITE, if (dark) 0.08f else 0.80f)
        innerEdge(c, darkC, 1f)
        innerEdge(c, lightC, -1f)
        c.restore()
    }

    /** Inner shadow along two sides: a thick outline of the face moved towards the opposite corner, faded in steps. */
    private fun innerEdge(c: Canvas, color: Int, dir: Float) {
        val steps = 5
        paint.style = Paint.Style.STROKE
        for (k in 0 until steps) {
            val w = (k + 1) * 1.6f * d
            paint.strokeWidth = w
            paint.color = ColorUtils.setAlphaComponent(color, (110 / steps * (steps - k) / 2).coerceIn(0, 255))
            tmp.set(r); tmp.offset(dir * 2 * d, dir * 2 * d)
            tmp.inset(-w / 2, -w / 2)
            val g = radii.map { if (it > 0f) it + w / 2 else it }.toFloatArray()
            path.reset(); path.addRoundRect(tmp, g, Path.Direction.CW)
            c.drawPath(path, paint)
        }
        paint.style = Paint.Style.FILL
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT

    companion object {
        fun insetOf(style: Int, raised: Boolean, density: Float = Resources.getSystem().displayMetrics.density): Float = when {
            style == Palette.STYLE_NEU && raised -> 7 * density
            style == Palette.STYLE_NEU -> 1 * density
            style == Palette.STYLE_SPATIAL && raised -> 5 * density
            else -> 0f
        }

        /** Spatial & Depth window background: a soft spotlight from above and a darker rim, like a room around the UI. */
        fun spatialBackground(p: Palette): Drawable = object : Drawable() {
            private val pt = Paint(Paint.ANTI_ALIAS_FLAG)
            override fun draw(c: Canvas) {
                val b = bounds
                val w = b.width().toFloat(); val h = b.height().toFloat()
                pt.shader = LinearGradient(0f, 0f, 0f, h, p.bg, ColorUtils.blendARGB(p.bg, Color.BLACK, if (p.dark) 0.35f else 0.06f), Shader.TileMode.CLAMP)
                c.drawRect(b, pt)
                val glow = ColorUtils.setAlphaComponent(ColorUtils.blendARGB(p.a, p.b, 0.4f), if (p.dark) 70 else 40)
                pt.shader = RadialGradient(w * 0.5f, h * 0.08f, Math.max(w, h) * 0.75f, glow, Color.TRANSPARENT, Shader.TileMode.CLAMP)
                c.drawRect(b, pt)
            }
            override fun setAlpha(alpha: Int) {}
            override fun setColorFilter(cf: android.graphics.ColorFilter?) {}
            @Deprecated("Deprecated in Java")
            override fun getOpacity() = PixelFormat.OPAQUE
        }
    }
}
