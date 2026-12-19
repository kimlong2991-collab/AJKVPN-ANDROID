package com.ajkvpn.kh.ui

import android.animation.ValueAnimator
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import androidx.core.graphics.ColorUtils
import java.util.concurrent.CopyOnWriteArrayList

/** One colour theme. Same fields as the THEMES table in the web UI (bg, card, card2, tx, mut, a, b). */
data class Palette(
    val id: String,
    val name: String,
    val bg: Int,
    val card: Int,
    val card2: Int,
    val tx: Int,
    val mut: Int,
    val a: Int,
    val b: Int,
    val dark: Boolean,
    /** Liquid Glass: see-through cards with a light edge over a moving colour background (LiquidBackground). */
    val glass: Boolean = false
) {
    fun mix(o: Palette, t: Float) = Palette(
        o.id, o.name,
        ColorUtils.blendARGB(bg, o.bg, t),
        ColorUtils.blendARGB(card, o.card, t),
        ColorUtils.blendARGB(card2, o.card2, t),
        ColorUtils.blendARGB(tx, o.tx, t),
        ColorUtils.blendARGB(mut, o.mut, t),
        ColorUtils.blendARGB(a, o.a, t),
        ColorUtils.blendARGB(b, o.b, t),
        o.dark,
        o.glass
    )
}

object Themes {
    private fun p(
        id: String, name: String, bg: String, card: String, card2: String,
        tx: String, mut: String, a: String, b: String, dark: Boolean, glass: Boolean = false
    ) = Palette(
        id, name, Color.parseColor(bg), Color.parseColor(card), Color.parseColor(card2),
        Color.parseColor(tx), Color.parseColor(mut), Color.parseColor(a), Color.parseColor(b), dark, glass
    )

    val all: List<Palette> = listOf(
        // Liquid Glass: cards are see-through (#AARRGGBB), the background is LiquidBackground
        p("glass", "Liquid Glass", "#e9eefc", "#9effffff", "#70ffffff", "#0b1020", "#4b5675", "#5b7cff", "#b86bff", false, true),
        p("glass_dark", "Liquid Glass Dark", "#070a16", "#2affffff", "#1cffffff", "#f3f6ff", "#a9b2d3", "#7c9cff", "#ff6bd6", true, true),
        p("midnight", "Midnight", "#0b0f1a", "#141a2b", "#1a2238", "#eef1fb", "#8791b1", "#7c5cff", "#22d3ee", true),
        p("ocean", "Ocean", "#08141f", "#0f2233", "#15304a", "#e9f5ff", "#7fa3bd", "#0ea5e9", "#2dd4bf", true),
        p("sunset", "Sunset", "#1a0f14", "#261820", "#33202b", "#fff1ec", "#b98d94", "#ff6b6b", "#ffb347", true),
        p("forest", "Forest", "#0a1410", "#11211a", "#183027", "#ecfaf2", "#82a894", "#22c55e", "#84cc16", true),
        p("rose", "Rose", "#190d17", "#251425", "#331c33", "#ffeef8", "#b48aa8", "#ec4899", "#fb7185", true),
        p("aurora", "Aurora", "#0a1020", "#121a33", "#1a2447", "#eef2ff", "#8b98c9", "#10b981", "#6366f1", true),
        p("lavender", "Lavender", "#14111f", "#1e1930", "#292242", "#f3efff", "#9d92c4", "#a78bfa", "#e879f9", true),
        p("amoled", "AMOLED", "#000000", "#0e0e10", "#17171a", "#ffffff", "#8a8a93", "#8b5cf6", "#06b6d4", true),
        p("slate", "Slate", "#0f1115", "#181b21", "#21252d", "#eceff4", "#8c94a3", "#5b6b85", "#7b93b8", true),
        p("light", "Light", "#f2f4fb", "#ffffff", "#eef1fb", "#141a2b", "#6b7597", "#7c5cff", "#22d3ee", false),
        p("cloud", "Cloud", "#eef6ff", "#ffffff", "#e3effd", "#0f2a43", "#607b96", "#2563eb", "#06b6d4", false),
        p("peach", "Peach", "#fff4ee", "#ffffff", "#ffe9de", "#3b1f14", "#94705f", "#ff7a45", "#ff4d8d", false),
        p("mint", "Mint", "#eefaf4", "#ffffff", "#def5e9", "#12332a", "#5f8a78", "#10b981", "#06b6d4", false)
    )

    const val DEFAULT_ID = "glass"          // first install: Liquid Glass (an existing install keeps its theme)

    /** The palette being shown right now (mid-way between two themes while the 350 ms fade runs). */
    var current: Palette = all.first { it.id == DEFAULT_ID }
        private set

    var selectedId: String = DEFAULT_ID
        private set

    /** Called on the main thread with every interpolated palette. */
    val listeners = CopyOnWriteArrayList<(Palette) -> Unit>()

    private var prefs: SharedPreferences? = null
    private var anim: ValueAnimator? = null

    fun init(ctx: Context) {
        if (prefs != null) return
        val sp = ctx.applicationContext.getSharedPreferences("ajkvpn_ui", Context.MODE_PRIVATE)
        prefs = sp
        val saved = all.firstOrNull { it.id == sp.getString("theme", null) } ?: all.first { it.id == DEFAULT_ID }      // first install: Liquid Glass
        current = saved
        selectedId = saved.id
    }

    fun select(id: String, animate: Boolean = true) {
        val to = all.firstOrNull { it.id == id } ?: return
        selectedId = to.id
        prefs?.edit()?.putString("theme", to.id)?.apply()
        anim?.cancel()
        val from = current
        if (!animate) {
            current = to
            dispatch()
            return
        }
        val a = ValueAnimator.ofFloat(0f, 1f)
        a.duration = 350
        a.addUpdateListener {
            current = from.mix(to, it.animatedValue as Float)
            dispatch()
        }
        anim = a
        a.start()
    }

    private fun dispatch() {
        val p = current
        for (l in listeners) l(p)
    }
}
