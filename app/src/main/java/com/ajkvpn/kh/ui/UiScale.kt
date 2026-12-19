package com.ajkvpn.kh.ui

import android.content.Context
import android.content.res.Configuration

/**
 * Keeps the app the same compact size on every phone.
 *
 * Android's "Display size" makes the screen narrower in dp (a 360 dp phone becomes 315 dp) and "Font size" makes every
 * sp text bigger. Together they left no room for the texts: the title broke into "AJK / VP / N" and names were cut off.
 * Activities pass their base context through [wrap]; sheets, dialogs, menus and dp() all follow the activity's context.
 *  - screen narrower than [DESIGN_WIDTH_DP]: the density is lowered until it is that wide (at most by 25%);
 *  - font scale above [MAX_FONT_SCALE]: limited to it. A smaller font chosen by the user is kept.
 * Phones that are already wide enough, with the normal font, are not changed at all.
 */
object UiScale {
    const val DESIGN_WIDTH_DP = 360
    const val MAX_FONT_SCALE = 1.0f
    private const val MIN_RATIO = 0.75f

    fun wrap(base: Context): Context {
        val cur = base.resources.configuration
        val font = font(cur.fontScale)
        val dpi = density(cur.densityDpi, cur.smallestScreenWidthDp)
        if (font == cur.fontScale && dpi == cur.densityDpi) return base
        val c = Configuration()                     // only the values set here are overridden
        c.fontScale = font
        if (dpi != cur.densityDpi) {
            c.densityDpi = dpi
            c.screenWidthDp = rescale(cur.screenWidthDp, cur.densityDpi, dpi)
            c.screenHeightDp = rescale(cur.screenHeightDp, cur.densityDpi, dpi)
            c.smallestScreenWidthDp = rescale(cur.smallestScreenWidthDp, cur.densityDpi, dpi)
        }
        return base.createConfigurationContext(c)
    }

    fun font(scale: Float): Float = if (scale > MAX_FONT_SCALE) MAX_FONT_SCALE else scale

    /** Density to use; 0 in either value means "unknown": unchanged. */
    fun density(dpi: Int, smallestWidthDp: Int): Int {
        if (dpi <= 0 || smallestWidthDp <= 0 || smallestWidthDp >= DESIGN_WIDTH_DP) return dpi
        val ratio = (smallestWidthDp.toFloat() / DESIGN_WIDTH_DP).coerceAtLeast(MIN_RATIO)
        return (dpi * ratio).toInt()
    }

    fun rescale(dp: Int, fromDpi: Int, toDpi: Int): Int = if (dp <= 0) dp else dp * fromDpi / toDpi
}
