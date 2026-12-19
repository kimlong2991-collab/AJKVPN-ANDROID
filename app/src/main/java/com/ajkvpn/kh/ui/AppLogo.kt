package com.ajkvpn.kh.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.net.Uri
import android.widget.ImageView
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import com.ajkvpn.kh.MainScreen
import com.ajkvpn.kh.R
import java.io.File
import kotlin.math.max
import kotlin.math.min

/**
 * The user's own logo (Settings > Theme > App logo): any picture, cropped to a square. It replaces the animated logo in
 * the app header, and "Add to home screen" pins a home-screen icon with it.
 *
 * Android does not let an app change its real launcher icon to an arbitrary picture, so the home-screen icon is a pinned
 * shortcut that opens the app (Android 8+: the launcher asks; older launchers add it directly). Some launchers draw a
 * small AJKVPN badge on it.
 */
object AppLogo {
    private const val FILE = "logo.png"
    private const val SHORTCUT_ID = "ajk_own_logo"
    private const val SIZE = 512

    private var file: File? = null
    private var bmp: Bitmap? = null
    @Volatile private var loaded = false
    @Volatile var has = false
        private set

    fun init(ctx: Context) {
        if (file != null) return
        val f = File(ctx.applicationContext.filesDir, FILE)
        file = f
        has = f.exists()
        resetOldIcons(ctx)
    }

    fun bitmap(): Bitmap? {
        if (!loaded) {
            loaded = true
            val f = file
            bmp = if (f != null && f.exists()) try { BitmapFactory.decodeFile(f.path) } catch (e: Throwable) { null } else null
        }
        return bmp
    }

    /** Header logo: the user's picture, or the built-in animated logo. */
    fun show(iv: ImageView) {
        val b = bitmap()
        if (b != null) {
            iv.setImageBitmap(b)
            iv.scaleType = ImageView.ScaleType.CENTER_CROP
        } else {
            iv.setImageResource(R.drawable.logo_anim)
        }
    }

    /** Still logo (drawer header, update sheet): the user's picture, or the built-in icon. */
    fun showStill(iv: ImageView) {
        val b = bitmap()
        if (b != null) iv.setImageBitmap(b) else iv.setImageResource(R.drawable.icon)
        iv.scaleType = ImageView.ScaleType.CENTER_CROP
    }

    /** Copies the picked image as a 512 px square (call off the main thread). */
    fun set(ctx: Context, uri: Uri) {
        init(ctx)
        val tmp = File(ctx.cacheDir, "logo_in")
        ctx.contentResolver.openInputStream(uri)?.use { i -> tmp.outputStream().use { o -> i.copyTo(o) } }
            ?: throw IllegalStateException("Cannot open the image")
        try {
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(tmp.path, o)
            if (o.outWidth <= 0 || o.outHeight <= 0) throw IllegalStateException("This file is not an image")
            var sample = 1
            while (min(o.outWidth, o.outHeight) / (sample * 2) >= SIZE) sample *= 2
            var b = BitmapFactory.decodeFile(tmp.path, BitmapFactory.Options().apply { inSampleSize = sample })
                ?: throw IllegalStateException("This file is not an image")
            val deg = try {
                when (android.media.ExifInterface(tmp.path).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1)) {
                    6 -> 90; 3 -> 180; 8 -> 270; else -> 0
                }
            } catch (e: Exception) { 0 }
            if (deg != 0) b = Bitmap.createBitmap(b, 0, 0, b.width, b.height, Matrix().apply { postRotate(deg.toFloat()) }, true)
            // center square, scaled to SIZE
            val side = min(b.width, b.height)
            val out = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
            val sc = SIZE.toFloat() / side
            val m = Matrix().apply {
                postTranslate(-(b.width - side) / 2f, -(b.height - side) / 2f)
                postScale(sc, sc)
            }
            Canvas(out).drawBitmap(b, m, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
            file!!.outputStream().use { s -> out.compress(Bitmap.CompressFormat.PNG, 100, s) }
            bmp = out
            loaded = true
            has = true
        } finally {
            tmp.delete()
        }
        updatePinned(ctx)          // an icon already on the home screen takes the new picture
    }

    fun clear(ctx: Context) {
        init(ctx)
        file?.delete()
        bmp = null
        loaded = true
        has = false
        try { ShortcutManagerCompat.disableShortcuts(ctx, listOf(SHORTCUT_ID), "Logo removed") } catch (e: Throwable) { }
    }

    /** Can the launcher add an icon for us? */
    fun canPin(ctx: Context): Boolean = try { ShortcutManagerCompat.isRequestPinShortcutSupported(ctx) } catch (e: Throwable) { false }

    /** Asks the launcher to add a home-screen icon with the logo. Returns false if the launcher can't. */
    fun pin(ctx: Context): Boolean {
        val info = shortcut(ctx) ?: return false
        return try {
            try { ShortcutManagerCompat.enableShortcuts(ctx, listOf(info)) } catch (e: Throwable) { }
            ShortcutManagerCompat.requestPinShortcut(ctx, info, null)
        } catch (e: Throwable) { false }
    }

    private fun updatePinned(ctx: Context) {
        val info = shortcut(ctx) ?: return
        try { ShortcutManagerCompat.enableShortcuts(ctx, listOf(info)) } catch (e: Throwable) { }
        try { ShortcutManagerCompat.updateShortcuts(ctx, listOf(info)) } catch (e: Throwable) { }
    }

    private fun shortcut(ctx: Context): ShortcutInfoCompat? {
        val b = bitmap() ?: return null
        val intent = Intent(ctx, MainScreen::class.java).setAction(Intent.ACTION_MAIN)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        return ShortcutInfoCompat.Builder(ctx, SHORTCUT_ID)
            .setShortLabel(ctx.getString(R.string.app_name))
            .setIcon(IconCompat.createWithAdaptiveBitmap(adaptive(b)))
            .setIntent(intent)
            .build()
    }

    /**
     * Adaptive icon: 108 dp canvas, the launcher's mask shows about the middle 72 dp. The picture fills the middle
     * 80 dp (corners of a square mask stay inside it); the rest is the picture's own edge colour.
     */
    private fun adaptive(src: Bitmap): Bitmap {
        val n = 432
        val out = Bitmap.createBitmap(n, n, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        c.drawColor(edgeColour(src))
        val inner = (n * 80f / 108f).toInt()
        val off = (n - inner) / 2f
        val m = Matrix().apply {
            postScale(inner.toFloat() / src.width, inner.toFloat() / src.height)
            postTranslate(off, off)
        }
        c.drawBitmap(src, m, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
        return out
    }

    private fun edgeColour(b: Bitmap): Int {
        var r = 0L; var g = 0L; var bl = 0L; var n = 0
        val w = b.width; val h = b.height
        val step = max(1, w / 32)
        for (i in 0 until w step step) for (y in intArrayOf(0, h - 1)) {
            val p = b.getPixel(i, y); r += (p shr 16) and 255; g += (p shr 8) and 255; bl += p and 255; n++
        }
        for (i in 0 until h step step) for (x in intArrayOf(0, w - 1)) {
            val p = b.getPixel(x, i); r += (p shr 16) and 255; g += (p shr 8) and 255; bl += p and 255; n++
        }
        if (n == 0) return 0xFF1A1F2E.toInt()
        return (0xFF shl 24) or ((r / n).toInt() shl 16) or ((g / n).toInt() shl 8) or (bl / n).toInt()
    }

    /**
     * 1.4.17 had coloured launcher icons (activity-aliases). They are gone; if one of them was picked, the normal icon is
     * switched back on (the old aliases stay in the manifest, hidden, so this can be undone safely).
     */
    private fun resetOldIcons(ctx: Context) {
        val pm = ctx.packageManager
        val pkg = ctx.packageName
        val old = listOf("Icon_Purple", "Icon_Pink", "Icon_Red", "Icon_Gold", "Icon_Green", "Icon_Silver")
        try {
            val anyOld = old.any {
                pm.getComponentEnabledSetting(ComponentName(pkg, "$pkg.$it")) == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            }
            val main = ComponentName(pkg, "$pkg.MainActivity")
            if (!anyOld && pm.getComponentEnabledSetting(main) != PackageManager.COMPONENT_ENABLED_STATE_DISABLED) return
            pm.setComponentEnabledSetting(main, PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, PackageManager.DONT_KILL_APP)
            for (n in old) pm.setComponentEnabledSetting(ComponentName(pkg, "$pkg.$n"),
                PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, PackageManager.DONT_KILL_APP)
        } catch (e: Throwable) { }
    }
}
