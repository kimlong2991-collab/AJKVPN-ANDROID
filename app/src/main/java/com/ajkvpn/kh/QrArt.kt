package com.ajkvpn.kh

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.widget.Toast
import androidx.core.content.FileProvider
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.google.zxing.qrcode.encoder.Encoder
import com.google.zxing.qrcode.encoder.QRCode
import java.io.File

/** Draws a share link as a QR code: rounded dots, rounded corner eyes and the round app icon in the middle. */
object QrArt {
    private const val DARK = 0xFF07124A.toInt()
    private const val BLUE = 0xFF0B46B8.toInt()
    private const val QUIET = 3          // white modules around the code (the card around it adds more)

    /** A square bitmap of [size] px, or null when the text is too long for a QR code. */
    fun draw(ctx: Context, text: String, size: Int): Bitmap? {
        // H survives the icon best; very long links only fit with less error correction (then the icon is smaller)
        var code: QRCode? = null
        var logo = 0.20f
        for ((level, share) in listOf(ErrorCorrectionLevel.H to 0.20f, ErrorCorrectionLevel.Q to 0.17f, ErrorCorrectionLevel.M to 0.14f)) {
            code = encode(text, level)
            logo = share
            if (code != null) break
        }
        val m = code?.matrix ?: return null
        val n = m.width
        val cell = size.toFloat() / (n + QUIET * 2)
        val origin = cell * QUIET

        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        c.drawColor(Color.WHITE)
        val ink = Paint(Paint.ANTI_ALIAS_FLAG)
        ink.shader = LinearGradient(0f, 0f, size.toFloat(), size.toFloat(), intArrayOf(BLUE, DARK, BLUE), null, Shader.TileMode.CLAMP)

        val mid = size / 2f
        val logoR = n * cell * logo / 2f
        val clearR = logoR + cell * 0.9f

        // data dots (the three eyes are drawn separately; nothing under the icon)
        for (y in 0 until n) for (x in 0 until n) {
            if (m.get(x, y).toInt() != 1 || isEye(x, y, n)) continue
            val cx = origin + (x + 0.5f) * cell
            val cy = origin + (y + 0.5f) * cell
            if ((cx - mid) * (cx - mid) + (cy - mid) * (cy - mid) < clearR * clearR) continue
            c.drawCircle(cx, cy, cell * 0.47f, ink)
        }

        // eyes: rounded ring 7x7 with a rounded 3x3 centre
        val ring = Paint(ink).apply { style = Paint.Style.STROKE; strokeWidth = cell }
        for ((ex, ey) in listOf(0 to 0, n - 7 to 0, 0 to n - 7)) {
            val l = origin + ex * cell
            val t = origin + ey * cell
            c.drawRoundRect(RectF(l + cell / 2, t + cell / 2, l + cell * 6.5f, t + cell * 6.5f), cell * 1.9f, cell * 1.9f, ring)
            c.drawRoundRect(RectF(l + cell * 2, t + cell * 2, l + cell * 5, t + cell * 5), cell * 0.95f, cell * 0.95f, ink)
        }

        drawLogo(ctx, c, mid, logoR, cell)
        return out
    }

    private fun encode(text: String, level: ErrorCorrectionLevel): QRCode? = try {
        val hints = HashMap<EncodeHintType, Any>()
        if (text.any { it.code > 127 }) hints[EncodeHintType.CHARACTER_SET] = "UTF-8"     // emoji / Khmer server names
        Encoder.encode(text, level, hints)
    } catch (e: Exception) {
        null
    }

    private fun isEye(x: Int, y: Int, n: Int) = (x < 7 && y < 7) || (x >= n - 7 && y < 7) || (x < 7 && y >= n - 7)

    private fun drawLogo(ctx: Context, c: Canvas, mid: Float, r: Float, cell: Float) {
        val white = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        c.drawCircle(mid, mid, r + cell * 0.8f, white)
        val opt = BitmapFactory.Options().apply { inScaled = false; inSampleSize = 2 }
        val icon = BitmapFactory.decodeResource(ctx.resources, R.drawable.icon, opt) ?: return
        val shader = BitmapShader(icon, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        val scale = r * 2 / minOf(icon.width, icon.height)
        shader.setLocalMatrix(Matrix().apply {
            setScale(scale, scale)
            postTranslate(mid - icon.width * scale / 2, mid - icon.height * scale / 2)
        })
        c.drawCircle(mid, mid, r, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply { this.shader = shader })
        c.drawCircle(mid, mid, r, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = cell * 0.35f
            color = BLUE
        })
        icon.recycle()
    }

    /** Opens the Android share menu with the QR code as a PNG picture. */
    fun share(ctx: Context, qr: Bitmap) {
        try {
            val dir = File(ctx.cacheDir, "qr").apply { mkdirs() }
            val file = File(dir, "ajk-server-qr.png")
            file.outputStream().use { qr.compress(Bitmap.CompressFormat.PNG, 100, it) }
            val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".qr", file)
            val i = Intent(Intent.ACTION_SEND)
            i.type = "image/png"
            i.putExtra(Intent.EXTRA_STREAM, uri)
            i.clipData = ClipData.newRawUri("QR code", uri)          // lets the share menu show a preview
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            ctx.startActivity(Intent.createChooser(i, L10n.t("Share QR code")))
        } catch (e: Exception) {
            Toast.makeText(ctx, L10n.t("Could not share the QR image"), Toast.LENGTH_SHORT).show()
        }
    }
}
