package com.ajkvpn.kh

import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.ajkvpn.kh.ui.dpi

private fun dlp(w: Int = ViewGroup.LayoutParams.MATCH_PARENT, h: Int = ViewGroup.LayoutParams.WRAP_CONTENT) = LinearLayout.LayoutParams(w, h)

/** Opens a web page in the browser; shows a short message when no browser can handle it. */
fun openUrlSafely(ctx: Context, url: String) {
    if (url.isBlank()) {
        Toast.makeText(ctx, L10n.t("Link is not set"), Toast.LENGTH_SHORT).show()
        return
    }
    try {
        ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    } catch (e: Exception) {
        Toast.makeText(ctx, L10n.t("Cannot open link"), Toast.LENGTH_SHORT).show()
    }
}

/** Heading + body pairs shown by both sheets below. */
private fun addSections(ctx: Context, root: LinearLayout, sections: List<Pair<String, String>>) {
    for ((h, body) in sections) {
        val th = TextView(ctx)
        th.text = L10n.t(h); th.textSize = 14.5f; th.typeface = Typeface.DEFAULT_BOLD; th.tag = "tx"
        root.addView(th, dlp().apply { topMargin = ctx.dpi(12) })
        val tb = TextView(ctx)
        tb.text = L10n.t(body); tb.textSize = 13.5f; tb.tag = "mut"
        tb.setLineSpacing(0f, 1.15f)
        root.addView(tb, dlp().apply { topMargin = ctx.dpi(3) })
    }
}

private fun sheetButton(ctx: Context, parent: LinearLayout, label: String, tag: String, first: Boolean, w8: Float = 1f): TextView {
    val t = com.ajkvpn.kh.ui.FitTextView(ctx)
    t.text = label; t.gravity = Gravity.CENTER; t.textSize = 14f; t.typeface = Typeface.DEFAULT_BOLD; t.tag = tag
    t.setPadding(ctx.dpi(8), ctx.dpi(13), ctx.dpi(8), ctx.dpi(13)); t.isClickable = true; t.isFocusable = true
    if (parent.orientation == LinearLayout.VERTICAL) parent.addView(t, dlp())
    else parent.addView(t, dlp(0).apply { this.weight = w8; if (!first) marginStart = ctx.dpi(10) })
    return t
}

/**
 * Prominent disclosure + consent, shown once before the first VPN connection (and again only if
 * [Store.CONSENT_VERSION] is raised because the disclosure changed in a material way).
 * Short on purpose: what is used, sent and seen fits on the screen together with the two buttons; "View all" opens the full text
 * in the same place. The buttons stay below the text, only the text scrolls. Nothing is connected until the user taps "I agree".
 * Closing the sheet (✕ / Back) = no consent.
 */
class DisclosureSheet(private val activity: AppCompatActivity, private val onAccept: () -> Unit) {
    fun show() {
        val ctx = activity
        val root = LinearLayout(ctx)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(ctx.dpi(18), ctx.dpi(20), ctx.dpi(18), ctx.dpi(18))

        val title = TextView(ctx)
        title.text = L10n.t("Before you connect"); title.textSize = 19f; title.typeface = Typeface.DEFAULT_BOLD; title.tag = "tx"
        root.addView(title, dlp().apply { marginEnd = ctx.dpi(40) })

        val short = LinearLayout(ctx)
        short.orientation = LinearLayout.VERTICAL
        for (line in listOf(
            "• AJK VPN uses Android's VPN service to send the internet traffic of all your apps to the server you choose.",
            "• That server's operator can see the addresses you open, your DNS lookups and your IP. It also gets your device ID and device name.",
            "• No ads, no tracking, no logs uploaded.")) {
            val tv = TextView(ctx)
            tv.text = L10n.t(line); tv.textSize = 14f; tv.tag = "mut"
            tv.setLineSpacing(0f, 1.15f)
            short.addView(tv, dlp().apply { topMargin = ctx.dpi(8) })
        }

        val full = LinearLayout(ctx)
        full.orientation = LinearLayout.VERTICAL
        full.visibility = View.GONE
        addSections(ctx, full, listOf(
            "Why AJK VPN needs the VPN permission" to
                "AJK VPN is a VPN app. To protect and route your connection it uses Android's VPN service, which lets the app " +
                "create a device-wide network tunnel. Android will show its own VPN permission prompt next.",
            "Your traffic goes to the VPN server you choose" to
                "While connected, the internet traffic of all apps on this device (except AJK VPN itself) is sent through an " +
                "encrypted AJK tunnel to the server in your list. The operator of that server (your VPN provider, who may not be " +
                "us) can see which addresses and ports you connect to and your DNS lookups, can see your public IP address, and can " +
                "see the content of any connection that is not itself encrypted (for example plain http:// sites).",
            "What is sent to the VPN server" to
                "• the destination address and port of every connection and DNS request\n" +
                "• a random device ID (HWID, shown in the menu) and your device name (manufacturer, model, \"Android\")\n" +
                "• your device's local network IP address\n" +
                "• your connection timing and data volume (inherent to a VPN)\n" +
                "If you add a subscription URL, the app also contacts that address and sends the device ID, a public key, the " +
                "Android and app version and the device model.",
            "Diagnostics" to
                "AJK VPN has no analytics, advertising or crash-reporting service and does not upload logs. If the app " +
                "crashes, an error report is kept on your device only and shown to you so you can choose to share it.",
            "How to disconnect" to
                "Tap the power button in the app, or tap Disconnect in the VPN notification, or turn the VPN off in Android " +
                "Settings > Network & internet > VPN. You can also read the full Privacy Policy any time under Menu > About."
        ))

        val link = TextView(ctx)
        link.text = L10n.t("Read the full Privacy Policy"); link.textSize = 14f; link.typeface = Typeface.DEFAULT_BOLD; link.tag = "tx"
        link.paintFlags = link.paintFlags or android.graphics.Paint.UNDERLINE_TEXT_FLAG
        link.setPadding(0, ctx.dpi(12), 0, ctx.dpi(6)); link.isClickable = true; link.isFocusable = true
        link.setOnClickListener { openUrlSafely(ctx, BuildConfig.PRIVACY_URL) }
        full.addView(link, dlp())

        val texts = LinearLayout(ctx)
        texts.orientation = LinearLayout.VERTICAL
        texts.addView(short, dlp())
        texts.addView(full, dlp())
        val sv = ScrollView(ctx)
        sv.addView(texts)
        // Weight 1 with wrap_content: as high as the text, and when the screen is too small only the text gets less room, never the buttons.
        root.addView(sv, dlp().apply { weight = 1f })

        val btns = LinearLayout(ctx)
        btns.orientation = LinearLayout.HORIZONTAL
        val all = sheetButton(ctx, btns, L10n.t("View all"), "ghost", true)
        val agree = sheetButton(ctx, btns, L10n.t("I agree"), "btn", false, 1.4f)
        root.addView(btns, dlp().apply { topMargin = ctx.dpi(16) })

        val sheet = ThemedSheet(activity, root)
        all.setOnClickListener {
            val open = full.visibility != View.VISIBLE
            full.visibility = if (open) View.VISIBLE else View.GONE
            short.visibility = if (open) View.GONE else View.VISIBLE
            all.text = L10n.t(if (open) "Show less" else "View all")
            sv.scrollTo(0, 0)
        }
        agree.setOnClickListener {
            sheet.dismiss()
            onAccept()
        }
        sheet.show()
    }
}

/** Plain-language data & security summary (works offline) with links to the privacy policy and Android VPN settings. */
class DataSecuritySheet(private val activity: AppCompatActivity) {
    fun show() {
        val ctx = activity
        val root = LinearLayout(ctx)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(ctx.dpi(18), ctx.dpi(20), ctx.dpi(18), ctx.dpi(22))
        val title = TextView(ctx)
        title.text = L10n.t("Data & security"); title.textSize = 19f; title.typeface = Typeface.DEFAULT_BOLD; title.tag = "tx"
        root.addView(title, dlp().apply { marginEnd = ctx.dpi(40) })

        addSections(ctx, root, listOf(
            "What stays on your device" to
                "Your server list, subscriptions, settings and this device's keys. Server secrets, subscription links and the " +
                "device private key are encrypted with a key in the Android Keystore (Android 6+). Nothing is backed up to the cloud.",
            "What leaves your device" to
                "Only traffic you send while connected (to your chosen VPN server) and the subscription requests you set up. " +
                "See \"Before you connect\" for the exact list. AJK VPN has no ads, analytics or tracking SDKs.",
            "Encryption" to
                "Traffic to the server is protected with the AJK protocol (ChaCha20-Poly1305). With security \"TLS\" the connection " +
                "also uses TLS with normal certificate and host-name checks. \"Allow self-signed certificate\" pins the certificate " +
                "seen on first use; a changed certificate is refused. Subscription URLs must be https://.",
            "IPv6 and DNS" to
                "IPv6 is blocked inside the VPN (no leaks; apps use IPv4). DNS requests go through the tunnel. If you switch the DNS " +
                "option off in Settings, Android picks the DNS server itself.",
            "Kill switch" to
                "Use Android's Always-on VPN with \"Block connections without VPN\" for a system-level kill switch."
        ))

        val btns = LinearLayout(ctx)
        btns.orientation = LinearLayout.VERTICAL
        val policy = sheetButton(ctx, btns, L10n.t("Privacy Policy"), "btn", true)
        val vpnSettings = sheetButton(ctx, btns, L10n.t("Open Android VPN settings"), "ghost", true)
        (vpnSettings.layoutParams as LinearLayout.LayoutParams).topMargin = ctx.dpi(8)
        root.addView(btns, dlp().apply { topMargin = ctx.dpi(16) })

        val sv = ScrollView(ctx)
        sv.addView(root)
        val sheet = ThemedSheet(activity, sv)
        policy.setOnClickListener { openUrlSafely(ctx, BuildConfig.PRIVACY_URL) }
        vpnSettings.setOnClickListener {
            try { ctx.startActivity(Intent(Settings.ACTION_VPN_SETTINGS)) }
            catch (e: Exception) { Toast.makeText(ctx, L10n.t("Cannot open VPN settings"), Toast.LENGTH_SHORT).show() }
        }
        sheet.show()
    }
}
