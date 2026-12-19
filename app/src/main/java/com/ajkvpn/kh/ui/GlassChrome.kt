package com.ajkvpn.kh.ui

import android.graphics.Color
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import com.ajkvpn.kh.databinding.ActivityMainBinding

/**
 * Liquid Glass themes on Android 13+: real iOS-26-style glass from QWEA0/Liquid-Glass-Android (MIT): SDF refraction,
 * chromatic dispersion at the rim, a specular highlight that follows the phone's tilt, backdrop blur.
 *
 * The footer (selected server + power button) leaves the bottom of the screen and floats as a rounded glass panel over
 * the server list, so the list scrolls underneath it and its text bends in the glass rim. The window's moving colour
 * background is moved onto the root view, which the glass captures as its backdrop.
 *
 * Other themes, Android 12 and older, or any failure of the library: the footer stays where it was (see-through card),
 * exactly like before. Switching themes moves it back and forth.
 */
class GlassChrome(private val b: ActivityMainBinding) {
    private var glass: com.example.liquidglass.LiquidGlassView? = null
    private var footerIndex = -1
    private var footerLp: ViewGroup.LayoutParams? = null
    private var listPad = -1
    private var routeMargin = -1

    /** True while the footer floats in real glass. */
    val active: Boolean get() = glass != null

    /** Real glass for [p], if possible here; false = keep the classic footer. */
    fun update(p: Palette, liquid: LiquidBackground?, sbBottom: Int) {
        val want = p.glass && Build.VERSION.SDK_INT >= 33 && liquid != null
        if (want && glass == null) attach(liquid!!)
        else if (!want && glass != null) detach()
        val g = glass ?: return
        if (liquid != null && b.root.background !== liquid) b.root.background = liquid
        try { g.setGlassTint(p.a, if (p.dark) 0.10f else 0.06f) } catch (t: Throwable) { }
        place(sbBottom)
    }

    private fun attach(liquid: LiquidBackground) {
        val ctx = b.root.context
        val g = try {
            com.example.liquidglass.LiquidGlassView(ctx).apply {
                cornerRadius = ctx.dp(28)
                enableDynamicBackground = true          // the list scrolls under it
                enablePressEffect = false               // the panel itself is not a button (the power button inside is)
                enableSensorHighlight = true            // specular highlight follows the phone's tilt
                material = com.example.liquidglass.GlassMaterial.REGULAR
                clipChildren = false
            }
        } catch (t: Throwable) {
            android.util.Log.w("AjkGlass", "Liquid Glass not available: $t")
            return
        }
        val footer = b.footer
        val parent = footer.parent as? LinearLayout ?: return
        footerIndex = parent.indexOfChild(footer)
        footerLp = footer.layoutParams
        parent.removeView(footer)
        footer.background = null
        footer.elevation = 0f
        g.addView(footer, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        // above the content, below the drawer / scrim / toast (which come after the content in the root)
        b.root.addView(g, b.root.indexOfChild(b.content) + 1,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        // backdrop = the glass's parent (the root): moving colour background + header + server list behind it
        b.root.background = liquid
        listPad = b.rvServers.paddingBottom
        routeMargin = (b.route.layoutParams as ViewGroup.MarginLayoutParams).bottomMargin
        glass = g
        g.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom -> if (bottom - top != oldBottom - oldTop) spaceForPanel() }
    }

    private fun detach() {
        val g = glass ?: return
        glass = null
        val footer = b.footer
        g.removeView(footer)
        b.root.removeView(g)
        val parent = b.content
        parent.addView(footer, footerIndex.coerceIn(0, parent.childCount), footerLp)
        footer.elevation = footer.context.dp(10)
        b.root.setBackgroundColor(Color.TRANSPARENT)
        if (listPad >= 0) b.rvServers.setPadding(b.rvServers.paddingLeft, b.rvServers.paddingTop, b.rvServers.paddingRight, listPad)
        if (routeMargin >= 0) (b.route.layoutParams as ViewGroup.MarginLayoutParams).bottomMargin = routeMargin
        b.route.requestLayout()
    }

    /** Floating panel: 12 dp from the sides and from the navigation bar. */
    private fun place(sbBottom: Int) {
        val g = glass ?: return
        val ctx = g.context
        val lp = g.layoutParams as FrameLayout.LayoutParams
        val side = ctx.dpi(12)
        val bottom = ctx.dpi(12) + sbBottom
        if (lp.leftMargin != side || lp.rightMargin != side || lp.bottomMargin != bottom) {
            lp.setMargins(side, 0, side, bottom)
            g.layoutParams = lp
        }
        b.footer.setPadding(ctx.dpi(18), ctx.dpi(12), ctx.dpi(18), ctx.dpi(14))
        spaceForPanel()
    }

    /** The list scrolls under the panel but its last server can still be scrolled above it; the WARP card sits above it. */
    private fun spaceForPanel() {
        val g = glass ?: return
        val lp = g.layoutParams as FrameLayout.LayoutParams
        val h = g.height + lp.bottomMargin
        if (h <= lp.bottomMargin) return
        val pad = h + g.context.dpi(10)
        if (b.rvServers.paddingBottom != pad) b.rvServers.setPadding(b.rvServers.paddingLeft, b.rvServers.paddingTop, b.rvServers.paddingRight, pad)
        val rl = b.route.layoutParams as ViewGroup.MarginLayoutParams
        if (rl.bottomMargin != pad) { rl.bottomMargin = pad; b.route.layoutParams = rl }
    }

    /** Extra room the toast needs above the floating panel (0 without it). */
    fun panelHeight(): Int {
        val g = glass ?: return 0
        return g.height
    }
}
