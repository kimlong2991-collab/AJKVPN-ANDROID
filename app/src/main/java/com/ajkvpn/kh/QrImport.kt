package com.ajkvpn.kh

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.net.Uri
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.MultiFormatReader
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer

/** Reads the QR code of a picked picture (screenshot, saved photo ...). Everything happens on the phone. */
object QrImage {

    /** Text of the QR code in [uri], or null when the picture has none. Slow: call it off the UI thread. */
    fun decode(ctx: Context, uri: Uri): String? = try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        var found: String? = null
        // a big photo is tried smaller first; a small QR inside a long screenshot needs the bigger sizes
        for (max in intArrayOf(1000, 1800, 600)) {
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / sample > max * 3 / 2) sample *= 2
            val opt = BitmapFactory.Options().apply { inSampleSize = sample }
            val bmp = ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opt) } ?: break
            found = read(bmp)
            bmp.recycle()
            if (found != null) break
        }
        found
    } catch (e: Exception) {
        null
    } catch (e: OutOfMemoryError) {
        null
    }

    private fun read(src: Bitmap): String? {
        // white border + white under transparent pixels: a QR cropped tight or saved as a transparent PNG still reads
        val pad = maxOf(src.width, src.height) / 16
        val w = src.width + pad * 2
        val h = src.height + pad * 2
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        Canvas(bmp).apply { drawColor(Color.WHITE); drawBitmap(src, pad.toFloat(), pad.toFloat(), null) }
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        bmp.recycle()
        val plain: LuminanceSource = RGBLuminanceSource(w, h, px)
        return scan(plain) ?: scan(plain.invert())          // inverted = light QR on a dark background
    }

    private fun scan(source: LuminanceSource): String? = try {
        val hints = mapOf<DecodeHintType, Any>(
            DecodeHintType.TRY_HARDER to true,
            DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
            DecodeHintType.CHARACTER_SET to "UTF-8"
        )
        MultiFormatReader().decode(BinaryBitmap(HybridBinarizer(source)), hints).text?.takeIf { it.isNotBlank() }
    } catch (e: Exception) {
        null
    }
}
