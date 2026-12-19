package com.ajkvpn.kh.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import androidx.core.graphics.ColorUtils
import com.ajkvpn.kh.L10n

/**
 * Connecting with Cloudflare WARP on: phone -> your server -> Cloudflare -> internet. Dots run along the part being connected, a
 * finished part turns green with a check, a failed one red with a cross.
 */
class RouteView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs), Skinnable {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val rect = RectF()
    private val path = Path()
    private val u = context.dp(1)
    private var pal = Themes.current

    private var stage = 1                    // 1 = to the server, 2 = to Cloudflare, 3 = internet, 4 = connected
    private var percent = 0                  // stage 3
    private var failed = false
    private var moving = true                // false: animations are off in the phone's settings
    private var serverAt = 0L                // when the server / Cloudflare answered, for the green sweep
    private var cloudAt = 0L
    private var webAt = 0L
    private var title = ""

    /** [fresh]: the card was just opened, so steps that are already done are shown without the sweep. */
    fun show(stage: Int, percent: Int, kbps: Int, failed: Boolean, animate: Boolean, fresh: Boolean) {
        val t = SystemClock.uptimeMillis()
        if (fresh || stage < this.stage) { serverAt = 0L; cloudAt = 0L; webAt = 0L }
        if (stage >= 2 && (fresh || this.stage < 2)) serverAt = if (fresh) 0L else t
        if (stage >= 3 && (fresh || this.stage < 3)) cloudAt = if (fresh) 0L else t
        if (stage >= 4 && (fresh || this.stage < 4)) webAt = if (fresh) 0L else t
        this.stage = stage
        this.percent = percent
        this.failed = failed
        moving = animate
        title = if (stage == 3 && !failed && kbps > 0) L10n.f("Internet %d%% · %d kbps", percent, kbps) else L10n.t(
            when {
                failed && stage <= 1 -> "Server not connected"
                failed && stage >= 3 -> "No internet"
                failed -> "Cloudflare not connected"
                stage <= 1 -> "Connecting to your server…"
                stage == 2 -> "Connecting to Cloudflare…"
                stage == 3 -> "Waiting for internet…"
                else -> "Connected 100%"
            }
        )
        if (stage != 3 || kbps == 0) contentDescription = title        // a screen reader does not need every number
        invalidate()
    }

    override fun skin(p: Palette) {
        pal = p
        invalidate()
    }

    private fun mix(a: Int, b: Int, f: Float) = ColorUtils.blendARGB(a, b, f)

    /** 0..1 since [at], easing out; 1 when there is nothing to animate. */
    private fun since(now: Long, at: Long, ms: Long): Float {
        if (!moving || at == 0L) return 1f
        val f = ((now - at).toFloat() / ms).coerceIn(0f, 1f)
        return 1f - (1f - f) * (1f - f) * (1f - f)
    }

    override fun onDraw(c: Canvas) {
        val now = SystemClock.uptimeMillis()
        val w = width.toFloat()
        val p = pal
        fill.color = p.card
        rect.set(0f, 0f, w, height.toFloat())
        c.drawRoundRect(rect, 20 * u, 20 * u, fill)

        val ok = if (p.dark) Ui.OK else Ui.OK2
        val server = if (stage >= 2) since(now, serverAt, 500) else 0f
        val cloud = if (stage >= 3) since(now, cloudAt, 500) else 0f
        val web = if (stage >= 4) since(now, webAt, 600) else 0f

        text.typeface = Typeface.DEFAULT_BOLD
        text.textSize = 14 * u
        text.color = if (failed) Ui.BAD else if (stage >= 4) ok else p.tx
        c.drawText(title, w / 2, 26 * u, text)

        val y = 68 * u
        val x1 = w * 0.125f
        val x2 = w * 0.375f
        val x3 = w * 0.625f
        val x4 = w * 0.875f
        val gap = 28 * u
        link(c, now, x1 + gap, x2 - gap, y, server, stage == 1, p.a, p.a, ok)
        link(c, now, x2 + gap, x3 - gap, y, cloud, stage == 2, p.a, CLOUD, ok)
        link(c, now, x3 + gap, x4 - gap, y, web, stage == 3, CLOUD, p.b, ok)

        node(c, now, x1, y, 1f, false, false, ok, p.a, false)
        node(c, now, x2, y, server, stage == 1 && !failed, stage == 1 && failed, ok, p.a, true)
        node(c, now, x3, y, cloud, stage == 2 && !failed, stage == 2 && failed, ok, CLOUD, true)
        node(c, now, x4, y, web, stage == 3 && !failed, stage >= 3 && failed, ok, p.b, true, if (stage == 3) percent else 0)
        phone(c, x1, y, p.a)
        server(c, x2, y, p.a)
        cloud(c, x3, y, if (stage >= 2) CLOUD else mix(p.card2, CLOUD, .45f))
        globe(c, x4, y, if (stage >= 3) p.b else mix(p.card2, p.b, .45f))

        text.typeface = Typeface.DEFAULT
        text.textSize = 11.5f * u
        text.color = p.mut
        c.drawText(L10n.t("Phone"), x1, 112 * u, text)
        c.drawText(L10n.t("Your server"), x2, 112 * u, text)
        c.drawText("Cloudflare", x3, 112 * u, text)
        c.drawText("Internet", x4, 112 * u, text)

        val settled = failed || (stage >= 4 && web >= 1f)
        if (moving && isShown && !settled) postInvalidateOnAnimation()
    }

    /** One part of the way: a quiet track, dots running along it while connecting, green from left to right when done. */
    private fun link(c: Canvas, now: Long, a: Float, b: Float, y: Float, done: Float, active: Boolean, from: Int, to: Int, ok: Int) {
        line.strokeWidth = 3 * u
        line.color = mix(pal.card2, pal.mut, .18f)
        c.drawLine(a, y, b, y, line)
        if (done > 0f) {
            line.color = ok
            c.drawLine(a, y, a + (b - a) * done, y, line)
        }
        if (!active || failed) return
        for (i in 0 until DOTS) {
            val f = if (moving) ((now % RUN_MS) / RUN_MS.toFloat() + i / DOTS.toFloat()) % 1f else (i + .5f) / DOTS
            val edge = minOf(f, 1f - f) * 5f           // dots grow in and shrink out at the ends
            fill.color = mix(from, to, f)
            c.drawCircle(a + (b - a) * f, y, 3.2f * u * edge.coerceIn(0f, 1f), fill)
        }
    }

    private fun node(
        c: Canvas, now: Long, x: Float, y: Float, done: Float, active: Boolean, bad: Boolean, ok: Int, tint: Int, badge: Boolean,
        part: Int = 0
    ) {
        val r = 21 * u
        if (active && moving) {                        // soft ring going out
            val f = (now % 1400L) / 1400f
            fill.color = mix(pal.card, tint, .28f * (1f - f))
            c.drawCircle(x, y, r + 8 * u * f, fill)
        }
        if (badge && done > 0f && done < 1f) {         // it answered
            fill.color = mix(pal.card, ok, .45f * (1f - done))
            c.drawCircle(x, y, r + 11 * u * done, fill)
        }
        fill.color = pal.card2
        c.drawCircle(x, y, r, fill)
        line.strokeWidth = 2 * u
        line.color = if (bad) Ui.BAD else mix(mix(pal.card2, pal.mut, .3f), if (badge) ok else tint, done)
        c.drawCircle(x, y, r, line)
        if (active) {
            line.color = tint
            rect.set(x - r, y - r, x + r, y + r)
            if (part > 0) c.drawArc(rect, -90f, part * 3.6f, false, line)          // known progress instead of a spinner
            else c.drawArc(rect, if (moving) (now % 1000L) * .36f else -90f, 90f, false, line)
        }
        if (!badge || (done <= 0f && !bad)) return
        val s = if (bad) 1f else done
        val bx = x + 15.5f * u
        val by = y + 15.5f * u
        fill.color = pal.card
        c.drawCircle(bx, by, 10.5f * u * s, fill)
        fill.color = if (bad) Ui.BAD else ok
        c.drawCircle(bx, by, 8.5f * u * s, fill)
        line.color = Color.WHITE
        line.strokeWidth = 2 * u * s
        val k = u * s
        path.reset()
        if (bad) {
            path.moveTo(bx - 2.8f * k, by - 2.8f * k); path.lineTo(bx + 2.8f * k, by + 2.8f * k)
            path.moveTo(bx + 2.8f * k, by - 2.8f * k); path.lineTo(bx - 2.8f * k, by + 2.8f * k)
        } else {
            path.moveTo(bx - 3.8f * k, by + .2f * k); path.lineTo(bx - 1.1f * k, by + 2.9f * k); path.lineTo(bx + 3.9f * k, by - 2.6f * k)
        }
        c.drawPath(path, line)
    }

    private fun box(c: Canvas, l: Float, t: Float, r: Float, b: Float, round: Float, paint: Paint) {
        rect.set(l, t, r, b)
        c.drawRoundRect(rect, round, round, paint)
    }

    private fun phone(c: Canvas, x: Float, y: Float, color: Int) {
        line.color = color
        line.strokeWidth = 2 * u
        box(c, x - 6.5f * u, y - 11 * u, x + 6.5f * u, y + 11 * u, 3 * u, line)
        c.drawLine(x - 1.6f * u, y + 7.2f * u, x + 1.6f * u, y + 7.2f * u, line)
    }

    private fun server(c: Canvas, x: Float, y: Float, color: Int) {
        for (i in -1..1) {
            val m = y + i * 7.4f * u
            fill.color = color
            box(c, x - 10.5f * u, m - 2.9f * u, x + 10.5f * u, m + 2.9f * u, 1.8f * u, fill)
            fill.color = pal.card2
            c.drawCircle(x - 6.8f * u, m, 1.15f * u, fill)
            box(c, x + 1.5f * u, m - .7f * u, x + 7.6f * u, m + .7f * u, .7f * u, fill)
        }
    }

    private fun globe(c: Canvas, x: Float, y: Float, color: Int) {
        line.color = color
        line.strokeWidth = 1.8f * u
        c.drawCircle(x, y, 10.5f * u, line)
        rect.set(x - 4.6f * u, y - 10.5f * u, x + 4.6f * u, y + 10.5f * u)
        c.drawOval(rect, line)
        c.drawLine(x - 10.5f * u, y, x + 10.5f * u, y, line)
    }

    /** A plain cloud, not Cloudflare's logo. */
    private fun cloud(c: Canvas, x: Float, y: Float, color: Int) {
        fill.color = color
        c.drawCircle(x - 6.4f * u, y + 1.6f * u, 5.4f * u, fill)
        c.drawCircle(x - .4f * u, y - 2.4f * u, 7.4f * u, fill)
        c.drawCircle(x + 7.2f * u, y + 2.2f * u, 4.8f * u, fill)
        box(c, x - 11.6f * u, y - .6f * u, x + 12 * u, y + 7 * u, 3.8f * u, fill)
    }

    private companion object {
        const val CLOUD = 0xFFFF8A2B.toInt()
        const val DOTS = 3
        const val RUN_MS = 1300L
    }
}
