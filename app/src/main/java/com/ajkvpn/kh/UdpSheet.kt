package com.ajkvpn.kh

import android.graphics.Typeface
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.ajkvpn.kh.core.AjkUdp
import com.ajkvpn.kh.ui.ChoiceMenu
import com.ajkvpn.kh.ui.FitTextView
import com.ajkvpn.kh.ui.Themes
import com.ajkvpn.kh.ui.Ui
import com.ajkvpn.kh.ui.dp
import com.ajkvpn.kh.ui.dpi

/** Settings > UDP transport: one card, a row per value (icon, name, value, arrow). A choice is saved at once and used from the next connect. */
class UdpSheet(private val activity: AppCompatActivity, private val onClosed: () -> Unit) {
    private class Row(
        val icon: Int, val name: String, val values: List<Int>, val get: () -> Int, val set: (Int) -> Unit,
        val label: (Int) -> String, val sub: (Int) -> String
    )

    private val rows = listOf(
        Row(R.drawable.ic_swap, "Port hopping", listOf(0, 10, 30, -1), { Store.udpHop }, { Store.udpHop = it },
            { when { it == 0 -> L10n.t("Every packet"); it < 0 -> L10n.t("Off"); else -> L10n.f("Every %d s", it) } },
            { when { it == 0 -> "Best on most networks"; it < 0 -> "One port, changed only when it stops working"; else -> "One port at a time" } }),
        mbps("Upload (Mbps)", { Store.udpUp }, { Store.udpUp = it }),
        mbps("Download (Mbps)", { Store.udpDown }, { Store.udpDown = it }),
        Row(R.drawable.ic_swap, "MTU", listOf(0, 1280, 1350, 1420, 1500), { Store.udpMtu }, { Store.udpMtu = it },
            { if (it == 0) L10n.t("Automatic") else it.toString() },
            { if (it == 0) "Finds the largest size the network takes" else "Largest packet" }),
        Row(R.drawable.ic_swap, "Receive window", listOf(0, 1, 2, 4, 8, 16, 32, 64), { Store.udpWindow }, { Store.udpWindow = it },
            { if (it == 0) L10n.t("Automatic") else "$it MB" },
            { when { it == 0 -> "16 MB, enough for 5G"; it <= 4 -> "Low: phones with little memory"; it <= 8 -> "Medium"; else -> "High: 5G and fast Wi-Fi" } }),
        Row(R.drawable.ic_swap, "Idle timeout (s)", listOf(15, 30, 60, 120), { Store.udpIdle }, { Store.udpIdle = it },
            { it.toString() }, { "Without any answer the app connects again" }),
        Row(R.drawable.ic_swap, "Path MTU discovery", listOf(1, 0), { if (Store.udpPmtud) 1 else 0 }, { Store.udpPmtud = it == 1 },
            { L10n.t(if (it == 1) "On" else "Off") },
            { if (it == 1) "Larger packets when the network takes them" else "Small packets only (1228)" }),
    )

    private fun mbps(name: String, get: () -> Int, set: (Int) -> Unit) =
        Row(R.drawable.ic_swap, name, listOf(0, 10, 20, 50, 100, 300, 1000), get, set,
            { if (it == 0) L10n.t("Automatic") else it.toString() },
            { if (it == 0) "Measures the link by itself: fast and low ping" else "Never faster than this" })

    fun show() {
        val ctx = activity
        val root = LinearLayout(ctx)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(ctx.dpi(18), ctx.dpi(20), ctx.dpi(18), ctx.dpi(20))
        fun lp(h: Int = ViewGroup.LayoutParams.WRAP_CONTENT) = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, h)

        root.addView(TextView(ctx).apply { text = L10n.t("UDP transport"); textSize = 17.5f; typeface = Typeface.DEFAULT_BOLD; tag = "tx" }, lp())
        root.addView(TextView(ctx).apply { text = L10n.t("For servers of the type UDP. Used from the next connect."); textSize = 12f; tag = "mut" },
            lp().apply { bottomMargin = ctx.dpi(12) })

        val card = LinearLayout(ctx)
        card.orientation = LinearLayout.VERTICAL
        card.tag = "row"
        val shown = ArrayList<() -> Unit>()
        // SNI: typed in, empty = from the server's link
        val sniLine = LinearLayout(ctx)
        sniLine.orientation = LinearLayout.HORIZONTAL
        sniLine.gravity = Gravity.CENTER_VERTICAL
        sniLine.minimumHeight = ctx.dpi(50)
        sniLine.setPadding(ctx.dpi(16), ctx.dpi(4), ctx.dpi(16), ctx.dpi(4))
        sniLine.addView(ImageView(ctx).apply { setImageResource(R.drawable.ic_swap); tag = "ic_a" }, LinearLayout.LayoutParams(ctx.dpi(20), ctx.dpi(20)))
        sniLine.addView(TextView(ctx).apply { text = "SNI"; textSize = 14.5f; tag = "mut" },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = ctx.dpi(14) })
        val sni = EditText(ctx).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            textSize = 14.5f
            typeface = Typeface.DEFAULT_BOLD
            tag = "tx"
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            background = null
            maxLines = 1
            hint = L10n.t("Server default")
            setHintTextColor(Ui.alpha(Themes.current.tx, .5f))
            setText(Store.udpSni)
        }
        sniLine.addView(sni, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = ctx.dpi(8) })
        card.addView(sniLine, lp())
        card.addView(View(ctx).apply { setBackgroundColor(Ui.alpha(Themes.current.tx, .08f)) }, lp(ctx.dpi(1)).apply { marginStart = ctx.dpi(50) })
        shown.add { sni.setText(Store.udpSni) }
        fun saveSni() {
            val v = sni.text.toString().trim()
            if (v != Store.udpSni && AjkUdp.sniOk(v)) { Store.udpSni = v; Store.saveUdp() }
        }
        for ((i, r) in rows.withIndex()) {
            if (i > 0) card.addView(View(ctx).apply { setBackgroundColor(Ui.alpha(Themes.current.tx, .08f)) }, lp(ctx.dpi(1)).apply { marginStart = ctx.dpi(50) })
            val line = LinearLayout(ctx)
            line.orientation = LinearLayout.HORIZONTAL
            line.gravity = Gravity.CENTER_VERTICAL
            line.minimumHeight = ctx.dpi(50)
            line.setPadding(ctx.dpi(16), ctx.dpi(8), ctx.dpi(12), ctx.dpi(8))
            line.background = Ui.ripple(Ui.alpha(Themes.current.a, .14f), ctx.dp(14))
            line.isClickable = true
            line.isFocusable = true
            line.addView(ImageView(ctx).apply { setImageResource(r.icon); tag = "ic_a" }, LinearLayout.LayoutParams(ctx.dpi(20), ctx.dpi(20)))
            line.addView(TextView(ctx).apply { text = L10n.t(r.name); textSize = 14.5f; tag = "mut" },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = ctx.dpi(14) })
            val value = TextView(ctx).apply { textSize = 14.5f; typeface = Typeface.DEFAULT_BOLD; tag = "tx"; maxLines = 1 }
            line.addView(value, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = ctx.dpi(8) })
            line.addView(ImageView(ctx).apply { setImageResource(R.drawable.ic_chevron_down); rotation = -90f; tag = "ic_mut" },
                LinearLayout.LayoutParams(ctx.dpi(16), ctx.dpi(16)).apply { marginStart = ctx.dpi(8) })
            val refresh = { value.text = r.label(r.get()) }
            refresh()
            shown.add(refresh)
            line.setOnClickListener {
                val m = ChoiceMenu(ctx, value)
                for (v in r.values) m.option(r.label(v), r.sub(v))
                m.show(r.values.indexOf(r.get())) { k -> r.set(r.values[k]); Store.saveUdp(); refresh() }
            }
            card.addView(line, lp())
        }
        card.addView(View(ctx).apply { setBackgroundColor(Ui.alpha(Themes.current.tx, .08f)) }, lp(ctx.dpi(1)))
        card.addView(TextView(ctx).apply {
            text = L10n.t("Reset changes")
            textSize = 14.5f
            typeface = Typeface.DEFAULT_BOLD
            tag = "ic_a"
            setPadding(ctx.dpi(16), ctx.dpi(14), ctx.dpi(16), ctx.dpi(14))
            isClickable = true
            isFocusable = true
            setOnClickListener { Store.resetUdp(); for (f in shown) f() }
        }, lp())

        val scroll = ScrollView(ctx)
        scroll.overScrollMode = View.OVER_SCROLL_NEVER
        scroll.addView(card)
        root.addView(scroll, lp().apply { weight = 1f })

        val done = FitTextView(ctx)
        done.text = L10n.t("Done")
        done.gravity = Gravity.CENTER
        done.textSize = 15f
        done.typeface = Typeface.DEFAULT_BOLD
        done.tag = "btn"
        done.setPadding(0, ctx.dpi(12), 0, ctx.dpi(12))
        done.isClickable = true
        done.isFocusable = true
        root.addView(done, lp().apply { topMargin = ctx.dpi(12) })

        val sheet = ThemedSheet(activity, root)
        sheet.onDismiss = { saveSni(); onClosed() }
        done.setOnClickListener {
            if (AjkUdp.sniOk(sni.text.toString().trim())) sheet.dismiss()
            else sni.error = L10n.t("SNI must be a host name like www.example.com")
        }
        sheet.show()
    }

    companion object {
        /** One line for the settings: what differs from the normal values. */
        fun summary(): String {
            val changed = Store.udpHop != 0 || Store.udpUp != 0 || Store.udpDown != 0 || Store.udpMtu != 0 || Store.udpWindow != 0 || Store.udpSni.isNotEmpty() ||
                Store.udpIdle != 30 || !Store.udpPmtud
            return if (changed) "Own values" else "Automatic · port hopping, speed, MTU"
        }
    }
}
