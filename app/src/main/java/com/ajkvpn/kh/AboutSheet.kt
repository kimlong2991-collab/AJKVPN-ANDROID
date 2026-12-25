package com.ajkvpn.kh

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.ajkvpn.kh.ui.Ui
import com.ajkvpn.kh.ui.dp
import com.ajkvpn.kh.ui.dpi

private fun lp(w: Int = ViewGroup.LayoutParams.MATCH_PARENT, h: Int = ViewGroup.LayoutParams.WRAP_CONTENT) = LinearLayout.LayoutParams(w, h)

/** About the app: description, Website, Telegram channel and the developer docs for subscriptions. */
class AboutSheet(private val activity: AppCompatActivity) {
    fun show() {
        val ctx = activity
        val root = LinearLayout(ctx)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(ctx.dpi(18), ctx.dpi(20), ctx.dpi(18), ctx.dpi(22))

        fun text(t: String, size: Float, tag: String, bold: Boolean = false) = TextView(ctx).also {
            it.text = t; it.textSize = size; it.tag = tag
            if (bold) it.typeface = Typeface.DEFAULT_BOLD
        }
        root.addView(text("AJK VPN", 20f, "tx", true))
        root.addView(text(L10n.f("Version %s", BuildConfig.VERSION_NAME), 12f, "mut"), lp().apply { bottomMargin = ctx.dpi(14) })
        root.addView(text(
            L10n.t("AJK VPN is a fast, clean and private VPN built on the AJK protocol. It tunnels your whole device through your own " +
            "AJK server over WebSocket, XHTTP or DNS transports, with optional TLS, HTTP proxy and payload.\n\n" +
            "• One tap connect, live server switching and latency tests\n" +
            "• Import servers from ajk:// links, the clipboard or a subscription URL\n" +
            "• Groups to keep servers organised, 13 themes\n" +
            "• Locked links with an expiry date and device (HWID) binding\n" +
            "• No ads and no analytics or tracking SDKs; secrets are encrypted on your device"),
            14f, "tx").also { it.setLineSpacing(0f, 1.15f) }, lp().apply { bottomMargin = ctx.dpi(16) })

        fun row(label: String, sub: String, onClick: () -> Unit) {
            val r = LinearLayout(ctx)
            r.orientation = LinearLayout.HORIZONTAL
            r.gravity = Gravity.CENTER_VERTICAL
            r.tag = "row"
            r.isClickable = true; r.isFocusable = true
            r.setPadding(ctx.dpi(14), ctx.dpi(12), ctx.dpi(14), ctx.dpi(12))
            val col = LinearLayout(ctx)
            col.orientation = LinearLayout.VERTICAL
            col.addView(text(L10n.t(label), 15f, "tx", true))
            col.addView(text(L10n.t(sub), 12f, "mut"))
            r.addView(col, lp(0).apply { weight = 1f })
            r.addView(text("›", 20f, "mut"))
            r.setOnClickListener { onClick() }
            root.addView(r, lp().apply { bottomMargin = ctx.dpi(8) })
        }
        fun open(url: String) {
            try { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
            catch (e: Exception) { Toast.makeText(ctx, L10n.t("Cannot open link"), Toast.LENGTH_SHORT).show() }
        }
        val site = BuildConfig.WEBSITE_URL.trim()
        val tg = BuildConfig.TELEGRAM_URL.trim()
        fun shortUrl(u: String) = u.removePrefix("https://").removePrefix("http://").trimEnd('/')
        fun openOrHint(url: String, what: String) {
            if (url.isEmpty()) Toast.makeText(ctx, L10n.f("%s link is not set yet", L10n.t(what)), Toast.LENGTH_SHORT).show() else open(url)
        }

        // ---- Telegram: big brand-blue card button
        run {
            val r = ctx.dp(18)
            val card = LinearLayout(ctx)
            card.orientation = LinearLayout.HORIZONTAL
            card.gravity = Gravity.CENTER_VERTICAL
            card.isClickable = true; card.isFocusable = true
            card.setPadding(ctx.dpi(16), ctx.dpi(16), ctx.dpi(16), ctx.dpi(16))
            card.background = Ui.ripple(Ui.alpha(Color.WHITE, .25f), r, Ui.grad(0xFF2AABEE.toInt(), 0xFF1E88D6.toInt(), r))
            card.elevation = ctx.dp(4)

            val badge = FrameLayout(ctx)
            badge.background = Ui.oval(Ui.alpha(Color.WHITE, .22f))
            val ic = ImageView(ctx)
            ic.setImageResource(R.drawable.ic_telegram)
            badge.addView(ic, FrameLayout.LayoutParams(ctx.dpi(26), ctx.dpi(26), Gravity.CENTER))
            card.addView(badge, lp(ctx.dpi(48), ctx.dpi(48)))

            val col = LinearLayout(ctx)
            col.orientation = LinearLayout.VERTICAL
            val t1 = TextView(ctx); t1.text = L10n.t("Join us on Telegram channel"); t1.textSize = 15.5f
            t1.typeface = Typeface.DEFAULT_BOLD; t1.setTextColor(Color.WHITE)
            val t2 = TextView(ctx); t2.text = if (tg.isNotEmpty()) shortUrl(tg) else L10n.t("News, updates and support"); t2.textSize = 12f
            t2.setTextColor(Ui.alpha(Color.WHITE, .85f)); t2.maxLines = 1
            t2.ellipsize = android.text.TextUtils.TruncateAt.END
            col.addView(t1); col.addView(t2, lp().apply { topMargin = ctx.dpi(1) })
            card.addView(col, lp(0).apply { weight = 1f; marginStart = ctx.dpi(14) })

            val go = TextView(ctx); go.text = "›"; go.textSize = 26f; go.setTextColor(Color.WHITE)
            card.addView(go)
            card.setOnClickListener { openOrHint(tg, "Telegram") }
            root.addView(card, lp().apply { bottomMargin = ctx.dpi(10) })
        }

        // ---- Website: themed card button with a gradient badge
        run {
            val card = LinearLayout(ctx)
            card.orientation = LinearLayout.HORIZONTAL
            card.gravity = Gravity.CENTER_VERTICAL
            card.tag = "row"                                          // themed rounded surface
            card.isClickable = true; card.isFocusable = true
            card.setPadding(ctx.dpi(16), ctx.dpi(14), ctx.dpi(16), ctx.dpi(14))

            val badge = FrameLayout(ctx)
            badge.tag = "logo"                                        // themed gradient square
            val ic = ImageView(ctx)
            ic.setImageResource(R.drawable.ic_globe)
            badge.addView(ic, FrameLayout.LayoutParams(ctx.dpi(24), ctx.dpi(24), Gravity.CENTER))
            card.addView(badge, lp(ctx.dpi(48), ctx.dpi(48)))

            val col = LinearLayout(ctx)
            col.orientation = LinearLayout.VERTICAL
            col.addView(text(L10n.t("Website"), 15.5f, "tx", true))
            col.addView(text(if (site.isNotEmpty()) shortUrl(site) else L10n.t("Visit our website"), 12f, "mut").also {
                it.maxLines = 1; it.ellipsize = android.text.TextUtils.TruncateAt.END
            }, lp().apply { topMargin = ctx.dpi(1) })
            card.addView(col, lp(0).apply { weight = 1f; marginStart = ctx.dpi(14) })
            card.addView(text("›", 26f, "mut"))
            card.setOnClickListener { openOrHint(site, "Website") }
            root.addView(card, lp().apply { bottomMargin = ctx.dpi(8) })
        }
        row("EZ Tunnel", "Contains EZ Tunnel (AGPL-3.0). Its source code is here.") { open("https://github.com/B3hnamR/EZTunnel/tree/v0.17.0") }
        row("Privacy Policy", "How AJK VPN handles your data") { openUrlSafely(ctx, BuildConfig.PRIVACY_URL) }
        row("Data & security", "What is sent to servers, encryption, kill switch") { DataSecuritySheet(activity).show() }
        row("VPN data disclosure", "Read the notice shown before the first connection") {
            DisclosureSheet(activity) { Store.giveConsent(); Toast.makeText(ctx, L10n.t("Saved"), Toast.LENGTH_SHORT).show() }.show()
        }
        val mail = BuildConfig.SUPPORT_EMAIL.trim()
        row("Contact & support", if (mail.isNotEmpty()) mail else if (tg.isNotEmpty()) shortUrl(tg) else L10n.t("Telegram channel")) {
            if (mail.isNotEmpty()) open("mailto:$mail") else openOrHint(tg, "Telegram")
        }
        row("Developer docs", "Own PHP script, HWID limit, expiry, expired text, lock encryption") { DocsSheet(ctx).show() }

        root.addView(text("Flag icons: Twemoji © Twitter and contributors (CC-BY 4.0)", 10.5f, "mut"), lp().apply { topMargin = ctx.dpi(4) })

        val close = text(L10n.t("Close"), 14f, "ghost", true)
        close.gravity = Gravity.CENTER
        close.setPadding(0, ctx.dpi(12), 0, ctx.dpi(12))
        close.isClickable = true; close.isFocusable = true
        root.addView(close, lp().apply { topMargin = ctx.dpi(10) })

        val sv = ScrollView(ctx)
        sv.addView(root)
        val sheet = ThemedSheet(activity, sv)
        close.setOnClickListener { sheet.dismiss() }
        sheet.show()
    }
}

/** Developer documentation for subscription URLs. */
class DocsSheet(private val activity: AppCompatActivity) {
    fun show() {
        val ctx = activity
        val root = LinearLayout(ctx)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(ctx.dpi(18), ctx.dpi(20), ctx.dpi(18), ctx.dpi(22))
        val title = TextView(ctx)
        title.text = L10n.t("Subscription docs"); title.textSize = 17.5f; title.typeface = Typeface.DEFAULT_BOLD; title.tag = "tx"
        root.addView(title, lp().apply { bottomMargin = ctx.dpi(12) })

        val doc = TextView(ctx)
        doc.tag = "tx"; doc.textSize = 12.5f; doc.typeface = Typeface.MONOSPACE
        doc.setTextIsSelectable(true)
        doc.setLineSpacing(0f, 1.1f)
        val docText = docText(ctx)
        doc.text = docText
        root.addView(doc, lp())

        val btns = LinearLayout(ctx)
        btns.orientation = LinearLayout.HORIZONTAL
        fun button(label: String, tag: String, first: Boolean): TextView {
            val t = com.ajkvpn.kh.ui.FitTextView(ctx)
            t.text = label; t.gravity = Gravity.CENTER; t.textSize = 14f; t.typeface = Typeface.DEFAULT_BOLD; t.tag = tag
            t.setPadding(0, ctx.dpi(12), 0, ctx.dpi(12)); t.isClickable = true; t.isFocusable = true
            btns.addView(t, lp(0).apply { weight = 1f; if (!first) marginStart = ctx.dpi(10) })
            return t
        }
        val close = button(L10n.t("Close"), "ghost", true)
        val copy = button(L10n.t("Copy"), "btn", false)
        root.addView(btns, lp().apply { topMargin = ctx.dpi(16) })

        val sv = ScrollView(ctx)
        sv.addView(root)
        val sheet = ThemedSheet(activity, sv)
        close.setOnClickListener { sheet.dismiss() }
        copy.setOnClickListener {
            ctx.copyToClipboard("subscription docs", docText)
            Toast.makeText(ctx, L10n.t("Copied"), Toast.LENGTH_SHORT).show()
        }
        sheet.show()
    }
}

/** The developer docs (with the PHP example) are a text file in assets/subscription_docs.txt. */
private fun docText(ctx: Context): String = try {
    ctx.assets.open("subscription_docs.txt").bufferedReader(Charsets.UTF_8).use { it.readText() }
} catch (e: Exception) {
    L10n.t("Subscription docs are not available.")
}
