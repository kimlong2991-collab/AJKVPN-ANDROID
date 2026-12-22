package com.ajkvpn.kh

import android.content.Context
import android.graphics.Typeface
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import java.util.Locale

/**
 * App language (English / Khmer), picked in the menu.
 *
 * The English text is the key: `L10n.t("Save")`. The Khmer words are in KhmerStrings.kt; a text without a translation
 * is shown in English. Error texts stay English inside the app (the logic matches on them) and are translated only
 * when shown, with [msg].
 */
object L10n {
    const val EN = "en"
    const val KM = "km"
    private const val PREFS = "ajkvpn_ui"
    private const val KEY = "lang"

    @Volatile var lang: String = EN
        private set
    val isKm: Boolean get() = lang == KM

    private var appCtx: Context? = null
    private var fontLoaded = false
    private var regular: Typeface? = null
    private var bold: Typeface? = null

    /** First start: follows the phone's language. Afterwards the choice made in the menu. */
    fun init(ctx: Context) {
        appCtx = ctx.applicationContext
        val saved = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)
        lang = saved ?: if (Locale.getDefault().language == KM) KM else EN
    }

    fun select(ctx: Context, code: String) {
        lang = code
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, code).apply()
    }

    fun t(en: String): String = if (isKm) KhmerStrings.map[en] ?: en else en

    /** Theme names have their own table: "Light" is also the QR scanner's torch button. */
    fun theme(name: String): String = if (isKm) KhmerStrings.themes[name] ?: name else name

    /** Text with values: the key holds %s / %d placeholders. */
    fun f(en: String, vararg args: Any): String = String.format(Locale.US, t(en), *args)

    fun servers(n: Int): String = if (n == 1) t("1 server") else f("%d servers", n)

    // ------------------------------------------------------------------ dates
    private val enMonths = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")
    private val kmMonths = listOf("មករា", "កុម្ភៈ", "មីនា", "មេសា", "ឧសភា", "មិថុនា", "កក្កដា", "សីហា", "កញ្ញា", "តុលា", "វិច្ឆិកា", "ធ្នូ")
    private val dateRe = Regex("""\b(\d{1,2}) (Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec)\b""")

    /** "12 Dec 2026" / "12 Dec 14:05" with the month in the app language. */
    fun date(s: String): String =
        if (!isKm) s else dateRe.replace(s) { it.groupValues[1] + " " + kmMonths[enMonths.indexOf(it.groupValues[2])] }

    // ------------------------------------------------------------------ messages built elsewhere in the app
    private val patterns: List<Pair<Regex, (MatchResult) -> String>> = listOf(
        Regex("""^(\d+) servers imported$""") to { m -> f("%d servers imported", m.groupValues[1].toInt()) },
        Regex("""^expires (.+)$""") to { m -> f("expires %s", date(m.groupValues[1])) },
        Regex("""^in (\d+) days$""") to { m -> f("in %d days", m.groupValues[1].toInt()) },
        Regex("""^(\d+) days ago$""") to { m -> f("%d days ago", m.groupValues[1].toInt()) },
        Regex("""^Server says: (.+)$""") to { m -> f("Server says: %s", msg(m.groupValues[1])) },
        Regex("""^Server answered (\d+)$""") to { m -> f("Server answered %s", m.groupValues[1]) },
        Regex("""^Could not create VPN interface: (.+)$""") to { m -> f("Could not create VPN interface: %s", m.groupValues[1]) },
        Regex("""^(.+): (Subscription expired.*)$""") to { m -> m.groupValues[1] + ": " + msg(m.groupValues[2]) },
        Regex("""^(.+?) \((.+)\)$""") to { m -> t(m.groupValues[1]) + " (" + msg(m.groupValues[2]) + ")" }
    )

    /** Translates a finished English message, piece by piece; unknown pieces (technical details) stay as they are. */
    fun msg(s: String): String {
        if (!isKm || s.isEmpty()) return s
        KhmerStrings.map[s]?.let { return it }
        if (s.contains(" · ")) return s.split(" · ").joinToString(" · ") { msg(it) }
        for ((re, out) in patterns) re.find(s)?.let { return out(it) }
        return date(s)
    }

    // ------------------------------------------------------------------ views
    /** Translates the fixed texts of a freshly inflated layout. Call it BEFORE any user data is put into the views. */
    fun views(v: View) {
        if (isKm) {
            v.contentDescription?.let { v.contentDescription = t(it.toString()) }
            if (v is EditText) {
                v.hint?.let { v.hint = t(it.toString()) }
            } else if (v is TextView && v.text.isNotEmpty()) {
                v.text = t(v.text.toString())
            }
            style(v)
        }
        if (v is ViewGroup) for (i in 0 until v.childCount) views(v.getChildAt(i))
    }

    /**
     * Khmer typography: letter spacing would pull the vowels and subscripts away from their consonants, so it is off.
     * If the app carries a Khmer font (assets/fonts/khmer.ttf) it is used; otherwise the phone's Noto Sans Khmer.
     */
    fun style(v: View) {
        if (v !is TextView) return
        if (isKm) v.letterSpacing = 0f
        if (com.ajkvpn.kh.ui.NightLook.font(v) || !isKm) return      // the AnajakVPN theme has its own font
        if (v.typeface == Typeface.MONOSPACE) return
        loadFont()
        val r = regular ?: return
        val isBold = v.typeface?.isBold == true
        v.typeface = if (isBold) bold ?: Typeface.create(r, Typeface.BOLD) else r
    }

    private fun loadFont() {
        if (fontLoaded) return
        fontLoaded = true
        val assets = appCtx?.assets ?: return
        fun load(name: String): Typeface? = try { Typeface.createFromAsset(assets, "fonts/$name") } catch (e: Exception) { null }
        regular = load("khmer.ttf")
        bold = load("khmer_bold.ttf")
    }
}
