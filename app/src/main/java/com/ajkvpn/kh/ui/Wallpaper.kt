package com.ajkvpn.kh.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.net.Uri
import androidx.core.graphics.ColorUtils
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * The user's own wallpaper behind the app (Settings > Theme > Wallpaper), and the "Smart" theme made from its colours.
 *
 * The picked image is copied once into the app's private storage (scaled to the screen, turned upright from its EXIF
 * orientation, JPEG), so the original photo can be moved or deleted. It is drawn "center crop" with a layer of the theme's
 * background colour on top ([dim], 0-80 %) so text on it stays readable.
 */
object Wallpaper {
    private const val FILE = "wallpaper.jpg"
    private const val PREFS = "ajkvpn_ui"
    private var file: File? = null
    private var bmp: Bitmap? = null
    @Volatile private var loaded = false

    /** 0..0.8: how much of the theme's background colour covers the picture. */
    var dim: Float = 0.35f
        private set

    fun init(ctx: Context) {
        if (file != null) return
        file = File(ctx.applicationContext.filesDir, FILE)
        has = file!!.exists()
        dim = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getFloat("wall_dim", 0.35f).coerceIn(0f, 0.8f)
    }

    @Volatile var has: Boolean = false
        private set

    /** The wallpaper bitmap (loaded once), or null. */
    fun bitmap(): Bitmap? {
        if (!loaded) {
            loaded = true
            val f = file
            bmp = if (f != null && f.exists()) try { BitmapFactory.decodeFile(f.path) } catch (e: Throwable) { null } else null
        }
        return bmp
    }

    fun setDim(ctx: Context, v: Float) {
        dim = v.coerceIn(0f, 0.8f)
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putFloat("wall_dim", dim).apply()
    }

    /**
     * Copies the picked image (call off the main thread). Returns the Smart palette made from it, or throws with a reason.
     */
    fun set(ctx: Context, uri: Uri): Palette {
        init(ctx)
        val dm = ctx.resources.displayMetrics
        val maxW = max(dm.widthPixels, 720)
        val maxH = max(dm.heightPixels, 1280)
        val cr = ctx.contentResolver
        val tmp = File(ctx.cacheDir, "wall_in")
        cr.openInputStream(uri)?.use { i -> tmp.outputStream().use { o -> i.copyTo(o) } } ?: throw IllegalStateException("Cannot open the image")
        try {
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(tmp.path, o)
            if (o.outWidth <= 0 || o.outHeight <= 0) throw IllegalStateException("This file is not an image")
            var sample = 1
            while (o.outWidth / (sample * 2) >= maxW && o.outHeight / (sample * 2) >= maxH) sample *= 2
            var b = BitmapFactory.decodeFile(tmp.path, BitmapFactory.Options().apply { inSampleSize = sample })
                ?: throw IllegalStateException("This file is not an image")
            val deg = try {
                when (android.media.ExifInterface(tmp.path).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1)) {
                    6 -> 90; 3 -> 180; 8 -> 270; else -> 0
                }
            } catch (e: Exception) { 0 }
            if (deg != 0) b = Bitmap.createBitmap(b, 0, 0, b.width, b.height, Matrix().apply { postRotate(deg.toFloat()) }, true)
            val scale = min(1f, max(maxW.toFloat() / b.width, maxH.toFloat() / b.height))
            if (scale < 0.99f) b = Bitmap.createScaledBitmap(b, (b.width * scale).toInt(), (b.height * scale).toInt(), true)
            val f = file!!
            f.outputStream().use { out -> b.compress(Bitmap.CompressFormat.JPEG, 90, out) }
            bmp = b
            loaded = true
            has = true
            return smartPalette(b)
        } finally {
            tmp.delete()
        }
    }

    fun clear(ctx: Context) {
        init(ctx)
        file?.delete()
        bmp = null
        loaded = true
        has = false
    }

    /** Window background: the picture, center crop, under a [dim] layer of the theme's background colour. */
    fun drawable(p: Palette): Drawable? {
        val b = bitmap() ?: return null
        return object : Drawable() {
            private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
            private val m = Matrix()
            override fun draw(c: Canvas) {
                val r = bounds
                if (r.isEmpty) return
                val s = max(r.width().toFloat() / b.width, r.height().toFloat() / b.height)
                m.reset()
                m.setScale(s, s)
                m.postTranslate(r.left + (r.width() - b.width * s) / 2f, r.top + (r.height() - b.height * s) / 2f)
                c.drawBitmap(b, m, paint)
                c.drawColor(ColorUtils.setAlphaComponent(p.bg, (dim * 255).toInt()))
            }
            override fun setAlpha(alpha: Int) {}
            override fun setColorFilter(cf: ColorFilter?) {}
            @Deprecated("Deprecated in Java")
            override fun getOpacity() = PixelFormat.OPAQUE
        }
    }

    // ------------------------------------------------------------------ Smart theme from the picture

    /**
     * A full theme from the picture: light or dark from its average brightness, the background and cards tinted with its
     * main colour, the accents from its two strongest colours (hues at least 40 degrees apart).
     */
    fun smartPalette(src: Bitmap): Palette {
        val small = Bitmap.createScaledBitmap(src, 48, 48, true)
        val bins = FloatArray(36)           // hue histogram weighted by saturation x brightness (vivid colours)
        val binSat = FloatArray(36)
        val binVal = FloatArray(36)
        val hsv = FloatArray(3)
        var lum = 0.0
        var domR = 0.0; var domG = 0.0; var domB = 0.0
        val n = small.width * small.height
        for (y in 0 until small.height) for (x in 0 until small.width) {
            val c = small.getPixel(x, y)
            lum += ColorUtils.calculateLuminance(c)
            domR += Color.red(c); domG += Color.green(c); domB += Color.blue(c)
            Color.colorToHSV(c, hsv)
            val w = hsv[1] * hsv[2] * hsv[2]
            if (hsv[1] < 0.18f || hsv[2] < 0.18f) continue
            val i = ((hsv[0] / 10f).toInt()).coerceIn(0, 35)
            bins[i] += w
            binSat[i] += hsv[1] * w
            binVal[i] += hsv[2] * w
        }
        if (small !== src) small.recycle()
        val dark = lum / n < 0.42
        val dom = Color.rgb((domR / n).toInt(), (domG / n).toInt(), (domB / n).toInt())
        Color.colorToHSV(dom, hsv)
        val domHue = hsv[0]
        // smooth the histogram over neighbours, then take the two best hues far enough apart
        val sm = FloatArray(36) { bins[(it + 35) % 36] * 0.5f + bins[it] + bins[(it + 1) % 36] * 0.5f }
        val first = sm.indices.maxByOrNull { sm[it] } ?: 0
        val hasColour = sm[first] > 0.5f
        val second = sm.indices.filter { hueDist(it * 10f, first * 10f) >= 40f }.maxByOrNull { sm[it] }
        val h1 = if (hasColour) first * 10f + 5f else (domHue + 230f) % 360f
        // a second colour of the picture even if it covers little of it; else a neighbouring hue (orange -> pink, blue -> cyan)
        val h2 = if (second != null && sm[second] > sm[first] * 0.05f) second * 10f + 5f else (h1 + 325f) % 360f
        val a = accent(h1, dark)
        val b = accent(h2, dark)
        val tint = if (hasColour) h1 else domHue
        return if (dark) Palette(Themes.SMART_ID, "Smart",
            hsvColor(tint, 0.35f, 0.07f), hsvColor(tint, 0.30f, 0.12f), hsvColor(tint, 0.28f, 0.17f),
            hsvColor(tint, 0.05f, 0.97f), hsvColor(tint, 0.18f, 0.68f), a, b, true)
        else Palette(Themes.SMART_ID, "Smart",
            hsvColor(tint, 0.07f, 0.97f), Color.WHITE, hsvColor(tint, 0.06f, 0.96f),
            hsvColor(tint, 0.45f, 0.15f), hsvColor(tint, 0.20f, 0.48f), a, b, false)
    }

    private fun accent(h: Float, dark: Boolean) = hsvColor(h, 0.70f, if (dark) 0.98f else 0.88f)
    private fun hsvColor(h: Float, s: Float, v: Float) = Color.HSVToColor(floatArrayOf(((h % 360f) + 360f) % 360f, s, v))
    private fun hueDist(x: Float, y: Float): Float { val d = abs(x - y) % 360f; return if (d > 180f) 360f - d else d }
}
