package com.ajkvpn.kh.ui

import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Animatable
import android.graphics.drawable.Drawable
import android.view.animation.LinearInterpolator
import androidx.core.graphics.ColorUtils
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/**
 * "Liquid Glass" background: a soft base gradient with large, blurred colour blobs (the theme's two accent colours plus
 * two companions) that drift slowly, so the see-through cards and sheets on top look like frosted glass over moving
 * light. One 24 s loop, drawn at the display's frame rate only while the window is visible (setVisible); a few radial
 * gradients per frame, done by the GPU.
 */
class LiquidBackground(private var p: Palette) : Drawable(), Animatable {
    private val base = Paint(Paint.ANTI_ALIAS_FLAG)
    private val blob = Paint(Paint.ANTI_ALIAS_FLAG)
    private var t = 0f
    private var lastFrame = 0L
    private val rect = RectF()
    private val anim = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 24_000
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener {
            // ~30 frames a second is plenty for this slow drift and halves the work of 60 / 120 Hz screens
            val now = android.os.SystemClock.uptimeMillis()
            if (now - lastFrame >= 33) { lastFrame = now; t = it.animatedValue as Float; invalidateSelf() }
        }
    }

    fun setPalette(n: Palette) {
        p = n
        invalidateSelf()
    }

    override fun draw(c: Canvas) {
        rect.set(bounds)
        paint(c, rect, p, t, base, blob)
    }

    override fun setVisible(visible: Boolean, restart: Boolean): Boolean {
        val changed = super.setVisible(visible, restart)
        if (visible) start() else stop()            // no frames while the app is in the background
        return changed
    }

    override fun start() { if (!anim.isStarted) anim.start() else if (anim.isPaused) anim.resume() }
    override fun stop() { if (anim.isRunning) anim.pause() }
    override fun isRunning() = anim.isRunning && !anim.isPaused
    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(cf: ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.OPAQUE

    companion object {
        /** Draws the background into [r] at loop position [t] (0..1); also used for the theme preview tiles. */
        fun paint(c: Canvas, r: RectF, p: Palette, t: Float = 0.15f, base: Paint = Paint(Paint.ANTI_ALIAS_FLAG), blob: Paint = Paint(Paint.ANTI_ALIAS_FLAG)) {
            val w = r.width()
            val h = r.height()
            if (w <= 0f || h <= 0f) return
            val top = p.bg
            val bottom = if (p.dark) ColorUtils.blendARGB(p.bg, p.b, 0.18f) else ColorUtils.blendARGB(p.bg, p.a, 0.10f)
            base.shader = LinearGradient(r.left, r.top, r.left, r.bottom, top, bottom, Shader.TileMode.CLAMP)
            c.drawRect(r, base)
            val strength = if (p.dark) 0.55f else 0.42f
            val third = ColorUtils.blendARGB(p.a, Color.parseColor("#ff5fa2"), 0.55f)
            val fourth = ColorUtils.blendARGB(p.b, Color.parseColor("#2ee6d6"), 0.5f)
            val size = max(w, h)
            val a = (2 * PI * t).toFloat()
            // x, y (fractions), radius (fraction of the longer side), colour, phase
            blobAt(c, r, w * (0.18f + 0.10f * cos(a)), h * (0.20f + 0.06f * sin(a)), size * 0.55f, p.a, strength, blob)
            blobAt(c, r, w * (0.85f + 0.08f * sin(a + 1.3f)), h * (0.32f + 0.08f * cos(a + 1.3f)), size * 0.50f, p.b, strength, blob)
            blobAt(c, r, w * (0.30f + 0.12f * sin(a + 2.6f)), h * (0.78f + 0.06f * cos(a + 2.6f)), size * 0.52f, third, strength * 0.85f, blob)
            blobAt(c, r, w * (0.80f + 0.10f * cos(a + 4.0f)), h * (0.92f + 0.05f * sin(a + 4.0f)), size * 0.45f, fourth, strength * 0.75f, blob)
        }

        private fun blobAt(c: Canvas, r: RectF, x: Float, y: Float, rad: Float, color: Int, strength: Float, paint: Paint) {
            val cx = r.left + x
            val cy = r.top + y
            paint.shader = RadialGradient(cx, cy, rad,
                intArrayOf(ColorUtils.setAlphaComponent(color, (255 * strength).toInt()), ColorUtils.setAlphaComponent(color, (255 * strength * 0.35f).toInt()), Color.TRANSPARENT),
                floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP)
            c.drawCircle(cx, cy, rad, paint)
        }
    }
}
