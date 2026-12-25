package com.ajkvpn.kh

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
import com.ajkvpn.kh.core.EzTunnel
import com.ajkvpn.kh.core.Profile
import com.ajkvpn.kh.databinding.SheetEditServerBinding
import com.ajkvpn.kh.databinding.SheetSettingsBinding
import com.ajkvpn.kh.ui.ChoiceMenu
import com.ajkvpn.kh.ui.Palette
import com.ajkvpn.kh.ui.ThemeTile
import com.ajkvpn.kh.ui.Themes
import com.ajkvpn.kh.ui.Ui
import com.ajkvpn.kh.ui.dp
import com.ajkvpn.kh.ui.dpi
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog

fun Context.clipboardText(): String? {
    return try {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = cm.primaryClip ?: return null
        if (clip.itemCount == 0) null else clip.getItemAt(0).coerceToText(this)?.toString()
    } catch (e: Exception) {
        null
    }
}

fun Context.copyToClipboard(label: String, text: String) {
    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText(label, text))
}

/** Bottom sheet with the app's rounded, themed surface; follows live theme changes while open. */
class ThemedSheet(activity: AppCompatActivity, private val content: View) {
    private val dialog = BottomSheetDialog(activity)
    private val listener: (Palette) -> Unit = { paint(it) }

    private fun paint(p: Palette) {
        closeX.setTextColor(p.mut)
        Ui.skin(content, p)
        val r = content.context.dp(26)
        content.background = if (com.ajkvpn.kh.ui.NightLook.on(p)) com.ajkvpn.kh.ui.NightLook.sheet(r, r, 0f, 0f, content.context.dp(1), 255) else Ui.corners(p.card, r, r, 0f, 0f)
    }

    private val closeX = TextView(activity)
    var closable = true                          // false = no ✕ and Back does nothing (required update)
    var onDismiss: (() -> Unit)? = null

    fun show() {
        val ctx = content.context
        // ✕ button in the corner of every sheet
        closeX.text = "✕"
        closeX.textSize = 18f
        closeX.gravity = android.view.Gravity.CENTER
        closeX.isClickable = true
        closeX.isFocusable = true
        closeX.setOnClickListener { dialog.dismiss() }
        val frame = android.widget.FrameLayout(ctx)
        frame.addView(content, android.widget.FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        frame.addView(closeX, android.widget.FrameLayout.LayoutParams(ctx.dpi(40), ctx.dpi(40),
            android.view.Gravity.TOP or android.view.Gravity.END).apply { topMargin = ctx.dpi(8); marginEnd = ctx.dpi(8) })
        dialog.setContentView(frame)
        closeX.setTextColor(Themes.current.mut)
        paint(Themes.current)
        Themes.listeners.add(listener)
        dialog.setOnDismissListener { Themes.listeners.remove(listener); onDismiss?.invoke() }
        if (!closable) {
            closeX.visibility = View.GONE
            dialog.setCancelable(false)
        }
        dialog.setCanceledOnTouchOutside(false)       // tapping the dimmed background does not close the sheet
        dialog.window?.setDimAmount(0.6f)
        if (com.ajkvpn.kh.ui.NightLook.on(Themes.current)) com.ajkvpn.kh.ui.NightLook.blurBehind(dialog.window)
        dialog.show()
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        dialog.behavior.skipCollapsed = true
        dialog.behavior.isDraggable = false          // no swipe / scroll down to close: use the ✕ or the Close / Cancel button
        dialog.behavior.isHideable = false
        dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
            ?.setBackgroundColor(Color.TRANSPARENT)
    }

    fun dismiss() = dialog.dismiss()
}

private fun lp(w: Int = ViewGroup.LayoutParams.MATCH_PARENT, h: Int = ViewGroup.LayoutParams.WRAP_CONTENT) =
    LinearLayout.LayoutParams(w, h)

/** Add / edit a server. [existing] == null means "new". */
class EditServerSheet(
    private val activity: AppCompatActivity,
    private val existing: ServerEntry?,
    private val onSaved: (ServerEntry) -> Unit
) {
    fun show() {
        val b = SheetEditServerBinding.inflate(activity.layoutInflater)
        L10n.views(b.root)
        val sheet = ThemedSheet(activity, b.root)

        // Transport (AJK / DNS / SOCKS5 / V2RAY / EZ Tunnel) + Network (AJK: WS, XHTTP; DNS: DNS, DNS2, VDNS; EZ: its transports). Saved types are unchanged.
        val ajkNets = listOf(Profile.TYPE_WS, Profile.TYPE_XHTTP, Profile.TYPE_GRPC, Profile.TYPE_HTTPUPGRADE)
        val dnsNets = listOf(Profile.TYPE_DNS, Profile.TYPE_DNS2, Profile.TYPE_VAYDNS)
        fun netsOf(transport: Int) = when (transport) { 0 -> ajkNets; 1 -> dnsNets; else -> emptyList() }
        fun curType(): String = when (b.sgType.selected) {
            2 -> Profile.TYPE_SOCKS5
            3 -> Profile.TYPE_V2RAY
            4 -> Profile.TYPE_EZ
            else -> netsOf(b.sgType.selected).getOrElse(b.sgNetwork.selected) { netsOf(b.sgType.selected).firstOrNull() ?: Profile.TYPE_WS }
        }
        fun showNetworks(transport: Int, sel: Int) {
            val ez = transport == 4
            val nets = if (ez) EzTunnel.NETS.toList() else netsOf(transport)
            b.colNetwork.visibility = if (nets.isEmpty()) View.GONE else View.VISIBLE
            if (nets.isNotEmpty()) b.sgNetwork.setItems(if (ez) EzTunnel.LABELS.toList() else if (transport == 0) listOf("WS", "XHTTP", "gRPC", "HTTPUPGRADE") else listOf("DNS", "DNS2", "VDNS"), sel)
        }
        fun selectType(t: String) {
            val transport = when {
                t in dnsNets -> 1
                t == Profile.TYPE_SOCKS5 -> 2
                t == Profile.TYPE_V2RAY -> 3
                t == Profile.TYPE_EZ -> 4
                else -> 0
            }
            b.sgType.selected = transport
            showNetworks(transport, netsOf(transport).indexOf(t).coerceAtLeast(0))
        }
        fun isDnsUi() = curType().let { it == Profile.TYPE_DNS || it == Profile.TYPE_DNS2 }
        fun isVayUi() = curType() == Profile.TYPE_VAYDNS
        fun isSocksUi() = curType() == Profile.TYPE_SOCKS5
        fun isEzUi() = b.sgType.selected == 4
        fun ezNet() = EzTunnel.NETS.getOrElse(b.sgNetwork.selected) { "wss" }
        fun isDns2Ui() = curType() == Profile.TYPE_DNS2
        val dnsTypes = listOf(Profile.DNS_TYPE_TXT, Profile.DNS_TYPE_DNSKEY, Profile.DNS_TYPE_NULL)
        fun dnsTypeAt(i: Int) = dnsTypes.getOrElse(i) { Profile.DNS_TYPE_TXT }
        fun dnsTypeIndex(t: String) = dnsTypes.indexOf(t).coerceAtLeast(0)
        val vayTypes = listOf("txt", "null", "cname", "ns", "mx", "srv", "a", "aaaa", "caa")
        fun vayTypeAt(i: Int) = vayTypes.getOrElse(i) { "txt" }
        fun vayTypeIndex(t: String) = vayTypes.indexOf(t).coerceAtLeast(0)

        b.sgType.setItems(listOf("AJK", "DNS", "SOCKS5", "V2RAY", "EZ TUNNEL"), 0)
        showNetworks(0, 0)
        // V2RAY only: protocol (vless / vmess) and network (tcp / ws / grpc / httpupgrade / xhttp), with an example link for the chosen pair
        val v2Protos = listOf("vless", "vmess")
        val v2Nets = listOf("tcp", "ws", "grpc", "httpupgrade", "xhttp")
        b.sgV2proto.setItems(listOf("VLESS", "VMESS"), 0)
        b.sgV2net.setItems(listOf("TCP", "WS", "gRPC", "HTTPUPGRADE", "XHTTP"), 0)
        fun isV2Ui() = curType() == Profile.TYPE_V2RAY
        fun v2Hint(): String {
            val proto = v2Protos.getOrElse(b.sgV2proto.selected) { "vless" }
            val net = v2Nets.getOrElse(b.sgV2net.selected) { "tcp" }
            val tls = if (b.sgSecurity.selected == 1) "tls" else "none"
            val ws = if (net == "ws") "&host=cdn.example.com&path=%2Fws" else ""
            return if (proto == "vless")
                "Example: vless://UUID@example.com:443?type=$net&security=$tls&flow=none$ws#name"
            else
                "Example: vmess://base64({\"add\":\"example.com\",\"port\":\"443\",\"id\":\"UUID\",\"aid\":\"0\",\"net\":\"$net\",\"tls\":\"${if (tls == "tls") "tls" else ""}\"})  (flow: none)"
        }
        fun v2Ui() {
            val on = isV2Ui()
            b.rowV2ray.visibility = if (on) View.VISIBLE else View.GONE
            if (on) b.tvV2rayHint.text = v2Hint()
            val net = if (on) v2Nets.getOrElse(b.sgV2net.selected) { "tcp" } else "tcp"
            val needsPath = on && net != "tcp"
            val needsHost = on && net != "tcp"
            if (on) {                                   // path/host matter for ws/grpc/httpupgrade/xhttp
                b.tvPathLabel.visibility = if (needsPath) View.VISIBLE else View.GONE
                b.etPath.visibility = if (needsPath) View.VISIBLE else View.GONE
            }
        }
        b.sgV2proto.onPick = { v2Ui() }
        b.sgV2net.onPick = { v2Ui() }
        b.sgVayType.setItems(vayTypes.map { if (it == "txt") L10n.t("TXT (default)") else it.uppercase() }, 0)
        b.sgSecurity.setItems(listOf(L10n.t("None"), "TLS"), 1)
        b.sgDnsType.setItems(listOf("TXT (default)", "DNSKEY (private)", "NULL (raw, fastest)").map { L10n.t(it) }, 0)

        fun dnsUi() {
            val vay = isVayUi()
            val dns = isDnsUi() || vay
            val dns2 = isDns2Ui()
            b.tvAddressLabel.text = L10n.t(if (vay) "Server address" else if (dns2) "Server address" else if (dns) "Resolver address" else "Address")
            b.etAddress.hint = if (vay) L10n.t("server IP (e.g. 203.0.113.10); a resolver can be set below")
                else if (dns2) L10n.t("server IP (dialled directly, e.g. 203.0.113.10)")
                else if (dns) L10n.t("DNS resolver (IP / domain, e.g. ipvps)") else "example.com"
            b.etPort.hint = if (dns) "53" else "443"
            b.rowDnsType.visibility = if (dns && !vay) View.VISIBLE else View.GONE
            b.colVay.visibility = if (vay) View.VISIBLE else View.GONE
            b.etResolver.hint = if (vay) "8.8.8.8 / tls://1.1.1.1:853 / https://dns.google/dns-query" else "8.8.8.8:53"
            b.colResolver.visibility = if (dns && !dns2) View.VISIBLE else View.GONE      // custom DNS: dns / vaydns, not dns2
            val customOn = b.swCustomDns.checked                      // input stays visible; it is dimmed while the switch is off
            b.etResolver.isEnabled = customOn
            b.etResolver.alpha = if (customOn) 1f else 0.5f
            b.tvPathLabel.visibility = if (dns) View.GONE else View.VISIBLE
            b.etPath.visibility = if (dns) View.GONE else View.VISIBLE
            // SOCKS5: only address, port and an optional "user:password"; no path / host / SNI / TLS / proxy
            val socks = isSocksUi()
            if (socks) {
                b.tvAddressLabel.text = L10n.t("Proxy address")
                b.etAddress.hint = L10n.t("SOCKS5 proxy IP / domain")
                b.etPort.hint = "1080"
                b.tvPathLabel.visibility = View.GONE
                b.etPath.visibility = View.GONE
            }
            b.tvSecretLabel.text = L10n.t(if (socks) "Username : password (optional)" else "Secret")
            b.etSecret.hint = if (socks) L10n.t("user:password  (empty = no login)") else ""
            b.colSecurity.visibility = if (socks || dns) View.GONE else View.VISIBLE   // DNS / DNS2 / VDNS have no TLS
            b.rowHostSni.visibility = if (socks) View.GONE else View.VISIBLE
            b.tvHostLabel.text = L10n.t(if (vay) "Tunnel domain" else if (dns2) "Tag" else if (dns) "DNS zone" else "Host")
            b.etHost.hint = if (vay) L10n.t("t.example.com (NS record points at your server)")
                else if (dns2) L10n.t("local tag, e.g. 4pfmxecr (not a domain, no NS needed)")
                else if (dns) L10n.t("t.example.com (NS delegated)") else L10n.t("CDN / fronting")
            // EZ Tunnel: UUID + tunnel key; path / host only for the HTTP transports, the website only for REALITY
            val ez = isEzUi()
            b.rowEz.visibility = if (ez) View.VISIBLE else View.GONE
            if (ez) {
                val net = ezNet()
                val http = EzTunnel.usesHttp(net)
                val site = net == "reality"
                b.tvSecretLabel.text = "UUID"
                b.tvPathLabel.visibility = if (http) View.VISIBLE else View.GONE
                b.etPath.visibility = if (http) View.VISIBLE else View.GONE
                b.rowHostSni.visibility = if (http) View.VISIBLE else View.GONE
                b.colSecurity.visibility = if (EzTunnel.hasCert(net)) View.VISIBLE else View.GONE
                b.tvEzSiteLabel.visibility = if (site) View.VISIBLE else View.GONE
                b.etEzSite.visibility = if (site) View.VISIBLE else View.GONE
            }
            b.etPath.hint = if (ez) L10n.t("empty = secret path") else "/ajk"
            v2Ui()
        }

        fun tlsVisibility() {
            val ez = isEzUi()
            val tls = b.sgSecurity.selected == 1 && !isSocksUi() && !(ez && !EzTunnel.hasCert(ezNet()))
            b.colSni.visibility = if (tls) View.VISIBLE else View.GONE
            b.rowInsecure.visibility = if (tls && !ez) View.VISIBLE else View.GONE
        }

        // Proxy: AJK WS + None only (no TLS, no V2Ray). Only the on/off switch is shown; proxy + payload are filled from the address.
        var autoProxy = ""
        var autoPayload = ""
        // proxy values have no UI: they are auto-filled from the address (a saved custom value is kept)
        var curProxy = ""
        var curHostcdn = ""
        var curPayload = ""
        fun addr() = b.etAddress.text.toString().trim()
        fun proxyAllowed() = curType() == Profile.TYPE_WS && b.sgSecurity.selected == 0   // TLS: no proxy
        fun proxyVisibility() {
            val ok = proxyAllowed()
            b.rowProxy.visibility = if (ok) View.VISIBLE else View.GONE
        }
        fun autoProxyFor(a: String) =
            Profile.autoProxy(a, b.sgSecurity.selected == 1, b.etPort.text.toString().trim().toIntOrNull() ?: 443)
        // replaces the values that are still the auto ones (or empty); a saved custom value is kept
        fun autoFill() {
            val a = addr()
            if (a.isEmpty()) return
            val np = autoProxyFor(a)
            val npl = Profile.autoPayload(a)
            if (curProxy.isEmpty() || curProxy == autoProxy) curProxy = np
            if (curPayload.isEmpty() || curPayload == autoPayload) curPayload = npl
            autoProxy = np
            autoPayload = npl
        }
        b.swCustomDns.onChange = { on ->
            dnsUi()
            if (on) b.etResolver.requestFocus()
        }
        b.swProxy.onChange = { on ->
            proxyVisibility()
            if (on) autoFill()
        }
        fun typeChanged() {
            val dns = isDnsUi() || isVayUi()
            if (dns) {
                b.sgSecurity.selected = 0                       // hidden for DNS: always None
                val cur = b.etPort.text.toString().trim()
                if (cur.isEmpty() || cur == "80" || cur == "443") b.etPort.setText("53")
            } else if (isEzUi()) {
                b.sgSecurity.selected = 0                       // Automatic certificate
                val cur = b.etPort.text.toString().trim()
                if (cur.isEmpty() || cur == "53" || cur == "80" || cur == "1080") b.etPort.setText("443")
                if (b.etPath.text.toString().trim() == "/ajk") b.etPath.setText("")
            } else if (isSocksUi()) {
                b.sgSecurity.selected = 0
                val cur = b.etPort.text.toString().trim()
                if (cur.isEmpty() || cur == "53" || cur == "80" || cur == "443") b.etPort.setText("1080")
            } else {
                val cur = b.etPort.text.toString().trim()
                if (cur == "53" || cur == "1080") {
                    b.etPort.setText(if (b.sgSecurity.selected == 1) "443" else "80")
                }
            }
            dnsUi()
            tlsVisibility()
            proxyVisibility()
        }
        fun securityItems() = b.sgSecurity.setItems(if (isEzUi()) listOf(L10n.t("Automatic"), L10n.t("Own certificate")) else listOf(L10n.t("None"), "TLS"),
            b.sgSecurity.selected.coerceAtLeast(0))
        b.sgType.onPick = { i -> showNetworks(i, if (i == 4) 2 else 0); typeChanged(); securityItems() }
        b.sgNetwork.onPick = { typeChanged() }
        b.etAddress.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b4: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) { if (b.swProxy.checked && proxyAllowed()) autoFill() }
        })

        b.etPort.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b4: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) { if (b.swProxy.checked && proxyAllowed()) autoFill() }
        })

        fun fill(p: Profile) {
            b.etName.setText(p.name)
            b.etAddress.setText(p.address)
            b.etPort.setText(p.port.toString())
            b.etSecret.setText(p.secret)
            selectType(p.type)
            if (p.isV2ray) {
                b.sgV2proto.selected = v2Protos.indexOf(p.proto).coerceAtLeast(0)
                b.sgV2net.selected = v2Nets.indexOf(p.net).coerceAtLeast(0)
            }
            if (p.isEz) b.sgNetwork.selected = EzTunnel.index(p.net).coerceAtLeast(0)
            securityItems()
            b.etEzKey.setText(p.ezKey)
            b.etEzSite.setText(p.site)
            b.sgSecurity.selected = if (p.isTls && !p.isDnsLike && !p.isVayDns) 1 else 0
            b.etPath.setText(p.path)
            b.etHost.setText(p.host)
            b.sgDnsType.selected = if (p.isVayDns) 0 else dnsTypeIndex(p.dnsType)
            b.sgVayType.selected = if (p.isVayDns) vayTypeIndex(p.dnsType) else 0
            b.etPubkey.setText(p.pubkey)
            b.etResolver.setText(p.resolver)
            b.swCustomDns.put(p.resolver.isNotEmpty(), false)
            b.etSni.setText(p.sni)
            b.swInsecure.put(p.insecure, false)
            autoProxy = if (p.address.isNotEmpty()) Profile.autoProxy(p.address, p.isTls, p.port) else ""
            autoPayload = if (p.address.isNotEmpty()) Profile.autoPayload(p.address) else ""
            b.swProxy.put(p.hasProxy(), false)
            curProxy = p.proxy.trim()
            curHostcdn = p.hostcdn.trim()
            curPayload = p.payload.trim()
            dnsUi()
            proxyVisibility()
            tlsVisibility()
        }

        fun read(): Profile {
            val ez = isEzUi()
            val tls = b.sgSecurity.selected == 1 && !isDnsUi() && !isVayUi() && !isSocksUi() && !(ez && !EzTunnel.hasCert(ezNet()))
            val p = Profile()
            p.name = b.etName.text.toString().trim().ifEmpty { "AJK" }
            p.address = b.etAddress.text.toString().trim()
            p.port = b.etPort.text.toString().trim().toIntOrNull() ?: 0
            p.secret = b.etSecret.text.toString().trim()
            p.type = curType()
            if (p.type == Profile.TYPE_V2RAY) {
                p.proto = v2Protos.getOrElse(b.sgV2proto.selected) { "vless" }
                p.net = v2Nets.getOrElse(b.sgV2net.selected) { "tcp" }
            }
            if (ez) {
                p.net = ezNet()
                p.ezKey = b.etEzKey.text.toString().trim()
                p.site = b.etEzSite.text.toString().trim()
            }
            p.security = if (tls) Profile.SEC_TLS else Profile.SEC_NONE
            p.path = if (isSocksUi()) "/ajk" else b.etPath.text.toString().trim().ifEmpty { if (ez) "" else "/ajk" }
            p.host = if (isSocksUi()) "" else b.etHost.text.toString().trim()
            p.dnsType = if (isVayUi()) vayTypeAt(b.sgVayType.selected) else dnsTypeAt(b.sgDnsType.selected)
            p.pubkey = if (isVayUi()) b.etPubkey.text.toString().trim() else ""
            val customDns = (isDnsUi() || isVayUi()) && !isDns2Ui() && b.swCustomDns.checked
            p.resolver = if (customDns) b.etResolver.text.toString().trim() else ""
            if (customDns && p.resolver.isEmpty())
                throw IllegalArgumentException(L10n.t("Custom DNS is on: enter host:port, e.g. 8.8.8.8:53 (VDNS also takes tls://host:853 or https://host/dns-query)"))
            p.sni = if (tls) b.etSni.text.toString().trim() else ""
            p.insecure = tls && b.swInsecure.checked
            // proxy: AJK WS + None only, and only while the switch is on
            val proxyOn = p.type == Profile.TYPE_WS && !tls && b.swProxy.checked
            p.proxy = if (proxyOn) curProxy.ifEmpty { Profile.autoProxy(p.address, tls, p.port) } else ""
            p.hostcdn = if (proxyOn) curHostcdn else ""
            p.payload = if (proxyOn) curPayload.ifEmpty { Profile.autoPayload(p.address) } else ""
            return p
        }

        if (existing != null) {
            b.tvSheetTitle.text = L10n.t(activity.getString(R.string.edit_server))
            fill(existing.profile)
        } else {
            b.tvSheetTitle.text = L10n.t(activity.getString(R.string.add_server))
            fill(Profile())
            b.etPort.setText("443")
            b.sgSecurity.selected = 1
            tlsVisibility()
            proxyVisibility()
            v2Ui()
        }

        // choosing TLS / none moves the port to the usual value if the user has not changed it
        b.sgSecurity.onPick = { i ->
            if ((isDnsUi() || isVayUi()) && i == 1) {
                b.sgSecurity.selected = 0
                Toast.makeText(activity, L10n.t("DNS transport requires security None"), Toast.LENGTH_SHORT).show()
            } else if (!isDnsUi() && !isVayUi() && !isEzUi()) {
                val cur = b.etPort.text.toString().trim()
                if (i == 1 && cur == "80") b.etPort.setText("443")
                if (i == 0 && cur == "443") b.etPort.setText("80")
            }
            tlsVisibility()
            proxyVisibility()
            if (b.swProxy.checked && proxyAllowed()) autoFill()
            v2Ui()
        }

        b.btnCopyLink.setOnClickListener {
            try {
                val p = read()
                p.validate()
                activity.copyToClipboard("ajk link", p.toLink(true))
                Toast.makeText(activity, L10n.t("Copied to clipboard"), Toast.LENGTH_SHORT).show()
            } catch (e: IllegalArgumentException) {
                Toast.makeText(activity, e.message, Toast.LENGTH_LONG).show()
            }
        }

        b.btnSave.setOnClickListener {
            try {
                val p = read()
                p.validate()
                val entry = if (existing != null) {
                    Store.forgetPin(existing.profile)         // editing a server resets trust in its pinned self-signed certificate
                    existing.profile = p
                    existing.pingMs = ServerEntry.PING_NONE
                    Store.save()
                    existing
                } else {
                    Store.add(p, select = true)
                }
                sheet.dismiss()
                onSaved(entry)
            } catch (e: IllegalArgumentException) {
                Toast.makeText(activity, e.message, Toast.LENGTH_LONG).show()
            }
        }

        sheet.show()
    }
}

class SettingsSheet(private val activity: AppCompatActivity, private val onSaved: () -> Unit) {
    fun show() {
        val b = SheetSettingsBinding.inflate(activity.layoutInflater)
        L10n.views(b.root)
        val sheet = ThemedSheet(activity, b.root)
        b.etDns1.setText(Store.dns1)
        b.etDns2.setText(Store.dns2)

        // DNS switch: on = the DNS servers below (first install: Google); off = the server's DNS, or the phone's DNS for V2RAY / SOCKS5
        fun showDns(on: Boolean) {
            b.tvDnsState.text = L10n.t(if (on) "On · custom DNS" else "Off · server DNS (V2RAY / SOCKS5: phone DNS)")
            b.boxDnsCustom.visibility = if (on) View.VISIBLE else View.GONE
        }
        b.swDns.put(Store.dnsOn, false)
        showDns(Store.dnsOn)
        b.swDns.onChange = { showDns(it) }
        b.swLan.put(Store.bypassLan, false)
        // Congestion control: one row, current choice in an accent pill, tap -> compact themed picker.
        // shown order -> value sent to the server (0 default, 1 BBR, 2 CUBIC, 3 BBR v2, 4 BBR v3)
        val ccValues = listOf(0, 1, 3, 4, 2)
        val ccNames = listOf("Default", "BBR", "BBR v2", "BBR v3", "CUBIC")
        val ccSubs = listOf(
            "Server's own setting",
            "Best on lossy / mobile links",
            "Stability and congestion handling",
            "High speed, lower latency",
            "Classic, steady on clean links",
        )
        var ccSel = ccValues.indexOf(Store.congestion).let { if (it < 0) 1 else it }
        val pal = Themes.current
        b.pillCc.background = Ui.rrect(Ui.alpha(pal.a, if (pal.dark) .22f else .12f), activity.dp(17))
        b.tvCcValue.setTextColor(pal.a)
        Ui.tint(b.ivCcChev, pal.a)
        fun showCc() {
            b.tvCcValue.text = L10n.t(ccNames[ccSel])
            b.tvCcDesc.text = L10n.t(ccSubs[ccSel])
        }
        showCc()
        b.rowCc.setOnClickListener {
            val m = ChoiceMenu(activity, b.pillCc)
            for (i in ccNames.indices) m.option(ccNames[i], ccSubs[i])
            m.show(ccSel) { i -> ccSel = i; showCc() }
        }
        b.swDnscache.put(Store.dnsCache, false)
        // Smart connect: off on a new install
        fun showSmart(on: Boolean) {
            b.tvSmart.text = L10n.t(if (on) "On · connects to the fastest working server, changes it when it stops" else "Off · connects to the server you select")
        }
        b.swSmart.put(Store.smartConnect, false)
        showSmart(Store.smartConnect)
        b.swSmart.onChange = { showSmart(it) }
        // Cloudflare WARP and hotspot sharing (used from the next connect)
        val warpNames = listOf("Off", "WARP", "usque")
        val warpSubs = listOf(
            "Off · websites see your server's IP",
            "WireGuard · Cloudflare's terms apply",
            "MASQUE over HTTP/2 · Android 10+ · Cloudflare's terms apply",
        )
        var warpSel = if (!Store.warp) 0 else if (Store.warpUsque) 2 else 1
        b.pillWarp.background = Ui.rrect(Ui.alpha(pal.a, if (pal.dark) .22f else .12f), activity.dp(17))
        b.tvWarpValue.setTextColor(pal.a)
        Ui.tint(b.ivWarpChev, pal.a)
        fun showWarp() {
            b.tvWarpValue.text = L10n.t(warpNames[warpSel])
            b.tvWarp.text = L10n.t(warpSubs[warpSel])
        }
        b.rowWarp.setOnClickListener {
            val m = ChoiceMenu(activity, b.pillWarp)
            for (i in warpNames.indices) m.option(warpNames[i], warpSubs[i])
            m.show(warpSel) { i -> warpSel = i; showWarp() }
        }
        fun showShare() {
            val ip = if (b.swShare.checked) Hotspot.address(activity) else null
            b.tvShare.text = when {
                !b.swShare.checked -> L10n.t("Off · hotspot devices do not use the VPN")
                b.swRoot.checked && Store.rootMode && Store.shareHotspot && VpnState.status == Status.CONNECTED &&
                    RootHotspot.state == RootHotspot.State.ACTIVE -> L10n.t("On · hotspot devices are using the VPN")
                b.swRoot.checked && RootHotspot.state != RootHotspot.State.REFUSED && RootHotspot.state != RootHotspot.State.FAILED ->
                    L10n.t("On · nothing to set on the other device. Hotspot already on? Turn it off and on once")
                ip == null -> L10n.t("On · turn on the hotspot to see the proxy address")
                else -> L10n.f("On the other device set Wi-Fi proxy: %s port %d", ip, com.ajkvpn.kh.core.ShareProxy.PORT)
            }
        }
        b.swShare.put(Store.shareHotspot, false)
        // Root mode: the switch only stays on when the root manager says yes
        var rootAsk = 0
        fun showRoot(text: String) { b.tvRoot.text = L10n.t(text) }
        val rootOn = "On · VPN stays on when the app is cleared, hotspot needs no proxy"
        val rootOff = "Off · for rooted phones (Magisk, KernelSU, APatch)"
        b.swRoot.put(Store.rootMode, false)
        showRoot(if (Store.rootMode) rootOn else rootOff)
        b.swRoot.onChange = { on ->
            val ask = ++rootAsk
            if (!on) showRoot(rootOff) else {
                showRoot("Asking for root…")
                Store.io.execute {
                    val ok = Root.allowed()
                    b.root.post {
                        if (ask == rootAsk) {
                            if (ok) { showRoot(rootOn); RootHotspot.granted() }
                            else { b.swRoot.put(false); showRoot("No root · allow AJK VPN in Magisk / KernelSU, then try again") }
                            showShare()
                        }
                    }
                }
            }
            showShare()
        }
        // on / off from outside the app
        b.tvTile.text = L10n.t(when {
            Build.VERSION.SDK_INT >= 33 -> "Connect with one tap from the top panel"
            Build.VERSION.SDK_INT >= 24 -> "Swipe down, tap the pencil, drag AJK VPN up"
            else -> "Android 7 or newer. Here: use the notification or the widget"
        })
        b.btnTile.visibility = if (Build.VERSION.SDK_INT >= 33) View.VISIBLE else View.GONE
        b.btnTile.setOnClickListener {
            if (Build.VERSION.SDK_INT >= 33) VpnTile.askToAdd(activity) { ok ->
                Toast.makeText(activity, L10n.t(if (ok) "Added to the Control Center" else "Not added"), Toast.LENGTH_SHORT).show()
            }
        }
        b.tvNotif.text = L10n.t("Stays in the notifications while the VPN is off")
        b.swNotif.put(VpnToggle.notifOn(activity), false)
        showWarp()
        showShare()
        b.swShare.onChange = { showShare() }
        // the hotspot may be switched on while this sheet is open
        val refresh = object : Runnable {
            override fun run() { if (b.root.isAttachedToWindow) showShare(); b.root.postDelayed(this, 2000) }
        }
        b.root.postDelayed(refresh, 2000)
        sheet.onDismiss = { b.root.removeCallbacks(refresh) }
        // No mux and no QUIC: every app connection gets its own tunnel (the classic way), QUIC is refused so apps use
        // TCP. Recovery after a network change is automatic (AjkVpnService: network callbacks + watchdog).

        b.btnSettingsCancel.setOnClickListener { sheet.dismiss() }
        b.btnSettingsSave.setOnClickListener {
            val on = b.swDns.checked
            val d1 = b.etDns1.text.toString().trim()
            val d2 = b.etDns2.text.toString().trim()
            val ok = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")
            if (on && (d1.isEmpty() && d2.isEmpty() || d1.isNotEmpty() && !ok.matches(d1) || d2.isNotEmpty() && !ok.matches(d2))) {
                Toast.makeText(activity, L10n.t("Enter a valid DNS address"), Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            Store.dnsOn = on
            Store.dns1 = d1
            Store.dns2 = d2
            Store.bypassLan = b.swLan.checked
            Store.congestion = ccValues[ccSel]
            Store.dnsCache = b.swDnscache.checked
            Store.smartConnect = b.swSmart.checked
            Store.warp = warpSel > 0
            Store.warpUsque = warpSel == 2
            Store.shareHotspot = b.swShare.checked
            val rootWas = Store.rootMode
            Store.rootMode = b.swRoot.checked
            if (rootWas && !Store.rootMode) Root.off(activity)
            else if (Store.rootMode && Store.resumeId != null && AjkVpnService.instance != null) Root.keep(activity)
            VpnToggle.setNotif(activity, b.swNotif.checked)
            Store.mux = false
            Store.quic = false
            Store.save()
            sheet.dismiss()
            onSaved()
        }
        sheet.show()
    }
}

/** 13-theme picker; tapping a tile recolours the whole app live (web: themeSheet). */
class ThemeSheet(private val activity: AppCompatActivity) {
    private val ctx = activity
    private val grid = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    private val tiles = ArrayList<ThemeTile>()
    private val wallThumb = android.widget.ImageView(ctx)
    private val wallNone = TextView(ctx)
    private val wallRemove = com.ajkvpn.kh.ui.FitTextView(ctx)
    private val dimRow = LinearLayout(ctx)
    private lateinit var root: LinearLayout

    private fun sectionTitle(t: String) = TextView(ctx).apply {
        text = L10n.t(t)
        textSize = 15f
        typeface = Typeface.DEFAULT_BOLD
        tag = "tx"
    }

    /** Special and holiday themes 2 per row, then the colour themes 3 per row ("Smart", from the wallpaper, first when there is one). */
    private fun buildGrid() {
        grid.removeAllViews()
        tiles.clear()
        grid.addView(sectionTitle("Special themes"), lp().apply { bottomMargin = ctx.dpi(10) })
        addTiles(Themes.holidays, 2)
        grid.addView(effectsRow(), lp().apply { bottomMargin = ctx.dpi(16) })
        grid.addView(sectionTitle("Colours"), lp().apply { bottomMargin = ctx.dpi(10) })
        addTiles(Themes.colours, 3)
    }

    /** "Moving effects": snow, fireworks, lanterns, flowers of the holiday themes. */
    private fun effectsRow(): View {
        val row = LinearLayout(ctx)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = android.view.Gravity.CENTER_VERTICAL
        val texts = LinearLayout(ctx)
        texts.orientation = LinearLayout.VERTICAL
        texts.addView(TextView(ctx).apply { text = L10n.t("Moving effects"); textSize = 14f; tag = "tx" })
        texts.addView(TextView(ctx).apply { text = L10n.t("Snow, fireworks, lanterns and flowers. Turn off to save battery."); textSize = 12f; tag = "mut" })
        row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT).apply { weight = 1f; marginEnd = ctx.dpi(12) })
        val sw = com.ajkvpn.kh.ui.SwitchView(ctx)
        sw.contentDescription = L10n.t("Moving effects")
        sw.put(Themes.effects, false)
        sw.onChange = { Themes.enableEffects(it) }
        row.addView(sw)
        return row
    }

    private fun addTiles(list: List<com.ajkvpn.kh.ui.Palette>, perRow: Int) {
        for (rowItems in list.chunked(perRow)) {
            val row = LinearLayout(ctx)
            row.orientation = LinearLayout.HORIZONTAL
            for (k in 0 until perRow) {
                val cell = lp(0, ViewGroup.LayoutParams.WRAP_CONTENT)
                cell.weight = 1f
                if (k > 0) cell.marginStart = ctx.dpi(10)
                if (k < rowItems.size) {
                    val pal = rowItems[k]
                    val tile = ThemeTile(ctx, pal)
                    tile.pick(pal.id == Themes.selectedId, false)
                    tile.setOnClickListener {
                        Themes.select(pal.id)
                        for (t in tiles) t.pick(t.pal.id == pal.id, true)
                    }
                    tiles.add(tile)
                    row.addView(tile, cell)
                } else {
                    row.addView(View(ctx), cell)
                }
            }
            grid.addView(row, lp().apply { bottomMargin = ctx.dpi(12) })
        }
    }

    private fun showWallpaper() {
        val bmp = com.ajkvpn.kh.ui.Wallpaper.bitmap()
        wallThumb.setImageBitmap(bmp)
        wallThumb.visibility = if (bmp != null) View.VISIBLE else View.GONE
        wallNone.visibility = if (bmp != null) View.GONE else View.VISIBLE
        wallRemove.visibility = if (bmp != null) View.VISIBLE else View.GONE
        dimRow.visibility = if (bmp != null) View.VISIBLE else View.GONE
    }

    fun show() {
        root = LinearLayout(ctx)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(ctx.dpi(18), ctx.dpi(20), ctx.dpi(18), ctx.dpi(20))

        val title = TextView(ctx)
        title.text = L10n.t("Theme")
        title.textSize = 17.5f
        title.typeface = Typeface.DEFAULT_BOLD
        title.tag = "tx"
        root.addView(title, lp().apply { bottomMargin = ctx.dpi(14) })

        val body = LinearLayout(ctx)
        body.orientation = LinearLayout.VERTICAL
        buildGrid()
        body.addView(grid)

        // ---- wallpaper: own picture behind the app, "Smart" theme from its colours
        body.addView(sectionTitle("Wallpaper"), lp().apply { topMargin = ctx.dpi(6); bottomMargin = ctx.dpi(4) })
        body.addView(TextView(ctx).apply {
            text = L10n.t("Your own picture behind the app. The Smart theme takes its colours from it.")
            textSize = 12f
            tag = "mut"
        }, lp().apply { bottomMargin = ctx.dpi(10) })
        val wrow = LinearLayout(ctx)
        wrow.orientation = LinearLayout.HORIZONTAL
        wrow.gravity = android.view.Gravity.CENTER_VERTICAL
        wallThumb.scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
        wallThumb.outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(v: View, o: android.graphics.Outline) { o.setRoundRect(0, 0, v.width, v.height, ctx.dp(12)) }
        }
        wallThumb.clipToOutline = true
        wrow.addView(wallThumb, LinearLayout.LayoutParams(ctx.dpi(64), ctx.dpi(110)).apply { marginEnd = ctx.dpi(12) })
        wallNone.text = L10n.t("No wallpaper")
        wallNone.textSize = 13f
        wallNone.tag = "mut"
        wrow.addView(wallNone, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT).apply { weight = 1f })
        val wbtns = LinearLayout(ctx)
        wbtns.orientation = LinearLayout.VERTICAL
        val choose = com.ajkvpn.kh.ui.FitTextView(ctx).apply {
            text = L10n.t("Choose image")
            gravity = android.view.Gravity.CENTER
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            tag = "btn"
            setPadding(ctx.dpi(16), ctx.dpi(10), ctx.dpi(16), ctx.dpi(10))
            isClickable = true
            isFocusable = true
        }
        wallRemove.apply {
            text = L10n.t("Remove")
            gravity = android.view.Gravity.CENTER
            textSize = 14f
            tag = "ghost"
            setPadding(ctx.dpi(16), ctx.dpi(10), ctx.dpi(16), ctx.dpi(10))
            isClickable = true
            isFocusable = true
        }
        wbtns.addView(choose, lp())
        wbtns.addView(wallRemove, lp().apply { topMargin = ctx.dpi(8) })
        wrow.addView(wbtns, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT).apply { weight = 1f })
        body.addView(wrow, lp())

        // dim: how much of the theme colour lies over the picture (text stays readable)
        dimRow.orientation = LinearLayout.HORIZONTAL
        dimRow.gravity = android.view.Gravity.CENTER_VERTICAL
        dimRow.addView(TextView(ctx).apply { text = L10n.t("Dim"); textSize = 13f; tag = "mut" })
        val seek = android.widget.SeekBar(ctx)
        seek.max = 80
        seek.progress = (com.ajkvpn.kh.ui.Wallpaper.dim * 100).toInt()
        val tint = android.content.res.ColorStateList.valueOf(Themes.current.a)
        seek.progressTintList = tint
        seek.thumbTintList = tint
        seek.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: android.widget.SeekBar, v: Int, fromUser: Boolean) {
                if (!fromUser) return
                com.ajkvpn.kh.ui.Wallpaper.setDim(ctx, v / 100f)
                (activity as? MainActivity)?.wallpaperDimChanged()
            }
            override fun onStartTrackingTouch(s: android.widget.SeekBar) {}
            override fun onStopTrackingTouch(s: android.widget.SeekBar) {}
        })
        dimRow.addView(seek, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT).apply { weight = 1f; marginStart = ctx.dpi(8) })
        body.addView(dimRow, lp().apply { topMargin = ctx.dpi(8) })

        choose.setOnClickListener {
            (activity as? MainActivity)?.chooseWallpaper {
                buildGrid(); showWallpaper()
                Ui.skin(root, Themes.current)
            }
        }
        wallRemove.setOnClickListener {
            (activity as? MainActivity)?.removeWallpaper()
            buildGrid(); showWallpaper()
            Ui.skin(root, Themes.current)
        }
        showWallpaper()

        val scroll = ScrollView(ctx)
        scroll.overScrollMode = View.OVER_SCROLL_NEVER
        scroll.addView(body)
        root.addView(scroll, lp().apply { weight = 1f })       // a tall list scrolls; "Done" always stays visible

        val done = com.ajkvpn.kh.ui.FitTextView(ctx)
        done.text = L10n.t("Done")
        done.gravity = android.view.Gravity.CENTER
        done.textSize = 15f
        done.typeface = Typeface.DEFAULT_BOLD
        done.tag = "btn"
        done.setPadding(0, ctx.dpi(12), 0, ctx.dpi(12))
        done.isClickable = true
        done.isFocusable = true
        root.addView(done, lp().apply { topMargin = ctx.dpi(6) })

        val sheet = ThemedSheet(activity, root)
        done.setOnClickListener { sheet.dismiss() }
        sheet.show()
    }
}

/** Shows an ajk:// link with copy / share buttons (web: shareSheet). */
class ShareSheet(
    private val activity: AppCompatActivity,
    private var link: String,
    private val heading: String = "Share server",
    private val profile: com.ajkvpn.kh.core.Profile? = null      // set = offer the lock / expiry options
) {
    fun show() {
        val ctx = activity
        val root = LinearLayout(ctx)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(ctx.dpi(18), ctx.dpi(20), ctx.dpi(18), ctx.dpi(22))

        val title = TextView(ctx)
        title.text = L10n.t(heading)
        title.textSize = 17.5f
        title.typeface = Typeface.DEFAULT_BOLD
        title.tag = "tx"
        root.addView(title, lp().apply { bottomMargin = ctx.dpi(14) })

        // server share only (not the crash report): QR code on a white card + "Share QR image"
        var qrBitmap: android.graphics.Bitmap? = null
        var showQr: () -> Unit = {}
        if (profile != null) {
            val side = minOf(ctx.resources.displayMetrics.widthPixels - ctx.dpi(96), ctx.dpi(260))
            val card = LinearLayout(ctx)
            card.orientation = LinearLayout.VERTICAL
            card.gravity = android.view.Gravity.CENTER_HORIZONTAL
            card.setPadding(ctx.dpi(10), ctx.dpi(10), ctx.dpi(10), ctx.dpi(10))
            card.background = Ui.rrect(Color.WHITE, ctx.dp(22))         // always white: a QR code needs it, also in dark themes
            val image = android.widget.ImageView(ctx)
            image.contentDescription = L10n.t("QR code of this server")
            card.addView(image, lp(side, side))
            val name = TextView(ctx)
            name.text = profile.name
            name.textSize = 13f
            name.typeface = Typeface.DEFAULT_BOLD
            name.setTextColor(0xFF07124A.toInt())
            name.gravity = android.view.Gravity.CENTER
            name.maxLines = 1
            name.ellipsize = android.text.TextUtils.TruncateAt.END
            if (profile.name.isNotBlank()) card.addView(name, lp(side, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = ctx.dpi(2) })
            root.addView(card, lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { gravity = android.view.Gravity.CENTER_HORIZONTAL })

            val shareQr = com.ajkvpn.kh.ui.FitTextView(ctx)
            shareQr.text = L10n.t("Share QR image")
            shareQr.textSize = 14f
            shareQr.typeface = Typeface.DEFAULT_BOLD
            shareQr.gravity = android.view.Gravity.CENTER
            shareQr.tag = "ghost"
            shareQr.setPadding(ctx.dpi(18), ctx.dpi(10), ctx.dpi(18), ctx.dpi(10))
            shareQr.isClickable = true
            shareQr.isFocusable = true
            shareQr.setOnClickListener { qrBitmap?.let { QrArt.share(ctx, it) } }
            root.addView(shareQr, lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = android.view.Gravity.CENTER_HORIZONTAL; topMargin = ctx.dpi(10); bottomMargin = ctx.dpi(14)
            })
            val tooLong = TextView(ctx)
            tooLong.text = L10n.t("This link is too long for a QR code. Use Copy link.")
            tooLong.textSize = 12f
            tooLong.gravity = android.view.Gravity.CENTER
            tooLong.tag = "mut"
            root.addView(tooLong, lp().apply { bottomMargin = ctx.dpi(12) })

            showQr = {
                qrBitmap = QrArt.draw(ctx, link, 900)
                image.setImageBitmap(qrBitmap)
                val ok = qrBitmap != null
                card.visibility = if (ok) View.VISIBLE else View.GONE
                shareQr.visibility = if (ok) View.VISIBLE else View.GONE
                tooLong.visibility = if (ok) View.GONE else View.VISIBLE
            }
            showQr()
        }

        val box = TextView(ctx)
        box.text = link
        if (profile != null) box.maxLines = 3
        box.textSize = 12f
        box.typeface = Typeface.MONOSPACE
        box.tag = "link"
        box.setPadding(ctx.dpi(12), ctx.dpi(12), ctx.dpi(12), ctx.dpi(12))
        box.setTextIsSelectable(true)
        root.addView(box, lp())

        // Lock / UUID lock / expiry: each is a switch. Locked = the receiver sees only name, expiry date and UID.
        var lockOn = false
        var uuidOn = false
        var expOn = false
        var uuidText = ""
        var expNum = 30L
        var unitIdx = 2                                              // 0 min, 1 hour, 2 day, 3 month
        val unitSecs = longArrayOf(60L, 3600L, 86400L, 30L * 86400L)
        fun rebuild() {
            val p = profile ?: return
            val q = p.copy()
            q.lock = lockOn
            val u = uuidText.trim().uppercase()
            q.bind = if (lockOn && uuidOn && Regex("AJK(-[A-Z2-9]{4}){4}").matches(u)) u else ""   // switch off = any device can import
            q.exp = if (expOn && expNum > 0) System.currentTimeMillis() / 1000 + expNum * unitSecs[unitIdx] else 0L
            link = q.toShareLink()                            // locked = encrypted ajk://L1.…
            box.text = link
            showQr()                                          // the code always matches the link shown
        }
        if (profile != null) {
            fun switchRow(title: String, sub: String, on: (Boolean) -> Unit): Pair<LinearLayout, com.ajkvpn.kh.ui.SwitchView> {
                val row = LinearLayout(ctx)
                row.orientation = LinearLayout.HORIZONTAL
                row.gravity = android.view.Gravity.CENTER_VERTICAL
                val col = LinearLayout(ctx)
                col.orientation = LinearLayout.VERTICAL
                val t1 = TextView(ctx); t1.text = L10n.t(title); t1.textSize = 15f; t1.typeface = Typeface.DEFAULT_BOLD; t1.tag = "tx"
                val t2 = TextView(ctx); t2.text = L10n.t(sub); t2.textSize = 12f; t2.tag = "mut"
                col.addView(t1); col.addView(t2)
                val sw = com.ajkvpn.kh.ui.SwitchView(ctx)
                sw.put(false, false)
                sw.onChange = on
                row.addView(col, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT).apply { weight = 1f })
                row.addView(sw, lp(ctx.dpi(50), ctx.dpi(30)).apply { marginStart = ctx.dpi(12) })
                return row to sw
            }
            fun input(hint: String, mono: Boolean, type: Int, w: Int = ViewGroup.LayoutParams.MATCH_PARENT): android.widget.EditText {
                val e = android.widget.EditText(ctx)
                e.tag = "input"; e.hint = hint; e.setSingleLine(); e.textSize = 14f; e.inputType = type
                if (mono) e.typeface = Typeface.MONOSPACE
                e.setPadding(ctx.dpi(14), ctx.dpi(11), ctx.dpi(14), ctx.dpi(11))
                return e
            }
            val uuidIn = input("AJK-XXXX-XXXX-XXXX-XXXX", true,
                android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS)
            val numIn = input("30", false, android.text.InputType.TYPE_CLASS_NUMBER)
            numIn.setText("30")
            val unitSeg = com.ajkvpn.kh.ui.Segmented(ctx)
            unitSeg.setItems(listOf("Min", "Hour", "Day", "Month").map { L10n.t(it) }, 2)
            unitSeg.onPick = { unitIdx = it; rebuild() }
            val expBox = LinearLayout(ctx)
            expBox.orientation = LinearLayout.VERTICAL
            val numLp = lp(ctx.dpi(120), ViewGroup.LayoutParams.WRAP_CONTENT)
            expBox.addView(numIn, numLp)                                   // amount on its own line ...
            val unitScroll = android.widget.HorizontalScrollView(ctx)      // ... unit chips below, never wrap letter by letter
            unitScroll.isHorizontalScrollBarEnabled = false
            unitScroll.addView(unitSeg)
            expBox.addView(unitScroll, lp().apply { topMargin = ctx.dpi(8) })

            fun watch(e: android.widget.EditText, f: (String) -> Unit) = e.addTextChangedListener(object : android.text.TextWatcher {
                override fun afterTextChanged(s: android.text.Editable?) { f(s?.toString() ?: ""); rebuild() }
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            })
            watch(uuidIn) { uuidText = it }
            watch(numIn) { expNum = it.toLongOrNull()?.coerceIn(0L, 100000L) ?: 0L }

            lateinit var uuidRow: LinearLayout
            fun vis() {
                uuidRow.visibility = if (lockOn) View.VISIBLE else View.GONE
                uuidIn.visibility = if (lockOn && uuidOn) View.VISIBLE else View.GONE
                expBox.visibility = if (expOn) View.VISIBLE else View.GONE
            }
            val (lockRow, _) = switchRow("Lock", "Receiver sees only name, expiry date and UID") { lockOn = it; vis(); rebuild() }
            val (uRow, _) = switchRow("UUID lock", "Only this device UUID can import (off = any device)") { uuidOn = it; vis(); rebuild() }
            uuidRow = uRow
            val (expRow, _) = switchRow("Expire date", "Link stops working after the time you set") { expOn = it; vis(); rebuild() }
            root.addView(lockRow, lp().apply { topMargin = ctx.dpi(14) })
            root.addView(uuidRow, lp().apply { topMargin = ctx.dpi(12) })
            root.addView(uuidIn, lp().apply { topMargin = ctx.dpi(8) })
            root.addView(expRow, lp().apply { topMargin = ctx.dpi(12) })
            root.addView(expBox, lp().apply { topMargin = ctx.dpi(8) })
            vis()
        }

        val btns = LinearLayout(ctx)
        btns.orientation = LinearLayout.HORIZONTAL
        fun button(label: String, tag: String, first: Boolean): TextView {
            val t = com.ajkvpn.kh.ui.FitTextView(ctx)
            t.text = label
            t.gravity = android.view.Gravity.CENTER
            t.textSize = 14f
            t.typeface = Typeface.DEFAULT_BOLD
            t.tag = tag
            t.setPadding(0, ctx.dpi(12), 0, ctx.dpi(12))
            t.isClickable = true
            t.isFocusable = true
            val l = lp(0, ViewGroup.LayoutParams.WRAP_CONTENT)
            l.weight = 1f
            if (!first) l.marginStart = ctx.dpi(10)
            btns.addView(t, l)
            return t
        }
        val close = button(L10n.t("Close"), "ghost", true)
        val copy = button(L10n.t("Copy link"), "btn", false)
        val share = button(L10n.t("Share…"), "btn", false)
        root.addView(btns, lp().apply { topMargin = ctx.dpi(18) })

        val sv = ScrollView(ctx)                     // many options: let the sheet content scroll instead of overflowing
        sv.addView(root)
        val sheet = ThemedSheet(activity, sv)
        close.setOnClickListener { sheet.dismiss() }
        copy.setOnClickListener {
            ctx.copyToClipboard("ajk link", link)
            Toast.makeText(ctx, L10n.t("Copied to clipboard"), Toast.LENGTH_SHORT).show()
        }
        share.setOnClickListener {
            val i = Intent(Intent.ACTION_SEND)
            i.type = "text/plain"
            i.putExtra(Intent.EXTRA_TEXT, link)
            ctx.startActivity(Intent.createChooser(i, L10n.t("AJK server")))
        }
        sheet.show()
    }
}
