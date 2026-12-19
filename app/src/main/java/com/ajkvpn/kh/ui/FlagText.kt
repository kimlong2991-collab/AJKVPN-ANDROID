package com.ajkvpn.kh.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ReplacementSpan
import android.widget.TextView

/**
 * Shows flag emoji as flat rounded flag pictures (assets/flags/<code>.webp, Twemoji artwork, CC-BY 4.0).
 * Only what is drawn changes: the text itself (server name, link) keeps the emoji.
 * A flag emoji is two "regional indicator" letters (SG), or a tag sequence for England / Scotland / Wales.
 */
object FlagText {
    private val cache = HashMap<String, Bitmap?>()

    /** Puts [s] into [tv], with every flag emoji drawn as a picture. */
    fun set(tv: TextView, s: CharSequence) {
        tv.text = styled(tv.context, s)
    }

    fun styled(ctx: Context, s: CharSequence): CharSequence {
        var out: SpannableString? = null
        var i = 0
        while (i < s.length) {
            val first = Character.codePointAt(s, i)
            var end = i + Character.charCount(first)
            var code: String? = null
            if (isLetter(first) && end < s.length) {
                val second = Character.codePointAt(s, end)
                if (isLetter(second)) {
                    code = "" + letter(first) + letter(second)
                    end += Character.charCount(second)
                }
            } else if (first == 0x1F3F4) {                     // black flag + tag letters + cancel tag
                val tag = StringBuilder()
                var j = end
                while (j < s.length) {
                    val c = Character.codePointAt(s, j)
                    j += Character.charCount(c)
                    if (c == 0xE007F) { code = tag.toString(); end = j; break }
                    if (c !in 0xE0061..0xE007A) break
                    tag.append((c - 0xE0000).toChar())
                }
            }
            val bmp = code?.let { bitmap(ctx, it) }
            if (bmp != null) {
                val span = out ?: SpannableString(s).also { out = it }
                span.setSpan(FlagSpan(bmp), i, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            i = end
        }
        return out ?: s
    }

    private fun isLetter(c: Int) = c in 0x1F1E6..0x1F1FF
    private fun letter(c: Int) = ('a'.code + (c - 0x1F1E6)).toChar()

    private fun bitmap(ctx: Context, code: String): Bitmap? = synchronized(cache) {
        if (!cache.containsKey(code)) {
            cache[code] = try {
                ctx.assets.open("flags/$code.webp").use { BitmapFactory.decodeStream(it) }
            } catch (e: Exception) { null }                    // no picture: the emoji stays
        }
        cache[code]
    }

    /** The flag, as tall as a capital letter line and centred on the text. */
    private class FlagSpan(private val bmp: Bitmap) : ReplacementSpan() {
        private val paintBmp = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val dst = RectF()

        private fun height(p: Paint) = p.textSize * 0.92f
        private fun width(p: Paint) = height(p) * bmp.width / bmp.height

        override fun getSize(paint: Paint, text: CharSequence?, start: Int, end: Int, fm: Paint.FontMetricsInt?): Int {
            if (fm != null) paint.getFontMetricsInt(fm)        // a line with only a flag keeps the normal height
            return Math.ceil((width(paint) + paint.textSize * 0.1f).toDouble()).toInt()
        }

        override fun draw(canvas: Canvas, text: CharSequence?, start: Int, end: Int, x: Float, top: Int, y: Int, bottom: Int, paint: Paint) {
            val middle = y - paint.textSize * 0.35f            // middle of the capitals above the baseline
            val h = height(paint)
            dst.set(x, middle - h / 2f, x + width(paint), middle + h / 2f)
            val alpha = paintBmp.alpha
            paintBmp.alpha = paint.alpha
            canvas.drawBitmap(bmp, null, dst, paintBmp)
            paintBmp.alpha = alpha
        }
    }
}
