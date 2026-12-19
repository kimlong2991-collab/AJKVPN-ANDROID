package com.ajkvpn.kh.ui

import android.content.Context
import android.graphics.Outline
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.ajkvpn.kh.L10n
import com.ajkvpn.kh.R
import com.ajkvpn.kh.ThemedSheet

/** One language the app offers: its flag and its own name. */
private class Lang(val code: String, val flag: Int, val title: String)

private val LANGS = listOf(
    Lang(L10n.KM, R.drawable.flag_kh, "ខ្មែរ"),
    Lang(L10n.EN, R.drawable.flag_en, "English")
)

private fun flagView(ctx: Context, res: Int, radius: Float): ImageView {
    val v = ImageView(ctx)
    v.setImageResource(res)
    v.scaleType = ImageView.ScaleType.FIT_XY
    v.outlineProvider = object : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) {
            outline.setRoundRect(0, 0, view.width, view.height, radius)
        }
    }
    v.clipToOutline = true
    return v
}

/** Menu row: only the current language (flag + name). A tap opens [LanguageSheet]. */
class LangRow(ctx: Context) : LinearLayout(ctx), Skinnable {
    private val box = FrameLayout(ctx)
    private val name = TextView(ctx)
    private val arrow = TextView(ctx)
    private var pal: Palette = Themes.current

    init {
        val cur = LANGS.first { it.code == L10n.lang }
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(ctx.dpi(10), ctx.dpi(9), ctx.dpi(12), ctx.dpi(9))
        isClickable = true
        isFocusable = true
        box.addView(flagView(ctx, cur.flag, ctx.dp(3)), FrameLayout.LayoutParams(ctx.dpi(21), ctx.dpi(14), Gravity.CENTER))
        addView(box, LayoutParams(ctx.dpi(34), ctx.dpi(34)))
        name.text = cur.title
        name.textSize = 14.5f
        addView(name, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = ctx.dpi(14) })
        arrow.text = "›"
        arrow.textSize = 20f
        addView(arrow)
        paint()
    }

    override fun skin(p: Palette) {
        pal = p
        paint()
    }

    override fun setPressed(pressed: Boolean) {
        super.setPressed(pressed)
        paint()
    }

    private fun paint() {
        background = if (isPressed) Ui.rrect(pal.card2, context.dp(14)) else null
        box.background = Ui.rrect(pal.card2, context.dp(11))
        name.setTextColor(pal.tx)
        arrow.setTextColor(pal.mut)
    }
}

/** A choice in the language sheet: flag and name; the chosen one is softly tinted and ticked. No borders. */
private class LangChoice(ctx: Context, lang: Lang) : LinearLayout(ctx), Skinnable {
    private val on = lang.code == L10n.lang
    private val title = TextView(ctx)
    private val dot = CheckDot(ctx)

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = ctx.dpi(50)
        setPadding(ctx.dpi(14), ctx.dpi(8), ctx.dpi(14), ctx.dpi(8))
        isClickable = true
        isFocusable = true
        isSelected = on
        addView(flagView(ctx, lang.flag, ctx.dp(4)), LayoutParams(ctx.dpi(30), ctx.dpi(20)))
        title.text = lang.title
        title.textSize = 14.5f
        if (on) title.typeface = Typeface.DEFAULT_BOLD
        addView(title, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = ctx.dpi(14) })
        addView(dot, LayoutParams(ctx.dpi(20), ctx.dpi(20)))
        dot.put(on, false)
        dot.visibility = if (on) View.VISIBLE else View.INVISIBLE      // no empty ring on the other one
        skin(Themes.current)
    }

    override fun skin(p: Palette) {
        val r = context.dp(12)
        val fill = if (on) Ui.grad(Ui.alpha(p.a, .16f), Ui.alpha(p.b, .09f), r) else null
        background = Ui.ripple(Ui.alpha(p.tx, .08f), r, fill)
        title.setTextColor(p.tx)
    }
}

/** Bottom sheet to choose the app language. */
class LanguageSheet(private val activity: AppCompatActivity, private val onPick: (String) -> Unit) {
    fun show() {
        val ctx = activity
        val root = LinearLayout(ctx)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(ctx.dpi(16), ctx.dpi(18), ctx.dpi(16), ctx.dpi(20))
        val heading = TextView(ctx)
        heading.text = L10n.t("Language")
        heading.textSize = 16f
        heading.typeface = Typeface.DEFAULT_BOLD
        heading.tag = "tx"
        heading.setPadding(ctx.dpi(4), 0, 0, 0)
        root.addView(heading)

        val group = LinearLayout(ctx)                // both choices sit in one rounded surface
        group.orientation = LinearLayout.VERTICAL
        group.tag = "row"
        group.setPadding(ctx.dpi(4), ctx.dpi(4), ctx.dpi(4), ctx.dpi(4))
        root.addView(group, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = ctx.dpi(14) })

        val sheet = ThemedSheet(activity, root)
        for (lang in LANGS) {
            val row = LangChoice(ctx, lang)
            row.setOnClickListener {
                sheet.dismiss()
                if (lang.code != L10n.lang) onPick(lang.code)
            }
            group.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        sheet.show()
    }
}
