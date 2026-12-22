package com.ajkvpn.kh

import com.ajkvpn.kh.ui.FlagText
import android.app.Dialog
import android.graphics.Color
import android.graphics.Typeface
import android.view.Gravity
import android.view.ViewGroup
import android.view.Window
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.ajkvpn.kh.ui.Themes
import com.ajkvpn.kh.ui.Ui
import com.ajkvpn.kh.ui.dp
import com.ajkvpn.kh.ui.dpi

/**
 * Themed, centered confirm dialog: round icon badge, title, message, Cancel + action button.
 * [danger] = red badge and red action button (delete). [onConfirm] runs on the UI thread.
 */
fun confirmDialog(
    activity: AppCompatActivity,
    title: String,
    message: String,
    confirmLabel: String = "Delete",
    danger: Boolean = true,
    icon: Int = R.drawable.ic_trash,
    onConfirm: () -> Unit
) {
    val ctx = activity
    val p = Themes.current
    val accent = if (danger) Ui.BAD else p.a

    val card = LinearLayout(ctx)
    card.orientation = LinearLayout.VERTICAL
    card.gravity = Gravity.CENTER_HORIZONTAL
    card.setPadding(ctx.dpi(22), ctx.dpi(26), ctx.dpi(22), ctx.dpi(20))
    card.background = Ui.rrect(p.card, ctx.dp(26))

    // soft round badge with the icon
    val badge = FrameLayout(ctx)
    badge.background = Ui.oval(Ui.alpha(accent, .16f))
    val ring = FrameLayout(ctx)
    ring.background = Ui.oval(Ui.alpha(accent, .22f))
    val img = ImageView(ctx)
    img.setImageResource(icon)
    img.setColorFilter(accent)
    ring.addView(img, FrameLayout.LayoutParams(ctx.dpi(26), ctx.dpi(26), Gravity.CENTER))
    badge.addView(ring, FrameLayout.LayoutParams(ctx.dpi(54), ctx.dpi(54), Gravity.CENTER))
    card.addView(badge, LinearLayout.LayoutParams(ctx.dpi(74), ctx.dpi(74)))

    val t = TextView(ctx)
    FlagText.set(t, L10n.t(title)); t.textSize = 18.5f; t.typeface = Typeface.DEFAULT_BOLD
    t.gravity = Gravity.CENTER; t.setTextColor(p.tx)
    card.addView(t, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        .apply { topMargin = ctx.dpi(14) })

    val m = TextView(ctx)
    FlagText.set(m, L10n.t(message)); m.textSize = 13.5f
    m.gravity = Gravity.CENTER; m.setTextColor(p.mut)
    m.setLineSpacing(0f, 1.15f)
    card.addView(m, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        .apply { topMargin = ctx.dpi(8) })

    fun button(label: String): TextView {
        val b = com.ajkvpn.kh.ui.FitTextView(ctx)
        b.text = label; b.textSize = 14.5f; b.typeface = Typeface.DEFAULT_BOLD
        b.gravity = Gravity.CENTER
        b.setPadding(ctx.dpi(14), ctx.dpi(13), ctx.dpi(14), ctx.dpi(13))
        b.isClickable = true; b.isFocusable = true
        return b
    }
    val cancel = button(L10n.t("Cancel"))
    cancel.setTextColor(p.tx)
    cancel.background = Ui.ripple(Ui.alpha(p.tx, .12f), ctx.dp(14), Ui.rrect(p.card2, ctx.dp(14)))
    val ok = button(L10n.t(confirmLabel))
    ok.setTextColor(if (danger) Color.WHITE else Themes.onAccent(p))
    val okBg = if (danger) Ui.grad(Ui.BAD, 0xFFFF3D5E.toInt(), ctx.dp(14)) else Ui.grad(p.a, p.b, ctx.dp(14))
    ok.background = Ui.ripple(Ui.alpha(Color.WHITE, .25f), ctx.dp(14), okBg)

    val row = LinearLayout(ctx)
    row.orientation = LinearLayout.HORIZONTAL
    row.addView(cancel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
    row.addView(ok, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f).apply { marginStart = ctx.dpi(10) })
    card.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        .apply { topMargin = ctx.dpi(22) })

    val dialog = Dialog(ctx)
    dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
    val wrap = FrameLayout(ctx)
    wrap.setPadding(ctx.dpi(24), 0, ctx.dpi(24), 0)
    wrap.addView(card, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
    for (v in listOf(t, m, cancel, ok)) L10n.style(v)
    dialog.setContentView(wrap)
    dialog.window?.apply {
        setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        setDimAmount(0.6f)
        addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
    }
    cancel.setOnClickListener { dialog.dismiss() }
    ok.setOnClickListener { dialog.dismiss(); onConfirm() }

    // gentle pop-in
    card.scaleX = .92f; card.scaleY = .92f; card.alpha = 0f
    dialog.show()
    card.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(160).start()
}
