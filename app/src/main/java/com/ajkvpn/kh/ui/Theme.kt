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
    val dark: Boolean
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
        o.dark
    )
}

object Themes {
    private fun p(
        id: String, name: String, bg: String, card: String, card2: String,
        tx: String, mut: String, a: String, b: String, dark: Boolean
    ) = Palette(
        id, name, Color.parseColor(bg), Color.parseColor(card), Color.parseColor(card2),
        Color.parseColor(tx), Color.parseColor(mut), Color.parseColor(a), Color.parseColor(b), dark
    )

    /** The built-in themes. */
    private val base: List<Palette> = listOf(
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

    /** Special and holiday themes: a colour theme plus a living scene behind the main screen ([HolidayArt], [HolidayView]). */
    val holidays: List<Palette> = listOf(
        // the Day and Night themes of the website
        p("day", "Day", "#d6efff", "#ffffff", "#e8f3fd", "#12294a", "#486482", "#1d5be0", "#1a8fe0", false),
        p("night", "Night", "#0d0926", "#1e1746", "#2a2160", "#f5f1ff", "#b0a6d8", "#8a63ff", "#b45cf5", true),
        // the look of the AnajakVPN app: also glass cards, its power button and font (NightLook)
        p(NightLook.ID, "AnajakVPN", "#050507", "#14151b", "#1a202b", "#f2f5fa", "#8c95a8", "#f3b94d", "#ffd54a", true),
        p("christmas", "Christmas", "#0b1f2c", "#14323f", "#1c4353", "#f2f8fa", "#a3bec8", "#f0485d", "#f4694f", true),
        p("newyear", "New Year", "#0c0e26", "#191b40", "#252857", "#f6f3ff", "#a9a6d0", "#ffd36b", "#ff7ab8", true),
        p("chinese", "Chinese New Year", "#3a0a11", "#58131b", "#701c24", "#fff3e0", "#e0ad9d", "#ffc64d", "#ff8f45", true),
        p("khmer", "Khmer New Year", "#fff0cf", "#ffffff", "#fff1d6", "#43210c", "#855f3f", "#d9541e", "#d63a7a", false),
        p("waterfest", "Water Festival", "#071c33", "#0f2c4a", "#173b5f", "#eff8ff", "#9dbdd8", "#1c9fd2", "#2f6fe8", true)
    )

    const val DEFAULT_ID = "light"
    const val SMART_ID = "smart"

    /** "Smart" theme: colours taken from the user's wallpaper (Wallpaper.smartPalette); null without a wallpaper. */
    var smart: Palette? = null
        private set

    /** Every theme the user can pick: Smart first (when there is a wallpaper), then the built-in ones. */
    val all: List<Palette> get() = listOfNotNull(smart) + base + holidays

    /** The plain colour themes (Smart first when there is a wallpaper). */
    val colours: List<Palette> get() = listOfNotNull(smart) + base

    /** Snow, fireworks, lanterns and flowers of the holiday themes move (Theme > Moving effects). */
    var effects: Boolean = true
        private set

    fun enableEffects(on: Boolean) {
        effects = on
        prefs?.edit()?.putBoolean("holiday_fx", on)?.apply()
        dispatch()
    }

    /** Text on a button in the theme's gradient: dark on the bright gold accents of a holiday theme, else white. */
    fun onAccent(p: Palette): Int =
        if (holidays.any { it.id == p.id } && ColorUtils.calculateLuminance(ColorUtils.blendARGB(p.a, p.b, 0.5f)) > 0.36) ON_GOLD
        else Color.WHITE

    private val ON_GOLD: Int = Color.parseColor("#3a1408")

    /** The theme's own colours (mid-way between two themes while the 350 ms fade runs). */
    private var shown: Palette = all.first { it.id == DEFAULT_ID }

    /**
     * The palette being shown right now. With a wallpaper, cards, panels and sheets are 80 % opaque so the picture
     * shows through them a little.
     */
    val current: Palette get() = see(shown)

    val shownId: String get() = shown.id

    const val WALL_OPACITY = 0.80f

    private fun see(p: Palette): Palette =
        if (!Wallpaper.has) p
        else p.copy(card = ColorUtils.setAlphaComponent(p.card, (WALL_OPACITY * 255).toInt()),
                    card2 = ColorUtils.setAlphaComponent(p.card2, (WALL_OPACITY * 255).toInt()))

    /** Repaint everything (wallpaper chosen or removed: the cards' opacity changes). */
    fun refresh() = dispatch()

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
        smart = loadSmart(sp)
        effects = sp.getBoolean("holiday_fx", true)
        val saved = all.firstOrNull { it.id == sp.getString("theme", null) } ?: all.first { it.id == DEFAULT_ID }      // first install: Light
        shown = saved
        selectedId = saved.id
    }

    fun select(id: String, animate: Boolean = true) {
        val to = all.firstOrNull { it.id == id } ?: return
        selectedId = to.id
        prefs?.edit()?.putString("theme", to.id)?.apply()
        anim?.cancel()
        val from = shown
        if (!animate) {
            shown = to
            dispatch()
            return
        }
        val a = ValueAnimator.ofFloat(0f, 1f)
        a.duration = 350
        a.addUpdateListener {
            shown = from.mix(to, it.animatedValue as Float)
            dispatch()
        }
        anim = a
        a.start()
    }

    /**
     * New Smart colours (a wallpaper was chosen) or none (wallpaper removed). With [selectIt] the Smart theme is shown
     * at once; when it goes away while shown, the default theme takes over.
     */
    fun setSmart(p: Palette?, selectIt: Boolean) {
        smart = p
        val sp = prefs
        if (sp != null) {
            if (p == null) sp.edit().remove("smart").apply()
            else sp.edit().putString("smart", listOf(p.bg, p.card, p.card2, p.tx, p.mut, p.a, p.b, if (p.dark) 1 else 0).joinToString(",")).apply()
        }
        when {
            p != null && (selectIt || selectedId == SMART_ID) -> select(SMART_ID)
            p == null && selectedId == SMART_ID -> select(DEFAULT_ID)
        }
    }

    private fun loadSmart(sp: SharedPreferences): Palette? = try {
        val v = sp.getString("smart", null)?.split(",")?.map { it.trim().toInt() }
        if (v == null || v.size != 8) null
        else Palette(SMART_ID, "Smart", v[0], v[1], v[2], v[3], v[4], v[5], v[6], v[7] == 1)
    } catch (e: Exception) { null }

    private fun dispatch() {
        val p = current
        for (l in listeners) l(p)
    }
}
