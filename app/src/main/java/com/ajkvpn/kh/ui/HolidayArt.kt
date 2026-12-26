package com.ajkvpn.kh.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import java.util.Calendar
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/**
 * The pictures of the holiday themes, drawn in code (no image files): sky, a scene standing on the ground line, a garland
 * along the top edge and moving things in between (snow / fireworks / sky lanterns / flowers). DAY and MOON are the Day and
 * Night themes of the website (index.php, "field" and "lake").
 *
 * All sizes are in dp: [u] is the screen density. The scene and the garland never change, so they are drawn once into two
 * bitmaps; a frame only draws those and the moving things. Every position is worked out from the time alone, so there is
 * no state to update and pausing costs nothing.
 */
class HolidayArt(val kind: Kind, private val u: Float) {
    enum class Kind { CHRISTMAS, NEW_YEAR, CHINESE, KHMER, WATER, NIGHT, DAY, MOON }

    companion object {
        /** The scene that belongs to a theme id, or null for an ordinary colour theme. */
        fun kindOf(themeId: String): Kind? = when (themeId) {
            "christmas" -> Kind.CHRISTMAS
            "newyear" -> Kind.NEW_YEAR
            "chinese" -> Kind.CHINESE
            "khmer" -> Kind.KHMER
            "waterfest" -> Kind.WATER
            NightLook.ID -> Kind.NIGHT
            "day" -> Kind.DAY
            "night" -> Kind.MOON
            else -> null
        }

        private const val SCENE_H = 210f        // dp
        private const val TOP_H = 40f
        private const val LIFT = 11f            // the garland hangs a little into the status bar, clear of the title
        private const val TAU = (2 * PI).toFloat()
        private fun c(v: Long) = v.toInt()
        private fun fade(color: Int, a: Float) = (color and 0xFFFFFF) or ((((color ushr 24) * a.coerceIn(0f, 1f)).toInt()) shl 24)

        /** The same "random" number 0..1 for the same input. */
        private fun rnd(i: Int, k: Int): Float {
            var x = i * 374761393 + k * 668265263
            x = (x xor (x ushr 13)) * 1274126177
            return ((x xor (x ushr 16)) and 0xFFFFFF) / 16777216f
        }

        /** January to June: this year; later: the year that is coming. */
        private fun newYear(): Int = Calendar.getInstance().let { it.get(Calendar.YEAR) + if (it.get(Calendar.MONTH) >= 6) 1 else 0 }
    }

    private val f = Paint(Paint.ANTI_ALIAS_FLAG)
    private val s = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val img = Paint(Paint.FILTER_BITMAP_FLAG)
    private val sky = Paint()
    private val r = RectF()
    private val path = Path()

    private var w = 0f                          // dp
    private var h = 0f
    private var scene: Bitmap? = null
    private var top: Bitmap? = null
    private var glow: Bitmap? = null            // one soft white dot, tinted by alpha only
    private val petals = ArrayList<Bitmap>()

    /** Screen size in pixels; the bitmaps are made again only when the width changes. */
    fun size(wPx: Int, hPx: Int) {
        if (wPx <= 0 || hPx <= 0) return
        val nw = wPx / u
        h = hPx / u
        sky.shader = LinearGradient(0f, 0f, 0f, h, skyColors(), null, Shader.TileMode.CLAMP)
        if (nw == w && (scene != null || kind == Kind.NIGHT)) return
        w = nw
        if (kind == Kind.NIGHT) return                       // only stars: nothing to prepare
        scene = bitmap(wPx, SCENE_H) { drawScene(it) }
        top = bitmap(wPx, TOP_H) { drawTop(it) }
        if (petals.isEmpty()) makeSprites()
    }

    private inline fun bitmap(wPx: Int, hDp: Float, draw: (Canvas) -> Unit): Bitmap {
        val b = Bitmap.createBitmap(max(1, wPx), max(1, (hDp * u).toInt()), Bitmap.Config.ARGB_8888)
        b.density = Bitmap.DENSITY_NONE             // the app uses its own screen scale: never resize when drawing
        val cv = Canvas(b)
        cv.scale(u, u)
        draw(cv)
        return b
    }

    private fun skyColors(): IntArray = when (kind) {
        Kind.CHRISTMAS -> intArrayOf(c(0xFF071521), c(0xFF0E2A3A), c(0xFF1D4759))
        Kind.NEW_YEAR -> intArrayOf(c(0xFF070818), c(0xFF12143A), c(0xFF3A2560))
        Kind.CHINESE -> intArrayOf(c(0xFF2A060C), c(0xFF4A0C15), c(0xFF7D1A1C))
        Kind.KHMER -> intArrayOf(c(0xFFFFF3D2), c(0xFFFFEBC2), c(0xFFFFD79A))
        Kind.WATER -> intArrayOf(c(0xFF04101F), c(0xFF08274A), c(0xFF1B5A86))
        Kind.NIGHT -> intArrayOf(c(0xFF050507), c(0xFF050507), c(0xFF050507))
        Kind.DAY -> intArrayOf(c(0xFFA9DCFF), c(0xFFD6EFFF), c(0xFFFFF3D9))
        Kind.MOON -> intArrayOf(c(0xFF0A0720), c(0xFF1B1448), c(0xFF46307C))
    }

    /**
     * One frame, in pixels. [topPx] = height of the status bar, [groundPx] = where the scene stands (top of the footer),
     * [t] = seconds, [backdrop] = false over a wallpaper: only the garland and the moving things are drawn then.
     */
    fun draw(cv: Canvas, topPx: Float, groundPx: Float, t: Float, backdrop: Boolean, moving: Boolean) {
        if (kind == Kind.NIGHT) { night(cv, t, backdrop); return }
        val sc = scene ?: return
        cv.save()
        cv.scale(u, u)
        if (backdrop) {
            cv.drawRect(0f, 0f, w, h, sky)
            behind(cv, groundPx / u, t)
        }
        cv.restore()
        if (backdrop) cv.drawBitmap(sc, 0f, groundPx - sc.height, img)
        cv.save()
        cv.scale(u, u)
        if (backdrop) {                                                         // ground behind the footer's round corners
            f.color = when (kind) { Kind.CHRISTMAS -> c(0xFFE3F0F4); Kind.NEW_YEAR -> c(0xFF33265F); Kind.CHINESE -> c(0xFF8C1A1E); Kind.KHMER -> c(0xFF3F9FB0); Kind.DAY -> c(0xFF5FAE5C); Kind.MOON -> c(0xFF1A1444); else -> c(0xFF0A3558) }
            box(cv, 0f, groundPx / u - 1f, w, groundPx / u + 40f)
        }
        if (moving) when (kind) {
            Kind.CHRISTMAS -> snow(cv, t)
            Kind.NEW_YEAR -> { fireworks(cv, t, groundPx / u); confetti(cv, t) }
            Kind.CHINESE -> { lanterns(cv, t); fall(cv, t, 14) }
            Kind.KHMER -> fall(cv, t, 22)
            Kind.WATER -> { fireworks(cv, t, groundPx / u - 40f, 2); if (backdrop) river(cv, t, groundPx / u - SCENE_H) }
            Kind.NIGHT -> {}
            Kind.DAY -> { birds(cv, t); drift(cv, t); butterflies(cv, t, groundPx / u) }
            Kind.MOON -> { shootingStar(cv, t); fireflies(cv, t, groundPx / u) }
        } else if (backdrop && kind == Kind.WATER) river(cv, 4f, groundPx / u - SCENE_H)
        cv.restore()
        top?.let { cv.drawBitmap(it, 0f, topPx - LIFT * u, img) }
        cv.save()
        cv.scale(u, u)
        cv.translate(0f, topPx / u - LIFT)
        twinkle(cv, t)
        cv.restore()
    }

    /** Small still picture for the theme picker. */
    fun thumb(cv: Canvas, wPx: Int, hPx: Int) {
        size(wPx, hPx)
        if (kind == Kind.NIGHT) {                                               // glass cards and the bottom bar with its button
            draw(cv, 0f, 0f, 3f, true, true)
            fun part(a: Float, b: Float, c: Float, e: Float, d: android.graphics.drawable.Drawable) {
                d.setBounds((wPx * a).toInt(), (hPx * b).toInt(), (wPx * c).toInt(), (hPx * e).toInt()); d.draw(cv)
            }
            for (i in 0..1) part(.08f, .12f + i * .26f, .92f, .33f + i * .26f, GlassCard(-1, 8f * u, u))
            part(-.02f, .7f, 1.02f, 1.2f, GlassCard(-1, 20f * u, u))
            val x = wPx * .83f; val y = hPx * .855f; val q = hPx * .105f
            Orb(NightLook.ORB1[0], NightLook.ORB2[0]).apply { setBounds((x - q).toInt(), (y - q).toInt(), (x + q).toInt(), (y + q).toInt()) }.draw(cv)
            s.color = -1; s.strokeWidth = q * .14f
            r.set(x - q * .4f, y - q * .34f, x + q * .4f, y + q * .46f)
            cv.drawArc(r, -55f, 290f, false, s)
            cv.drawLine(x, y - q * .5f, x, y - q * .02f, s)
            f.color = NightLook.GOLD; r.set(wPx * .08f, hPx * .8f, wPx * .42f, hPx * .845f); cv.drawRoundRect(r, 9f, 9f, f)
            f.color = 0x66FFFFFF; r.set(wPx * .08f, hPx * .885f, wPx * .3f, hPx * .915f); cv.drawRoundRect(r, 9f, 9f, f)
            return
        }
        draw(cv, 0f, hPx.toFloat(), when (kind) { Kind.NEW_YEAR -> 2.1f; Kind.WATER -> 6.4f; else -> 3f }, true, true)
    }

    // ------------------------------------------------------------------ helpers
    private fun oval(cv: Canvas, x: Float, y: Float, rx: Float, ry: Float) { r.set(x - rx, y - ry, x + rx, y + ry); cv.drawOval(r, f) }
    private fun box(cv: Canvas, x: Float, y: Float, x2: Float, y2: Float, rad: Float = 0f) {
        r.set(x, y, x2, y2)
        if (rad > 0f) cv.drawRoundRect(r, rad, rad, f) else cv.drawRect(r, f)
    }
    private inline fun shape(cv: Canvas, color: Int, build: Path.() -> Unit) {
        path.reset(); path.build(); path.close()
        f.color = color
        cv.drawPath(path, f)
    }
    private inline fun stroke(cv: Canvas, color: Int, width: Float, build: Path.() -> Unit) {
        path.reset(); path.build()
        s.color = color; s.strokeWidth = width
        cv.drawPath(path, s)
    }
    /** A smooth land line that repeats every 400 dp, so tablets and landscape get a full ground too. */
    private fun land(cv: Canvas, color: Int, y: Float, amp: Float, shift: Float) = shape(cv, color) {
        moveTo(0f, SCENE_H)
        var x = 0f
        while (x <= w + 8f) { lineTo(x, y + amp * sin((x + shift) / 400f * TAU) + amp * .45f * sin((x + shift) / 200f * TAU + 1f)); x += 8f }
        lineTo(w + 8f, SCENE_H)
    }
    /** Runs [draw] once per 400 dp of width (once, centred, on a phone). */
    private inline fun tiles(cv: Canvas, draw: (Int) -> Unit) {
        val n = max(1, Math.round(w / 400f))
        val from = (w - n * 400f) / 2f
        for (i in 0 until n) { cv.save(); cv.translate(from + i * 400f, 0f); draw(i); cv.restore() }
    }

    // ------------------------------------------------------------------ scenes (once)
    private fun drawScene(cv: Canvas) = when (kind) {
        Kind.CHRISTMAS -> christmas(cv)
        Kind.NEW_YEAR -> city(cv)
        Kind.CHINESE -> pagoda(cv)
        Kind.KHMER -> angkor(cv)
        Kind.WATER -> palace(cv)
        Kind.DAY -> field(cv)
        Kind.MOON -> lake(cv)
        Kind.NIGHT -> {}
    }

    private fun pine(cv: Canvas, x: Float, y: Float, ht: Float, color: Int, snowy: Boolean) {
        val hw = ht * .3f
        f.color = c(0xFF4A2C22); box(cv, x - ht * .035f, y - 4f, x + ht * .035f, y + ht * .07f)
        for ((k, tier) in listOf(1f to .5f, .74f to .4f, .48f to .34f)) {
            val b = y - ht * (1 - k) * .92f
            val ww = hw * (.45f + .55f * k)
            val tp = b - ht * tier
            shape(cv, color) { moveTo(x, tp); lineTo(x + ww, b); quadTo(x, b + ht * .06f, x - ww, b) }
            if (snowy) shape(cv, c(0xFFDCEBF0)) {
                moveTo(x, tp); lineTo(x + ww * .42f, b - ht * tier * .58f)
                quadTo(x + ww * .1f, b - ht * tier * .4f, x - ww * .05f, b - ht * tier * .6f)
                quadTo(x - ww * .2f, b - ht * tier * .44f, x - ww * .42f, b - ht * tier * .58f)
            }
        }
    }

    private fun christmas(cv: Canvas) {
        land(cv, c(0xFF1C4152), 122f, 9f, 60f)
        tiles(cv) { for (i in 0 until 15) pine(cv, i * 27f + rnd(i, 1) * 14f, 124f + rnd(i, 2) * 8f, 24f + rnd(i, 3) * 18f, c(0xFF17414B), false) }
        land(cv, c(0xFF2C5C6D), 160f, 7f, 210f)
        tiles(cv) {
            cv.save(); cv.translate(264f, 128f)                                 // cabin
            f.color = c(0xFF6D5248); box(cv, 43f, -22f, 52f, 0f)
            f.color = c(0xFFDCEBF0); box(cv, 41f, -25f, 54f, -20f, 2f)
            f.shader = RadialGradient(32f, 30f, 46f, c(0x55FFCF70), 0x00FFCF70, Shader.TileMode.CLAMP)
            f.color = -1; cv.drawCircle(32f, 30f, 46f, f); f.shader = null
            f.color = c(0xFF6A3728); box(cv, 4f, 12f, 60f, 46f)
            stroke(cv, 0x33000000, 1.4f) { moveTo(4f, 23f); lineTo(60f, 23f); moveTo(4f, 34f); lineTo(60f, 34f) }
            shape(cv, c(0xFFDCEBF0)) { moveTo(-8f, 15f); lineTo(32f, -21f); lineTo(72f, 15f); quadTo(65f, 19f, 58f, 13f); lineTo(32f, -9f); lineTo(6f, 13f); quadTo(0f, 19f, -8f, 15f) }
            f.color = c(0xFFFFD978); box(cv, 11f, 22f, 23f, 33f, 1f); box(cv, 41f, 22f, 53f, 33f, 1f)
            stroke(cv, c(0xFF5A2D20), 1.3f) { moveTo(17f, 22f); lineTo(17f, 33f); moveTo(11f, 27.5f); lineTo(23f, 27.5f); moveTo(47f, 22f); lineTo(47f, 33f); moveTo(41f, 27.5f); lineTo(53f, 27.5f) }
            f.color = c(0xFFB51E35); box(cv, 27f, 24f, 37f, 46f, 1f)
            s.color = c(0xFF7FD0A4); s.strokeWidth = 1.6f; cv.drawCircle(32f, 31f, 2.6f, s)
            cv.restore()
            for ((i, q) in listOf(Triple(30f, 176f, 84f), Triple(72f, 184f, 58f), Triple(362f, 178f, 92f), Triple(394f, 186f, 58f)).withIndex())
                pine(cv, q.first, q.second, q.third, if (i % 2 == 0) c(0xFF0E4A3C) else c(0xFF15604D), true)
            // the big tree, with lights
            pine(cv, 160f, 184f, 112f, c(0xFF17694F), true)
            for (i in 0 until 15) {
                val k = i / 15f
                val y = 178f - k * 76f
                f.color = LIGHTS[i % 4]
                cv.drawCircle(160f + sin(i * 2.4f) * 25f * (1f - k * .84f), y, 2.3f, f)
            }
            star(cv, 160f, 90f, 8f, c(0xFFFFD36B))
        }
        land(cv, c(0xFFE3F0F4), 188f, 5f, 130f)
    }

    private fun star(cv: Canvas, x: Float, y: Float, rad: Float, color: Int) = shape(cv, color) {
        for (i in 0 until 10) {
            val a = -PI.toFloat() / 2 + i * TAU / 10
            val q = if (i % 2 == 0) rad else rad * .45f
            if (i == 0) moveTo(x + cos(a) * q, y + sin(a) * q) else lineTo(x + cos(a) * q, y + sin(a) * q)
        }
    }

    private fun city(cv: Canvas) {
        tiles(cv) {
            // the year, in lights
            f.typeface = Typeface.DEFAULT_BOLD
            f.textAlign = Paint.Align.CENTER
            f.textSize = 58f
            f.shader = LinearGradient(0f, 8f, 0f, 60f, c(0xFFFFF0C2), c(0xFFF2B33D), Shader.TileMode.CLAMP)
            f.color = -1
            cv.drawText(newYear().toString(), 200f, 58f, f)
            f.shader = null
        }
        for (layer in 0..1) {
            f.color = if (layer == 0) c(0xFF2C2358) else c(0xFF141433)
            val body = f.color
            var x = -6f
            var i = layer * 100
            while (x < w) {
                val bw = 22f + rnd(i, 1) * 20f
                val bh = if (layer == 0) 62f + rnd(i, 2) * 52f else 34f + rnd(i, 2) * 52f
                val y0 = 178f - bh
                f.color = body
                box(cv, x, y0, x + bw, 182f)
                when ((rnd(i, 3) * 4).toInt()) {
                    0 -> { box(cv, x + bw / 2 - 1f, y0 - 14f, x + bw / 2 + 1f, y0); f.color = c(0xFFFF6B8B); cv.drawCircle(x + bw / 2, y0 - 14f, 1.6f, f) }
                    1 -> box(cv, x + bw * .22f, y0 - 7f, x + bw * .78f, y0)
                    2 -> shape(cv, body) { moveTo(x, y0 + 1f); lineTo(x + bw / 2, y0 - 12f); lineTo(x + bw, y0 + 1f) }
                }
                if (layer == 1) {
                    var wy = y0 + 6f
                    var n = 0
                    while (wy < 172f) {
                        var wx = x + 4f
                        while (wx < x + bw - 5f) {
                            if (rnd(i * 31 + n, 5) > .5f) { f.color = if (rnd(n, i) > .3f) c(0xCCFFD983) else c(0xAA8FB8FF); box(cv, wx, wy, wx + 3f, wy + 4f, .6f) }
                            wx += 6.5f; n++
                        }
                        wy += 8f
                    }
                }
                x += bw + if (layer == 0) 1f else 3f + rnd(i, 4) * 6f
                i++
            }
        }
        // river with the lights in it
        f.shader = LinearGradient(0f, 178f, 0f, SCENE_H, c(0xFF1B1A45), c(0xFF33265F), Shader.TileMode.CLAMP)
        f.color = -1; box(cv, 0f, 178f, w, SCENE_H); f.shader = null
        for (i in 0 until (w / 9f).toInt()) {
            f.color = fade(if (i % 3 == 0) c(0xFFFF8FC0) else c(0xFFFFD36B), .2f + rnd(i, 8) * .35f)
            val y = 183f + rnd(i, 7) * 22f
            val x = i * 9f + rnd(i, 6) * 8f
            box(cv, x, y, x + 5f + rnd(i, 9) * 11f, y + 1.3f, .6f)
        }
    }

    /** Curved temple roof: [half] width at the eaves, [ht] high, ends turned up. */
    private fun roof(cv: Canvas, x: Float, y: Float, half: Float, ht: Float) {
        shape(cv, c(0xFF8E1B1F)) {
            moveTo(x - half - 6f, y - 5f)
            quadTo(x - half * .55f, y - 1f, x - half * .42f, y - ht)
            lineTo(x + half * .42f, y - ht)
            quadTo(x + half * .55f, y - 1f, x + half + 6f, y - 5f)
            quadTo(x + half, y + 2f, x + half - 4f, y + 2f)
            lineTo(x - half + 4f, y + 2f)
            quadTo(x - half, y + 2f, x - half - 6f, y - 5f)
        }
        stroke(cv, c(0xFFF3BE55), 1.5f) { moveTo(x - half - 6f, y - 5f); quadTo(x - half, y + 2f, x - half + 4f, y + 2f); lineTo(x + half - 4f, y + 2f); quadTo(x + half, y + 2f, x + half + 6f, y - 5f) }
    }

    private fun pagoda(cv: Canvas) {
        tiles(cv) {
            f.shader = RadialGradient(200f, 84f, 96f, intArrayOf(c(0xFFFFC95E), c(0xFFF39A35), 0x00F39A35), floatArrayOf(0f, .6f, .62f), Shader.TileMode.CLAMP)
            f.color = -1; cv.drawCircle(200f, 84f, 96f, f); f.shader = null
        }
        land(cv, c(0xFF6B1418), 134f, 15f, 20f)
        land(cv, c(0xFF551016), 156f, 10f, 190f)
        tiles(cv) {
            for ((x, k) in listOf(200f to 1f, 62f to .56f, 338f to .56f)) {
                cv.save(); cv.translate(x, 184f); cv.scale(k, k)
                var y = 0f
                for (i in 0 until 5) {
                    val half = 31f - i * 4.4f
                    val wall = 15f - i * .8f
                    f.color = c(0xFF5E1015); box(cv, -half * .74f, y - wall, half * .74f, y + 1f)
                    f.color = c(0xFFFFCB62)
                    for (q in -1..1) box(cv, q * half * .44f - 2.6f, y - wall + 4f, q * half * .44f + 2.6f, y - 2f, 1.4f)
                    y -= wall
                    roof(cv, 0f, y, half, 9f)
                    y -= 8f
                }
                f.color = c(0xFF8E1B1F); box(cv, -1.2f, y - 15f, 1.2f, y); cv.drawCircle(0f, y - 6f, 3f, f); cv.drawCircle(0f, y - 15f, 1.9f, f)
                cv.restore()
            }
        }
        // waves of lucky clouds
        for (row in 0..2) {
            val y = 188f + row * 11f
            var x = if (row % 2 == 0) 0f else 17f
            while (x < w + 34f) {
                for ((q, rad) in floatArrayOf(17f, 12.6f, 8.2f, 3.8f).withIndex()) { f.color = if (q % 2 == 0) c(0xFFF0B64E) else c(0xFF8C1A1E); cv.drawCircle(x, y + 6f, rad, f) }
                x += 34f
            }
        }
        // plum branch from the right edge
        cv.save(); cv.translate(w, 24f)
        stroke(cv, c(0xFF2B0709), 4f) { moveTo(6f, -6f); quadTo(-30f, 10f, -58f, 4f) }
        stroke(cv, c(0xFF2B0709), 2.4f) { moveTo(-30f, 6f); quadTo(-46f, 22f, -70f, 26f); moveTo(-58f, 4f); quadTo(-76f, -2f, -88f, 6f) }
        for ((x, y, q) in listOf(Triple(-24f, 2f, 6.5f), Triple(-46f, 17f, 5.5f), Triple(-60f, 2f, 7f), Triple(-70f, 26f, 5f), Triple(-88f, 6f, 5f), Triple(-36f, -4f, 4.6f))) flower(cv, x, y, q, c(0xFFFFB3BE), c(0xFFFFD36B), 5, .62f)
        cv.restore()
    }

    /** Five or more round petals around a heart. */
    private fun flower(cv: Canvas, x: Float, y: Float, rad: Float, petal: Int, heart: Int, n: Int, size: Float) {
        f.color = petal
        for (i in 0 until n) { val a = i * TAU / n - PI.toFloat() / 2; cv.drawCircle(x + cos(a) * rad * .62f, y + sin(a) * rad * .62f, rad * size, f) }
        f.color = heart
        cv.drawCircle(x, y, rad * .3f, f)
    }

    /** One tower of Angkor Wat: a lotus bud built from ledges. */
    private fun prasat(cv: Canvas, x: Float, base: Float, half: Float, ht: Float) {
        val n = 9
        for (i in 0 until n) {
            val k = i / n.toFloat()
            val hw = half * (1f - k.pow(2.1f)) * (if (i == 0) .92f else 1f)
            val y = base - ht * k
            val step = ht / n
            box(cv, x - hw, y - step * .62f, x + hw, y + .6f, 1f)
            box(cv, x - hw * .88f, y - step - .4f, x + hw * .88f, y - step * .5f)
        }
        path.reset(); path.moveTo(x - 3f, base - ht); path.quadTo(x, base - ht - 4f, x, base - ht - 13f); path.quadTo(x, base - ht - 4f, x + 3f, base - ht); path.close()
        cv.drawPath(path, f)
    }

    private fun temple(cv: Canvas, color: Int, dark: Int) {
        f.color = color
        prasat(cv, 200f, 118f, 17f, 66f)
        prasat(cv, 158f, 124f, 12.5f, 47f); prasat(cv, 242f, 124f, 12.5f, 47f)
        prasat(cv, 112f, 132f, 10.5f, 37f); prasat(cv, 288f, 132f, 10.5f, 37f)
        box(cv, 176f, 114f, 224f, 134f); box(cv, 142f, 122f, 258f, 138f); box(cv, 96f, 131f, 304f, 146f); box(cv, 60f, 139f, 340f, 150f)
        shape(cv, color) { moveTo(182f, 128f); quadTo(200f, 116f, 200f, 104f); quadTo(200f, 116f, 218f, 128f) }
        f.color = dark                                                          // gallery openings and the gate
        var x = 68f
        while (x < 334f) { if (abs(x + 2.5f - 200f) > 16f) box(cv, x, 142f, x + 4f, 150f, 1.6f); x += 9f }
        x = 104f
        while (x < 296f) { if (abs(x + 2f - 200f) > 18f) box(cv, x, 133.5f, x + 3.4f, 138.5f, 1.4f); x += 9f }
        box(cv, 194f, 130f, 206f, 150f, 5f)
    }

    private fun palm(cv: Canvas, x: Float, y: Float, ht: Float, trunk: Int = c(0xFF7A4A22), leaf1: Int = c(0xFF4C8B3F), leaf2: Int = c(0xFF3B7534)) {
        stroke(cv, trunk, 3f) { moveTo(x, y); quadTo(x + 3f, y - ht * .5f, x, y - ht) }
        val leaf = ht * .3f
        for (i in 0 until 13) {
            val a = -PI.toFloat() * (1.17f - i / 12f * 1.34f)
            val ex = x + cos(a) * leaf; val ey = y - ht + sin(a) * leaf
            shape(cv, if (i % 2 == 0) leaf1 else leaf2) {
                moveTo(x, y - ht)
                lineTo(ex + sin(a) * 4.4f, ey - cos(a) * 4.4f); lineTo(ex + cos(a) * 4f, ey + sin(a) * 4f); lineTo(ex - sin(a) * 4.4f, ey + cos(a) * 4.4f)
            }
        }
    }

    private fun lotus(cv: Canvas, x: Float, y: Float, k: Float) {
        cv.save(); cv.translate(x, y); cv.scale(k, k)
        f.color = c(0xFF3F8F5A); oval(cv, 0f, 5f, 19f, 4.4f)
        for ((a, col) in listOf(-62f to 0xFFE9729F, 62f to 0xFFE9729F, -34f to 0xFFF394B7, 34f to 0xFFF394B7, 0f to 0xFFFFBDD3)) {
            cv.save(); cv.rotate(a, 0f, 4f)
            shape(cv, c(col)) { moveTo(0f, 5f); quadTo(-7.5f, -4f, 0f, -16f); quadTo(7.5f, -4f, 0f, 5f) }
            cv.restore()
        }
        cv.restore()
    }

    private fun angkor(cv: Canvas) {
        tiles(cv) {
            f.shader = RadialGradient(200f, 92f, 100f, intArrayOf(c(0xFFFFB648), c(0xFFFFC565), 0x00FFC565), floatArrayOf(0f, .58f, .6f), Shader.TileMode.CLAMP)
            f.color = -1; cv.drawCircle(200f, 92f, 100f, f); f.shader = null
        }
        land(cv, c(0xFFF0C77C), 140f, 4f, 0f)
        tiles(cv) {
            temple(cv, c(0xFFB9702F), c(0xFF7D4318))
            f.color = c(0xFF6FA34E)
            for (i in 0 until 26) { val x = i * 16f; if (abs(x - 200f) > 26f) oval(cv, x, 150f, 11f, 4f + rnd(i, 2) * 4f) }
            palm(cv, 26f, 156f, 92f); palm(cv, 50f, 156f, 66f); palm(cv, 366f, 156f, 80f); palm(cv, 390f, 156f, 104f)
        }
        // pond: water, the temple upside down in it, lotus flowers
        f.shader = LinearGradient(0f, 153f, 0f, SCENE_H, c(0xFF8ED0CF), c(0xFF3F9FB0), Shader.TileMode.CLAMP)
        f.color = -1; box(cv, 0f, 153f, w, SCENE_H); f.shader = null
        tiles(cv) {
            cv.save(); cv.clipRect(0f, 153f, 400f, SCENE_H); cv.translate(0f, 306f); cv.scale(1f, -1f)
            temple(cv, c(0xFF7DAFA2), c(0xFF6A9F98))
            cv.restore()
        }
        for (i in 0 until (w / 12f).toInt()) {
            f.color = fade(-1, .18f + rnd(i, 3) * .3f)
            val x = rnd(i, 4) * w; val y = 157f + rnd(i, 5) * 48f
            box(cv, x, y, x + 10f + rnd(i, 6) * 22f, y + 1.2f, .6f)
        }
        tiles(cv) {
            for ((x, y, k) in listOf(Triple(52f, 184f, 1f), Triple(96f, 196f, .72f), Triple(318f, 190f, 1.05f), Triple(362f, 176f, .66f), Triple(214f, 199f, .6f))) lotus(cv, x, y, k)
        }
    }

    // ------------------------------------------------------------------ garland (once)
    private val seg: Float get() = w / max(3, Math.round(w / 92f))
    private fun ropeY(q: Float) = 3f + 34f * q * (1f - q)

    private fun drawTop(cv: Canvas) {
        val n = Math.round(w / seg)
        val rope = when (kind) { Kind.CHRISTMAS -> c(0xFF3F7A66); Kind.NEW_YEAR -> c(0xFF6A5FA8); Kind.CHINESE -> c(0xFFD9A441); Kind.KHMER -> c(0xFFB9803A); Kind.DAY -> c(0xFF5F9F57); Kind.MOON -> c(0xFF6F5FAE); else -> c(0xFF2F6E9C) }
        stroke(cv, rope, 1.3f) { moveTo(0f, 3f); for (i in 0 until n) quadTo((i + .5f) * seg, 20f, (i + 1) * seg, 3f) }
        for (i in 0 until n * 3) {
            val q = (i % 3 + .5f) / 3f
            val x = (i / 3 + q) * seg; val y = ropeY(q)
            cv.save(); cv.translate(x, y); cv.rotate((.5f - q) * 40f)
            when (kind) {
                Kind.CHRISTMAS -> { f.color = c(0xFF3F7A66); box(cv, -1.8f, -1f, 1.8f, 2.4f, .8f); f.color = LIGHTS[i % 4]; oval(cv, 0f, 6f, 3.4f, 4.8f) }
                Kind.NEW_YEAR -> if (i % 3 == 1) star(cv, 0f, 7f, 6f, c(0xFFFFD36B)) else { f.color = c(0xFFFFE6A6); cv.drawCircle(0f, 4f, 2.6f, f) }
                Kind.CHINESE -> if (i % 3 == 1) lantern(cv, 0f, 7f, .5f) else { f.color = c(0xFFF3BE55); cv.drawCircle(0f, 2.5f, 1.9f, f) }
                Kind.KHMER -> shape(cv, FLAGS[i % 4]) { moveTo(-7f, -.6f); lineTo(7f, -.6f); lineTo(0f, 11f) }
                Kind.DAY -> {                                                   // two leaves, a flower in every bow
                    shape(cv, c(0xFF6DB463)) { moveTo(0f, 0f); quadTo(-9f, -3f, -12f, 5f); quadTo(-4f, 7f, 0f, 0f) }
                    shape(cv, c(0xFF8CCB74)) { moveTo(0f, 0f); quadTo(9f, -3f, 12f, 5f); quadTo(4f, 7f, 0f, 0f) }
                    if (i % 3 == 1) flower(cv, 0f, 7f, 5.6f, PETALS[i / 3 % 3], c(0xFFFFF6CF), 5, .52f)
                }
                Kind.MOON -> if (i % 3 == 1) crescent(cv, 2f, 6f, 5.6f, c(0xFFFFE3A3)) else star(cv, 0f, 5f, 4f, if (i % 2 == 0) c(0xFFFFF0C8) else c(0xFFCBB8FF))
                else -> if (i % 3 == 1) { f.color = c(0xFFFFE6A6); cv.drawCircle(0f, 3f, 2.2f, f) } else paper(cv, PAPER[i % 4])
            }
            cv.restore()
        }
    }

    private fun lantern(cv: Canvas, x: Float, y: Float, k: Float) {
        cv.save(); cv.translate(x, y); cv.scale(k, k)
        f.color = c(0xFFE2352F); oval(cv, 0f, 0f, 11f, 9f)
        s.color = c(0x99FFC95E); s.strokeWidth = 1f
        r.set(-6f, -9f, 6f, 9f); cv.drawOval(r, s); cv.drawLine(0f, -9f, 0f, 9f, s)
        f.color = c(0xFFF3BE55); box(cv, -5.5f, -11f, 5.5f, -8f, 1f); box(cv, -5.5f, 8f, 5.5f, 11f, 1f)
        s.color = c(0xFFF3BE55); s.strokeWidth = 1.2f
        for (q in -1..1) cv.drawLine(q * 2.4f, 11f, q * 2.4f, 18f, s)
        cv.restore()
    }

    // ------------------------------------------------------------------ moving things (every frame)
    private fun makeSprites() {
        glow = bitmap((28 * u).toInt(), 28f) {
            f.shader = RadialGradient(14f, 14f, 14f, intArrayOf(-1, c(0xF2FFFFFF), 0x00FFFFFF), floatArrayOf(0f, .35f, 1f), Shader.TileMode.CLAMP)
            f.color = -1; it.drawCircle(14f, 14f, 14f, f); f.shader = null
        }
        fun sprite(draw: (Canvas) -> Unit) = petals.add(bitmap((24 * u).toInt(), 24f) { it.translate(12f, 12f); draw(it) })
        when (kind) {
            Kind.CHRISTMAS -> sprite { cv ->
                s.color = -1; s.strokeWidth = 1.5f
                for (i in 0 until 6) { cv.rotate(60f); cv.drawLine(0f, 0f, 0f, 10f, s); cv.drawLine(-3f, 8.5f, 0f, 5.5f, s); cv.drawLine(3f, 8.5f, 0f, 5.5f, s) }
            }
            Kind.CHINESE -> {
                sprite { flower(it, 0f, 0f, 8f, c(0xFFFFB3BE), c(0xFFFFD36B), 5, .62f) }
                sprite { cv -> f.color = c(0xFFFF96A6); oval(cv, 0f, 0f, 3.6f, 6f) }
                sprite { lantern(it, 0f, -2f, .8f) }
            }
            Kind.KHMER -> {
                sprite { cv ->                                                  // rumdul, the national flower
                    f.color = c(0xFFE8B93A)
                    for (i in 0 until 3) { cv.save(); cv.rotate(i * 120f); oval(cv, 0f, -5.5f, 4.6f, 5.5f); cv.restore() }
                    f.color = c(0xFFFFE08A); cv.drawCircle(0f, 0f, 4.4f, f); f.color = c(0xFFC98A1C); cv.drawCircle(0f, 0f, 1.7f, f)
                }
                sprite { cv ->                                                  // champey (frangipani)
                    for (i in 0 until 5) { cv.save(); cv.rotate(i * 72f); f.color = c(0xFFFFFFFF); oval(cv, 0f, -5.6f, 3.7f, 5.6f); f.color = c(0xFFFFC93C); oval(cv, 0f, -2.4f, 1.9f, 2.8f); cv.restore() }
                }
                sprite { cv -> f.color = c(0xFFF07CA6); oval(cv, 0f, 0f, 3.8f, 6.5f) }
            }
            Kind.WATER -> { boats.add(boat(0f)); boats.add(boat(1f)) }
            Kind.DAY -> {
                sprite { cv -> f.color = c(0xFFFFB3C7); oval(cv, 0f, 0f, 3.6f, 6.2f) }
                sprite { cv -> f.color = -1; oval(cv, 0f, 0f, 3f, 5.4f) }
                cloud = cloud(-1, c(0xFFE6F4FF))
                balloons.add(balloon(c(0xFFFF7D6B), c(0xFFFFD45E))); balloons.add(balloon(c(0xFF4D9BF0), -1))
            }
            Kind.MOON -> {
                sprite { cv ->                                                  // firefly
                    f.shader = RadialGradient(0f, 0f, 11f, intArrayOf(c(0xFFFFFBD0), c(0xFFFFE98A), c(0x66D9F07A), 0x00D9F07A), floatArrayOf(0f, .16f, .3f, 1f), Shader.TileMode.CLAMP)
                    f.color = -1; cv.drawCircle(0f, 0f, 11f, f); f.shader = null
                }
                cloud = cloud(c(0xFF8A78D8), c(0xFF5A479C))
            }
            Kind.NEW_YEAR, Kind.NIGHT -> {}
        }
    }

    private fun sprite(cv: Canvas, b: Bitmap, x: Float, y: Float, size: Float, rot: Float, alpha: Float) {
        cv.save(); cv.translate(x, y); if (rot != 0f) cv.rotate(rot)
        img.alpha = (alpha.coerceIn(0f, 1f) * 255).toInt()
        r.set(-size / 2, -size / 2, size / 2, size / 2)
        cv.drawBitmap(b, null, r, img)
        img.alpha = 255
        cv.restore()
    }

    private fun wrap(v: Float, m: Float) = v - floor(v / m) * m

    /** Stars / moon behind the scene. */
    private fun behind(cv: Canvas, ground: Float, t: Float) {
        if (kind == Kind.KHMER || kind == Kind.CHINESE) return
        if (kind == Kind.DAY) { sun(cv, ground, t); clouds(cv, t, ground, .95f); air(cv, t, ground); return }
        if (kind == Kind.MOON) { moonSky(cv, ground, t); clouds(cv, t, ground, .22f); return }
        for (i in 0 until 34) {
            f.color = fade(-1, .22f + .5f * abs(sin(t * (.4f + rnd(i, 3)) + i)))
            cv.drawCircle(rnd(i, 1) * w, rnd(i, 2) * max(80f, ground - 120f), .6f + rnd(i, 4) * .8f, f)
        }
        if (kind == Kind.WATER) {                                               // the festival is always at full moon
            val my = max(52f, ground - 262f)
            glow?.let { sprite(cv, it, w * .76f, my, 170f, 0f, .3f) }
            f.color = c(0xFFFFF3CF); cv.drawCircle(w * .76f, my, 27f, f)
            f.color = c(0x22B99B5A); cv.drawCircle(w * .76f - 8f, my - 6f, 6f, f); cv.drawCircle(w * .76f + 9f, my + 6f, 8f, f); cv.drawCircle(w * .76f - 4f, my + 12f, 4f, f)
        }
        if (kind == Kind.CHRISTMAS) {
            f.color = c(0xFFFBEFC6); cv.drawCircle(w - 62f, ground - 236f, 21f, f)
            glow?.let { sprite(cv, it, w - 62f, ground - 236f, 130f, 0f, .2f) }
        }
    }

    private fun snow(cv: Canvas, t: Float) {
        val g = glow ?: return
        val n = min(70, (w * h / 5600f).toInt())
        for (i in 0 until n) {
            val z = rnd(i, 1)
            val y = wrap(rnd(i, 2) * (h + 30f) + t * (20f + z * 40f), h + 30f) - 15f
            val x = wrap(rnd(i, 3) * (w + 30f) + sin(t * (.35f + rnd(i, 4) * .6f) + i) * (7f + z * 9f) + t * 3f, w + 30f) - 15f
            if (z > .74f) sprite(cv, petals[0], x, y, 9f + z * 6f, t * 24f + i * 40f, .9f)
            else sprite(cv, g, x, y, 3.5f + z * 6f, 0f, .55f + z * .4f)
        }
    }

    private fun fall(cv: Canvas, t: Float, n: Int) {
        val kinds = if (kind == Kind.CHINESE) 2 else petals.size
        for (i in 0 until n) {
            val z = rnd(i, 1)
            val y = wrap(rnd(i, 2) * (h + 40f) + t * (16f + z * 22f), h + 40f) - 20f
            val x = rnd(i, 3) * w + sin(t * (.5f + rnd(i, 4) * .5f) + i * 2f) * (14f + z * 14f)
            sprite(cv, petals[i % kinds], x, y, 13f + z * 9f, sin(t * .7f + i) * 70f + i * 50f, .8f + z * .2f)
        }
    }

    /** Sky lanterns drifting up, with a warm flicker. */
    private fun lanterns(cv: Canvas, t: Float) {
        for (i in 0 until 7) {
            val z = .45f + rnd(i, 1) * .55f
            val y = h + 30f - wrap(rnd(i, 2) * (h + 70f) + t * (9f + z * 12f), h + 70f)
            val x = (i + .5f) / 7f * w + sin(t * .4f + i * 2.1f) * 12f
            f.color = fade(c(0xFFFFB04A), .13f + .05f * sin(t * 3f + i * 1.7f))
            cv.drawCircle(x, y, 20f * z, f)
            sprite(cv, petals[2], x, y, 34f * z, sin(t * .8f + i) * 5f, .95f)
        }
    }

    private fun fireworks(cv: Canvas, t: Float, ground: Float, slots: Int = 4) {
        for (slot in 0 until slots) {
            val period = 3.4f + slot * .37f
            val q = t / period + slot * .27f
            val shot = floor(q).toInt() * 7 + slot
            val k = q - floor(q)
            val x = w * (.12f + .76f * rnd(shot, 1))
            // every other one in the open sky right above the city, the rest anywhere (seen between the cards)
            val y = if (slot % 2 == 0) ground - 175f - 95f * rnd(shot, 2) else h * (.12f + .5f * rnd(shot, 2))
            val col = BURST[(rnd(shot, 3) * BURST.size).toInt()]
            if (k < .28f) {                                                     // rocket
                val e = k / .28f
                val ry = h * .82f + (y - h * .82f) * (1f - (1f - e) * (1f - e))
                s.color = fade(c(0xFFFFE6A6), .75f * (1f - e * .5f)); s.strokeWidth = 1.6f
                cv.drawLine(x, ry, x, ry + 16f * (1f - e) + 3f, s)
                continue
            }
            val e = (k - .28f) / .72f
            val rad = (38f + 34f * rnd(shot, 4)) * (1f - (1f - e).pow(3))
            val a = (1f - e).pow(.9f)
            val fallY = 22f * e * e
            f.color = fade(col, .3f * (1f - e).pow(4)); cv.drawCircle(x, y, rad * .8f + 8f, f)
            s.strokeWidth = 2.2f
            for (ring in 0..1) {
                val rr = if (ring == 0) rad else rad * .58f
                val n = if (ring == 0) 20 else 12
                for (i in 0 until n) {
                    val an = i * TAU / n + ring * .2f
                    val cx = cos(an); val cy = sin(an)
                    s.color = fade(if (ring == 0) col else c(0xFFFFF0C2), a)
                    cv.drawLine(x + cx * rr * (.72f + e * .14f), y + cy * rr * (.72f + e * .14f) + fallY * .8f, x + cx * rr, y + cy * rr + fallY, s)
                }
            }
        }
    }

    private fun confetti(cv: Canvas, t: Float) {
        for (i in 0 until 16) {
            val z = rnd(i, 1)
            val y = wrap(rnd(i, 2) * (h + 20f) + t * (22f + z * 26f), h + 20f) - 10f
            val x = rnd(i, 3) * w + sin(t + i) * 12f
            cv.save(); cv.translate(x, y); cv.rotate(t * 60f + i * 40f); cv.scale(1f, cos(t * 2.4f + i))
            f.color = fade(BURST[i % BURST.size], .75f)
            box(cv, -2f, -3.5f, 2f, 3.5f, 1f)
            cv.restore()
        }
    }

    /** The bulbs of the garland glow one after the other. */
    private fun twinkle(cv: Canvas, t: Float) {
        if (kind != Kind.CHRISTMAS && kind != Kind.NEW_YEAR && kind != Kind.WATER && kind != Kind.MOON) return
        val n = Math.round(w / seg) * 3
        for (i in 0 until n) {
            val q = (i % 3 + .5f) / 3f
            val a = .5f + .5f * sin(t * 2f + i * 1.9f)
            f.color = fade(when { kind == Kind.CHRISTMAS -> LIGHTS[i % 4]; kind == Kind.WATER && i % 3 != 1 -> PAPER[i % 4]; else -> c(0xFFFFD36B) }, (if (kind == Kind.MOON) .2f else .34f) * a)
            cv.drawCircle((i / 3 + q) * seg, ropeY(q) + 6f, 9f, f)
        }
    }

    // ------------------------------------------------------------------ Water Festival: the Royal Palace, racing boats, floating lights
    private val boats = ArrayList<Bitmap>()

    /** Round paper lantern of the garland. */
    private fun paper(cv: Canvas, color: Int) {
        f.color = color; oval(cv, 0f, 6.5f, 5f, 5.6f)
        f.color = c(0x66FFFFFF); oval(cv, -1.4f, 5f, 1.4f, 2.6f)
        f.color = c(0xFFFFD98A); box(cv, -2.2f, .2f, 2.2f, 1.6f, .6f); box(cv, -2.2f, 11.4f, 2.2f, 12.8f, .6f)
    }

    /** One roof of the palace: steep, two layers, with turned-up golden ends. */
    private fun gable(cv: Canvas, x: Float, y: Float, half: Float, ht: Float) {
        shape(cv, c(0xFFC9791F)) { moveTo(x - half - 5f, y); quadTo(x - half * .42f, y - ht * .28f, x, y - ht); quadTo(x + half * .42f, y - ht * .28f, x + half + 5f, y) }
        shape(cv, c(0xFFE9A93A)) { moveTo(x - half * .66f, y - 1f); quadTo(x - half * .28f, y - ht * .3f, x, y - ht * .84f); quadTo(x + half * .28f, y - ht * .3f, x + half * .66f, y - 1f) }
        shape(cv, c(0xFF1F6B57)) { moveTo(x - half * .4f, y - 1f); quadTo(x - half * .16f, y - ht * .26f, x, y - ht * .6f); quadTo(x + half * .16f, y - ht * .26f, x + half * .4f, y - 1f) }
        stroke(cv, c(0xFFFFDE8C), 1.2f) {
            moveTo(x - half - 8f, y - 6f); quadTo(x - half - 5f, y, x - half - 1f, y - 1f); quadTo(x - half * .4f, y - ht * .3f, x, y - ht)
            quadTo(x + half * .4f, y - ht * .3f, x + half + 1f, y - 1f); quadTo(x + half + 5f, y, x + half + 8f, y - 6f)
            moveTo(x, y - ht); quadTo(x + 1f, y - ht - 4f, x - 2f, y - ht - 7f)
        }
    }

    /** Golden spire: rings that get smaller, then a needle. */
    private fun spire(cv: Canvas, x: Float, y: Float, half: Float, ht: Float) {
        f.color = c(0xFFE9A93A)
        for (i in 0 until 5) { val k = 1f - i * .19f; box(cv, x - half * k, y - ht * (.09f * (i + 1)), x + half * k, y - ht * .09f * i, 1f) }
        shape(cv, c(0xFFFFD36B)) { moveTo(x - half * .24f, y - ht * .44f); quadTo(x - .8f, y - ht * .6f, x, y - ht); quadTo(x + .8f, y - ht * .6f, x + half * .24f, y - ht * .44f) }
    }

    private fun hall(cv: Canvas, x: Float, base: Float, half: Float, ht: Float, doors: Int) {
        f.color = c(0xFFF7DFA8); box(cv, x - half, base - ht, x + half, base)
        f.color = c(0xFFD9A85A); box(cv, x - half - 3f, base - 3f, x + half + 3f, base + 1f); box(cv, x - half - 2f, base - ht, x + half + 2f, base - ht + 2f)
        val step = half * 2f / doors
        for (i in 0 until doors) { f.color = c(0xFFFF9E3D); box(cv, x - half + step * (i + .24f), base - ht * .68f, x - half + step * (i + .76f), base - 3f, 2f); f.color = c(0xFFFFE9A8); box(cv, x - half + step * (i + .38f), base - ht * .5f, x - half + step * (i + .62f), base - 3f, 1f) }
    }

    private fun royal(cv: Canvas) {
        // side halls, then the throne hall with the great spire, then the Moonlight Pavilion in front
        for (d in intArrayOf(-1, 1)) {
            val x = 200f + d * 118f
            hall(cv, x, 142f, 36f, 17f, 6)
            gable(cv, x, 126f, 38f, 22f); gable(cv, x, 116f, 22f, 17f)
        }
        hall(cv, 200f, 142f, 62f, 24f, 9)
        gable(cv, 200f, 119f, 66f, 28f); gable(cv, 200f, 106f, 46f, 25f); gable(cv, 200f, 92f, 28f, 21f)
        spire(cv, 200f, 76f, 9f, 60f)
        for (d in intArrayOf(-1, 1)) spire(cv, 200f + d * 118f, 101f, 4.5f, 26f)
        // the long wall
        f.color = c(0xFFF2C871); box(cv, -10f, 140f, 410f, 150f)
        f.color = c(0xFFB9702F); box(cv, -10f, 139f, 410f, 141f)
        var x = -6f
        while (x < 410f) { f.color = c(0xFFFFE9A8); box(cv, x, 143f, x + 5f, 150f, 2f); x += 13f }
    }

    private fun palace(cv: Canvas) {
        land(cv, c(0xFF0E3355), 122f, 7f, 80f)
        tiles(cv) {
            f.shader = RadialGradient(200f, 128f, 124f, c(0x66FFB648), 0x00FFB648, Shader.TileMode.CLAMP)
            f.color = -1; cv.drawCircle(200f, 128f, 124f, f); f.shader = null
            royal(cv)
            for (q in intArrayOf(12, 40, 360, 388)) palmNight(cv, q.toFloat(), 150f, 52f + (q % 3) * 12f)
        }
        // quay with lamps
        f.color = c(0xFF1A3E5C); box(cv, 0f, 149f, w, 155f)
        f.shader = LinearGradient(0f, 155f, 0f, SCENE_H, c(0xFF10507C), c(0xFF0A3558), Shader.TileMode.CLAMP)
        f.color = -1; box(cv, 0f, 155f, w, SCENE_H); f.shader = null
        // the palace lights in the water
        tiles(cv) {
            for (i in 0 until 46) {
                val near = 1f - abs(i - 23f) / 23f
                f.color = fade(c(0xFFFFC45A), .12f + near * .4f * rnd(i, 3))
                val y = 158f + rnd(i, 5) * 44f; val x = i * 8.7f + rnd(i, 4) * 8f
                box(cv, x, y, x + 6f + rnd(i, 6) * 16f, y + 1.4f, .7f)
            }
        }
        for (i in 0 until (w / 22f).toInt() + 1) {
            val x = i * 22f + 4f
            s.color = c(0xFF0B2239); s.strokeWidth = 1f; cv.drawLine(x, 154f, x, 145f, s)
            f.color = c(0x55FFD983); cv.drawCircle(x, 144f, 4f, f); f.color = c(0xFFFFF0C2); cv.drawCircle(x, 144f, 1.5f, f)
        }
    }

    private fun palmNight(cv: Canvas, x: Float, y: Float, ht: Float) {
        stroke(cv, c(0xFF0B2A3C), 2.6f) { moveTo(x, y); quadTo(x + 3f, y - ht * .5f, x, y - ht) }
        val leaf = ht * .34f
        for (i in 0 until 11) {
            val a = -PI.toFloat() * (1.15f - i / 10f * 1.3f)
            val ex = x + cos(a) * leaf; val ey = y - ht + sin(a) * leaf
            shape(cv, if (i % 2 == 0) c(0xFF14505A) else c(0xFF0F3F4C)) { moveTo(x, y - ht); lineTo(ex + sin(a) * 4f, ey - cos(a) * 4f); lineTo(ex + cos(a) * 4f, ey + sin(a) * 4f); lineTo(ex - sin(a) * 4f, ey + cos(a) * 4f) }
        }
    }

    /** A long racing boat with its crew; [back] 0 = paddles forward, 1 = paddles back. Heads to the right. */
    private fun boat(back: Float): Bitmap = bitmap((170 * u).toInt(), 34f) { cv ->
        for (i in 0 until 13) {
            val x = 24f + i * 9.2f
            val lean = if (back == 0f) 3.4f else -1.6f
            val shirt = if (i % 2 == 0) c(0xFFE23B3B) else c(0xFFFFFFFF)
            stroke(cv, c(0xFFE9C07A), 1.3f) { moveTo(x + lean * .6f, 15f); lineTo(x + lean * 2f + 1f, 29f) }
            stroke(cv, shirt, 4f) { moveTo(x, 21f); lineTo(x + lean, 14f) }
            f.color = c(0xFFB9794A); cv.drawCircle(x + lean * 1.3f, 9.6f, 2.5f, f)
            f.color = c(0xFFFFD36B); box(cv, x + lean * 1.3f - 2.5f, 7f, x + lean * 1.3f + 2.5f, 8.6f, .6f)
        }
        shape(cv, c(0xFF8E1F1F)) { moveTo(3f, 9f); quadTo(12f, 21f, 30f, 21f); lineTo(142f, 21f); quadTo(158f, 20f, 167f, 6f); quadTo(163f, 28f, 140f, 28.5f); lineTo(28f, 28.5f); quadTo(8f, 27f, 3f, 9f) }
        stroke(cv, c(0xFFFFCB62), 1.4f) { moveTo(5f, 13f); quadTo(14f, 23f, 30f, 23.4f); lineTo(141f, 23.4f); quadTo(157f, 22f, 165f, 11f) }
        f.color = -1; cv.drawCircle(157f, 20f, 1.9f, f); f.color = c(0xFF1A1A1A); cv.drawCircle(157.5f, 20f, 1f, f)      // the eye every boat has
        f.color = c(0xFFFFCB62); for (i in 0 until 9) cv.drawCircle(36f + i * 12f, 26f, .9f, f)
    }

    /** The river: small lights drift to the left, two crews race to the right. [top] = top edge of the scene. */
    private fun river(cv: Canvas, t: Float, top: Float) {
        for (i in 0 until max(7, (w / 52f).toInt())) {                         // lotus floats with a candle
            val z = rnd(i, 11)
            val x = w + 20f - wrap(rnd(i, 12) * (w + 40f) + t * (5f + z * 5f), w + 40f)
            val y = top + 163f + z * 36f + sin(t * 1.3f + i) * 1.1f
            val k = .55f + z * .5f
            f.color = fade(c(0xFFFFB648), .2f + .07f * sin(t * 6f + i * 2f)); cv.drawCircle(x, y - 5f * k, 11f * k, f)
            f.color = fade(c(0xFFFFC45A), .35f); box(cv, x - 5f * k, y + 5f * k, x + 5f * k, y + 6.4f * k, .6f)
            for (q in -2..2) { cv.save(); cv.translate(x, y + 3f * k); cv.rotate(q * 34f); f.color = if (q % 2 == 0) c(0xFFF394B7) else c(0xFFE9729F); oval(cv, 0f, -5f * k, 2.4f * k, 5.4f * k); cv.restore() }
            f.color = c(0xFFFFF0C2); oval(cv, x, y - 8.5f * k, 1.3f * k, (2.6f + .5f * sin(t * 9f + i)) * k)
        }
        if (boats.size < 2) return
        for (i in 0..1) {
            val speed = if (i == 0) 26f else 30f
            val span = w + 260f
            val x = wrap(t * speed + i * span * .46f + w * .25f, span) - 200f + sin(t * 2.6f + i) * 3f
            val y = top + (if (i == 0) 146f else 171f) + sin(t * 2.2f + i * 2f) * .9f
            val b = boats[if (sin(t * 5.2f + i * 1.3f) > 0f) 1 else 0]
            f.color = 0x44FFFFFF; oval(cv, x + 82f, y + 28.5f, 74f, 1.6f)
            f.color = 0x66FFFFFF; oval(cv, x + 158f, y + 27.5f, 9f, 1.5f)
            r.set(x, y, x + 170f, y + 34f)
            cv.drawBitmap(b, null, r, img)
        }
    }

    // ------------------------------------------------------------------ AnajakVPN: black sky, stars that drift up
    /** 0 = off, 1 = connecting, 2 = on: speed of the stars. */
    var mood = 0
    private var travel = 0f
    private var lastT = 0f

    private fun night(cv: Canvas, t: Float, backdrop: Boolean) {
        val dt = (t - lastT).coerceIn(0f, .1f)
        lastT = t
        travel += dt * when (mood) { 1 -> 6f; 2 -> 1.6f; else -> 1f }
        if (backdrop) cv.drawColor(c(0xFF050507))
        cv.save(); cv.scale(u, u)
        for (i in 0 until 60) {
            val y = h - wrap(rnd(i, 2) * h + travel * (2f + rnd(i, 5) * 9f), h)
            f.color = fade(-1, .25f + .45f * abs(sin(t * 1.2f + rnd(i, 3) * 6.28f)))
            cv.drawCircle(rnd(i, 1) * w, y, .4f + rnd(i, 4) * 1.4f, f)
        }
        cv.restore()
    }

    // ------------------------------------------------------------------ Day: hills, sugar palms and a house on stilts by a flower field
    private var cloud: Bitmap? = null
    private val balloons = ArrayList<Bitmap>()

    private fun house(cv: Canvas, x: Float, y: Float, k: Float, wall: Int, top: Int, leg: Int, window: Int) {
        cv.save(); cv.translate(x, y); cv.scale(k, k)
        stroke(cv, leg, 2.4f) { for (q in LEGS) { moveTo(q, 0f); lineTo(q, -16f) } }
        stroke(cv, leg, 1.8f) { moveTo(22f, 0f); lineTo(15f, -16f); moveTo(25f, -4f); lineTo(18f, -4f); moveTo(22.5f, -10f); lineTo(16.5f, -10f) }
        f.color = wall; box(cv, -20f, -34f, 20f, -15f)
        shape(cv, top) { moveTo(-27f, -32f); lineTo(-15f, -50f); lineTo(15f, -50f); lineTo(27f, -32f) }
        f.color = window; box(cv, -13f, -30f, -5f, -22f, 1f); box(cv, 5f, -30f, 13f, -22f, 1f)
        f.color = leg; box(cv, -21f, -16.5f, 21f, -14.5f)
        cv.restore()
    }

    private fun field(cv: Canvas) {
        land(cv, c(0xFFB9E0E4), 92f, 13f, 60f)
        land(cv, c(0xFFA3D8BD), 112f, 11f, 240f)
        land(cv, c(0xFF8CCD95), 132f, 8f, 20f)
        tiles(cv) {
            f.color = c(0xFF74BD7C)
            for (i in 0 until 20) oval(cv, i * 21f + rnd(i, 1) * 8f, 137f + 4f * sin(i.toFloat()), 9f + rnd(i, 2) * 7f, 6f + rnd(i, 3) * 5f)
            palm(cv, 40f, 150f, 74f); palm(cv, 64f, 152f, 54f); palm(cv, 318f, 150f, 66f); palm(cv, 362f, 152f, 88f); palm(cv, 384f, 152f, 60f)
            house(cv, 118f, 154f, 1f, c(0xFFD79A5B), c(0xFFB4532F), c(0xFF7A4A22), c(0xFFFFF3CF))
        }
        f.shader = LinearGradient(0f, 150f, 0f, SCENE_H, c(0xFFA6D977), c(0xFF5FAE5C), Shader.TileMode.CLAMP)
        f.color = -1; box(cv, 0f, 150f, w, SCENE_H); f.shader = null
        for (row in 0..3) stroke(cv, c(0x667CC062), 1.4f + row * .5f) {
            var x = 0f
            while (x <= w + 16f) { val y = 158f + row * row * 3.4f + row * 6f + 1.6f * sin(x / 60f + row); if (x == 0f) moveTo(x, y) else lineTo(x, y); x += 16f }
        }
        for (i in 0 until (w / 11f).toInt() + 1) {
            val x = i * 11f + rnd(i, 1) * 9f; val y = 186f + rnd(i, 2) * 20f; val ht = 6f + rnd(i, 3) * 6f
            stroke(cv, c(0xFF4B9A4E), 1.5f) { moveTo(x, y); quadTo(x - 1f, y - ht * .6f, x - 3f, y - ht); moveTo(x, y); quadTo(x + 1f, y - ht * .6f, x + 3.5f, y - ht * .9f) }
            if (i % 3 == 0) flower(cv, x, y - ht - 1f, 3.7f, BLOOMS[(rnd(i, 4) * 4).toInt()], c(0xFFF59A1B), 5, .49f)
        }
    }

    private fun cloud(a: Int, b: Int): Bitmap = bitmap((150 * u).toInt(), 64f) { cv ->
        f.shader = LinearGradient(0f, 6f, 0f, 58f, a, b, Shader.TileMode.CLAMP); f.color = -1
        cv.drawCircle(38f, 40f, 18f, f); cv.drawCircle(62f, 27f, 22f, f); cv.drawCircle(92f, 30f, 20f, f); cv.drawCircle(114f, 42f, 15f, f)
        box(cv, 26f, 38f, 124f, 58f, 10f); f.shader = null
    }

    private fun balloon(a: Int, b: Int): Bitmap = bitmap((60 * u).toInt(), 88f) { cv ->
        stroke(cv, c(0xFF8A6A45), 1.2f) { moveTo(22f, 52f); lineTo(25f, 72f); moveTo(38f, 52f); lineTo(35f, 72f) }
        f.color = c(0xFFA8713A); box(cv, 23f, 71f, 37f, 81f, 3f)
        shape(cv, a) { moveTo(30f, 3f); cubicTo(52f, 3f, 57f, 24f, 50f, 38f); cubicTo(46f, 46f, 40f, 51f, 37f, 56f); lineTo(23f, 56f); cubicTo(20f, 51f, 14f, 46f, 10f, 38f); cubicTo(3f, 24f, 8f, 3f, 30f, 3f) }
        shape(cv, b) { moveTo(30f, 3f); cubicTo(39f, 6f, 42f, 38f, 35f, 56f); lineTo(25f, 56f); cubicTo(18f, 38f, 21f, 6f, 30f, 3f) }
        shape(cv, 0x55FFFFFF) { moveTo(13f, 14f); quadTo(9f, 24f, 14f, 34f); quadTo(12f, 22f, 17f, 12f) }
    }

    /** Where the sun and the moon stand. */
    private fun lightY(ground: Float) = max(58f, ground - 268f)

    private fun sun(cv: Canvas, ground: Float, t: Float) {
        val x = w * .77f; val y = lightY(ground)
        f.color = c(0x33FFD45E); cv.drawCircle(x, y, 56f + 2f * sin(t * 1.4f), f)
        f.color = c(0x40FFD45E); cv.drawCircle(x, y, 45f, f)
        s.color = c(0xFFFFB020); s.strokeWidth = 4f
        for (i in 0 until 16) {
            val a = i * TAU / 16 + t * .13f
            val far = if (i % 2 == 0) 50f else 45f
            cv.drawLine(x + cos(a) * 37f, y + sin(a) * 37f, x + cos(a) * far, y + sin(a) * far, s)
        }
        f.color = c(0xFFFFC233); cv.drawCircle(x, y, 30f, f)
        f.color = c(0xFFFFD45E); cv.drawCircle(x, y, 24f, f)
    }

    private fun picture(cv: Canvas, b: Bitmap, x: Float, y: Float, bw: Float, bh: Float, alpha: Float) {
        img.alpha = (alpha * 255).toInt()
        r.set(x, y, x + bw, y + bh)
        cv.drawBitmap(b, null, r, img)
        img.alpha = 255
    }

    private fun clouds(cv: Canvas, t: Float, ground: Float, alpha: Float) {
        val b = cloud ?: return
        val n = if (w > 700f) 8 else 5
        for (i in 0 until n) {
            val z = .5f + rnd(i, 1) * .6f
            val cw = 150f * z
            val x = wrap((i + rnd(i, 2) * .5f) / n * (w + cw) + t * (4f + z * 7f), w + cw) - cw
            picture(cv, b, x, ground * (.1f + .5f * wrap(i * .382f + .1f, 1f)), cw, 64f * z, alpha)
        }
    }

    /** Hot-air balloons. */
    private fun air(cv: Canvas, t: Float, ground: Float) {
        for (i in 0..1) {
            val z = .62f + .3f * rnd(i, 7)
            val x = w * (if (i == 0) .3f else .56f) + sin(t * .13f + i * 2f) * w * .06f
            val y = ground * (if (i == 0) .26f else .5f) + sin(t * .4f + i * 1.7f) * 12f
            picture(cv, balloons[i], x - 30f * z, y, 60f * z, 88f * z, .96f)
        }
    }

    private fun birds(cv: Canvas, t: Float) {
        val x0 = wrap(t * 24f + 120f, w + 260f) - 80f
        val y0 = h * .2f + sin(t * .5f) * 14f
        stroke(cv, c(0xBF4A6D92), 1.7f) {
            for (i in 0 until 5) {
                val x = x0 - abs(i - 2) * 17f - if (i > 2) 6f else 0f
                val y = y0 + (i - 2) * 13f
                val q = sin(t * 7f + i * .9f) * 4f
                moveTo(x - 7f, y - q); quadTo(x - 3f, y - 3f, x, y); quadTo(x + 3f, y - 3f, x + 7f, y - q)
            }
        }
    }

    /** Loose petals in the wind. */
    private fun drift(cv: Canvas, t: Float) {
        val n = min(18, Math.round(w / 42f))
        for (i in 0 until n) {
            val z = rnd(i, 1)
            val y = wrap(rnd(i, 2) * (h + 40f) + t * (13f + z * 16f), h + 40f) - 20f
            val x = wrap(rnd(i, 3) * w + t * 7f + sin(t * .6f + i * 2f) * 18f, w + 30f) - 15f
            sprite(cv, petals[i % 2], x, y, 15f + z * 9f, sin(t * .8f + i) * 74f + i * 57f, .88f)
        }
    }

    private fun butterflies(cv: Canvas, t: Float, ground: Float) {
        for (i in 0 until 4) {
            val x = wrap(rnd(i, 1) * w + t * (9f + i * 2f) + sin(t * .9f + i) * 26f, w + 30f) - 15f
            val y = ground - 45f - 60f * rnd(i, 2) + sin(t * 1.3f + i * 2f) * 18f
            val q = .25f + .75f * abs(sin(t * 8f + i))
            cv.save(); cv.translate(x, y); cv.rotate(20f * sin(t + i))
            f.color = WINGS[i]
            for (d in -1..1 step 2) { oval(cv, d * 4.2f * q, -2.6f, 4.2f * q, 4f); oval(cv, d * 3f * q, 3f, 3f * q, 2.9f) }
            f.color = c(0xFF43332A); box(cv, -.7f, -4f, .7f, 4f, .7f)
            cv.restore()
        }
    }

    // ------------------------------------------------------------------ Night: a lake between dark hills, houses with their lights on
    /** Moon crescent, open to the upper right. */
    private fun crescent(cv: Canvas, x: Float, y: Float, rad: Float, color: Int) {
        cv.save(); cv.translate(x, y); cv.rotate(-28f); cv.scale(rad, rad)
        // outer circle through the two horns, back along a smaller circle
        path.reset()
        r.set(-1f, -1f, 1f, 1f); path.arcTo(r, 50f, 260f, true)
        r.set(-.1232f, -.766f, 1.4088f, .766f); path.arcTo(r, 270f, -180f)
        path.close()
        f.color = color; cv.drawPath(path, f)
        cv.restore()
    }

    private fun lake(cv: Canvas) {
        land(cv, c(0xFF3B2C78), 84f, 15f, 130f)
        land(cv, c(0xFF2B2162), 108f, 12f, 300f)
        land(cv, c(0xFF211A50), 130f, 8f, 40f)
        f.shader = LinearGradient(0f, 146f, 0f, SCENE_H, c(0xFF4A3A90), c(0xFF1A1444), Shader.TileMode.CLAMP)
        f.color = -1; box(cv, 0f, 146f, w, SCENE_H); f.shader = null
        for (i in 0 until (w / 10f).toInt()) {
            f.color = fade(if (i % 4 == 0) c(0xFFFFE3A3) else c(0xFFCBB8FF), .1f + rnd(i, 3) * .22f)
            val x = rnd(i, 4) * w; val y = 151f + rnd(i, 5) * 54f
            box(cv, x, y, x + 8f + rnd(i, 6) * 24f, y + 1.2f, .6f)
        }
        val dark = c(0xFF0F0A2B); val leaf = c(0xFF18123F); val leaf2 = c(0xFF130E36)
        tiles(cv) {
            f.color = c(0xFF150F3A); oval(cv, 70f, 150f, 120f, 9f); oval(cv, 372f, 150f, 86f, 8f)
            palm(cv, 16f, 150f, 84f, dark, leaf, leaf2); palm(cv, 40f, 150f, 58f, dark, leaf, leaf2)
            palm(cv, 352f, 150f, 70f, dark, leaf, leaf2); palm(cv, 388f, 150f, 96f, dark, leaf, leaf2)
            for ((x, k) in listOf(92f to 1f, 146f to .78f, 318f to .8f)) {
                light(cv, x, 150f - 26f * k, 36f * k, c(0x55FFCF70))
                house(cv, x, 151f, k, c(0xFF1C1545), dark, dark, c(0xFFFFD36B))
                f.color = c(0x52FFD36B)
                for (q in -9..9 step 18) for (i in 0..3) box(cv, x + q * k - 4f + i * .6f, 157f + i * 6f, x + q * k + 4f - i * .6f, 158.6f + i * 6f, .8f)
            }
            shape(cv, dark) { moveTo(214f, 178f); quadTo(238f, 187f, 264f, 178f); quadTo(260f, 189f, 250f, 189f); lineTo(228f, 189f); quadTo(218f, 189f, 214f, 178f) }
            stroke(cv, dark, 1.6f) { moveTo(240f, 180f); lineTo(240f, 164f) }
            light(cv, 240f, 163f, 15f, c(0x88FFCF70))
            f.color = c(0xFFFFE3A3); cv.drawCircle(240f, 163f, 2.6f, f)
        }
        for (i in 0 until (w / 7f).toInt() + 1) {                              // reeds
            val x = i * 7f + rnd(i, 1) * 6f; val ht = 8f + rnd(i, 2) * 15f
            stroke(cv, c(0xFF120D33), 1.7f) { moveTo(x, SCENE_H); quadTo(x, SCENE_H - ht * .6f, x + (rnd(i, 3) - .5f) * 8f, SCENE_H - ht) }
        }
    }

    private fun light(cv: Canvas, x: Float, y: Float, rad: Float, color: Int) {
        f.shader = RadialGradient(x, y, rad, color, color and 0xFFFFFF, Shader.TileMode.CLAMP)
        f.color = -1; cv.drawCircle(x, y, rad, f); f.shader = null
    }

    private fun moonSky(cv: Canvas, ground: Float, t: Float) {
        val n = min(90, (w * h / 4600f).toInt())
        for (i in 0 until n) {
            f.color = fade(-1, .25f + .6f * abs(sin(t * (.35f + rnd(i, 3) * .7f) + i)))
            cv.drawCircle(rnd(i, 1) * w, rnd(i, 2) * max(80f, ground - 110f), .5f + rnd(i, 4).pow(3) * 1.5f, f)
        }
        val x = w * .77f; val y = lightY(ground)
        glow?.let { sprite(cv, it, x, y, 190f + 8f * sin(t * 1.4f), 0f, .2f) }
        crescent(cv, x, y, 32f, c(0xFFFFE3A3))
        f.color = c(0x66D9A94F); cv.drawCircle(x - 18f, y - 2f, 4f, f); cv.drawCircle(x - 11f, y + 16f, 5f, f); cv.drawCircle(x - 21f, y + 10f, 2.4f, f)
        for (i in 0..2) {                                                       // stars on strings, swinging
            val sx = x + 4f + i * 11f; val len = STRINGS[i]
            cv.save(); cv.translate(sx, y - 27f + i * 5f); cv.rotate(5f * sin(t * 1.5f + i * 1.3f))
            s.color = c(0xAACBB8FF); s.strokeWidth = 1f; cv.drawLine(0f, 0f, 0f, len, s)
            star(cv, 0f, len + 4f, 5.4f - i * .8f, if (i == 1) c(0xFFCBB8FF) else c(0xFFFFD36B))
            cv.restore()
        }
    }

    private fun shootingStar(cv: Canvas, t: Float) {
        val q = t / 6.5f
        val no = floor(q).toInt()
        val k = (q - floor(q)) * 6.5f / 1.1f
        if (k > 1f) return
        val x = w * (.35f + .6f * rnd(no, 1)) - k * 230f
        val y = h * (.1f + .25f * rnd(no, 2)) + k * 105f
        s.strokeWidth = 2f
        for (i in 0 until 8) {                                                  // the tail fades out in steps
            s.color = fade(if (i < 2) -1 else c(0xFFCBB8FF), sin(k * PI.toFloat()) * (1f - i / 8f))
            cv.drawLine(x + i * 11f, y - i * 5f, x + (i + 1) * 11f, y - (i + 1) * 5f, s)
        }
    }

    private fun fireflies(cv: Canvas, t: Float, ground: Float) {
        val n = min(26, Math.round(w / 24f))
        for (i in 0 until n) {
            val a = max(0f, sin(t * (.8f + rnd(i, 6)) + i * 1.9f))
            if (a < .02f) continue
            val x = rnd(i, 1) * w + sin(t * (.3f + rnd(i, 4) * .4f) + i * 2f) * 30f
            val y = ground - 16f - rnd(i, 2) * 190f + sin(t * (.5f + rnd(i, 3) * .5f) + i) * 20f
            sprite(cv, petals[0], x, y, 13f + rnd(i, 5) * 12f, 0f, a.pow(.7f))
        }
    }

    private val LEGS = floatArrayOf(-17f, -6f, 6f, 17f)
    private val STRINGS = floatArrayOf(19f, 25f, 12f)
    private val PETALS = intArrayOf(c(0xFFFF8FB1), c(0xFFFFC93C), c(0xFF8FB8FF))
    private val BLOOMS = intArrayOf(c(0xFFFF8FB1), c(0xFFFFD24A), -1, c(0xFFB79CFF))
    private val WINGS = intArrayOf(c(0xFFFF9D42), c(0xFF5B8DF0), c(0xFFF277A6), c(0xFFFFCF3F))
    private val PAPER = intArrayOf(c(0xFFFF8A5C), c(0xFF4FD2E8), c(0xFFFFC857), c(0xFFF07CB0))
    private val LIGHTS = intArrayOf(c(0xFFFF5A6E), c(0xFFFFD36B), c(0xFF58C79A), c(0xFF7CC8F2))
    private val FLAGS = intArrayOf(c(0xFF1F4FA8), c(0xFFD8323C), c(0xFFF3A81C), c(0xFF2E9A6B))
    private val BURST = intArrayOf(c(0xFFFFD36B), c(0xFFFF7AB8), c(0xFF7CC8F2), c(0xFF9BE07A), c(0xFFFF9A5A), c(0xFFB79CFF))
}
