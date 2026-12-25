package com.ajkvpn.kh

import java.net.HttpURLConnection
import java.net.URL
import com.ajkvpn.kh.core.Profile
import java.util.UUID

/** Result of one subscription download / update. */
class SubResult(val added: Int, val removed: Int, val invalid: Int, val wrongDevice: Int, val expire: Long, val error: String? = null,
                /** true = the https certificate is not trusted (self-signed): offer "Allow self-signed certificate". */
                val sslTrust: Boolean = false,
                /** true = the subscription has expired: its servers are now the text entry "Subscription expired · date". */
                val expired: Boolean = false,
                /** true = the links of this subscription are encrypted (ajk://L1.…). */
                val encrypted: Boolean = false) {
    fun summary(): String {
        if (expired) return Subscriptions.expiredText(expire)
        var msg = if (added == 1) "1 server imported" else "$added servers imported"
        if (expire > 0) msg += " · expires " + Subscriptions.fmtDate(expire)
        if (encrypted) msg += " · encrypted"
        return msg
    }
}

/** A downloaded subscription body (nothing is stored yet). */
internal class Fetched(val body: String, val expire: Long, val title: String, val fp: String)

/**
 * What a subscription contains, shown in the confirm dialog BEFORE it is added:
 * how many servers, whether the links are encrypted and when it expires. Nothing is saved until [Subscriptions.commit].
 */
class SubPreview internal constructor(
    val url: String, val name: String, val insecure: Boolean, val title: String,
    val servers: Int, val invalid: Int, val wrongDevice: Int,
    /** unix seconds, 0 = no expiry date given */
    val expire: Long, val encrypted: Boolean,
    /** true = the subscription is already over (an expired notice, or the date has passed) */
    val expired: Boolean,
    /** true = this URL is already in the list (adding it again just updates it) */
    val existing: Boolean,
    val error: String? = null, val sslTrust: Boolean = false,
    internal val fetched: Fetched? = null)

/**
 * Subscription URL import.
 *
 * The URL returns plain text (one ajk:// link per line), or the same text base64-encoded, or lines of locked links
 * (ajk://L1.…, key built into the app, see ajkLockKey in build.gradle.kts) or ajk://L2.… (encrypted to THIS device: the app sends
 * its public key in the header x-pubkey / {pubkey}, so a seller's own script can lock links without any key from the app). So your own script can:
 *   - encrypt every link to the device key (L2), no app rebuild needed,
 *   - bind each link to one HWID  (&uuid=AJK-XXXX-…)   and give it an expiry (&exp=<unix>),
 *   - or decide per request: the app sends its HWID in the headers below and in the {hwid} placeholder of the URL,
 *     so the server can allow N devices per subscription and answer 403 + a short text when the limit is reached.
 *
 * Importing asks for a confirmation first ([preview] -> dialog -> [commit]): it shows the number of servers, whether the links are
 * encrypted (ajk://L1.…) and the expiry date. When a subscription expires the app updates it by itself and, if it is still expired,
 * replaces all its servers with one text entry "Subscription expired · date" (your script sends that entry, see notice=1).
 *
 * Request headers:  x-pubkey, x-hwid, x-device-os, x-device-os-version, x-device-model, x-app-version
 * URL placeholders: {hwid}  (e.g. https://panel.example.com/sub/TOKEN?hwid={hwid})
 * Response headers (all optional): Subscription-Userinfo: expire=<unix>  (default expiry for links without exp=),
 *                                  Profile-Title: <name>
 */
object Subscriptions {

    private const val MAX_BYTES = 2 * 1024 * 1024

    /** Ids of subscriptions that are being downloaded right now (the container header shows a spinning refresh icon). */
    val updating: MutableSet<String> = java.util.Collections.synchronizedSet(HashSet<String>())

    /** Encrypted link: L1 (key built into the app) or L2 (encrypted to this device by the seller's script). */
    private fun isLocked(l: String) = l.startsWith("ajk://L1.", true) || l.startsWith("ajk://L2.", true)

    private class SslTrustException(msg: String) : java.io.IOException(msg)

    fun validUrl(u: String): Boolean {
        val x = u.trim()
        // HTTPS only: a subscription carries server secrets and the device ID, so it is never fetched in clear text
        return x.startsWith("https://", true) && x.length > 10 && x.indexOf(' ') < 0
    }

    /** The subscription URL when [text] is just one http(s):// URL (e.g. copied from a provider message), else null. */
    fun urlIn(text: String?): String? {
        val t = text?.trim().orEmpty()
        return if (t.isNotEmpty() && t.indexOfAny(charArrayOf(' ', '\n', '\t')) < 0 && validUrl(t)) t else null
    }

    /** Same subscription URL, however it was written: spaces, upper / lower case of scheme and host, #fragment, trailing "/", {hwid} filled in. */
    fun sameUrl(a: String, b: String): Boolean = norm(a) == norm(b)

    private fun norm(u: String): String {
        var x = u.trim().replace("{hwid}", Store.deviceUuid, ignoreCase = true).substringBefore('#')
        val i = x.indexOf("://")
        if (i > 0) {
            val rest = x.substring(i + 3)
            val slash = rest.indexOfAny(charArrayOf('/', '?'))
            val host = if (slash < 0) rest else rest.substring(0, slash)
            x = x.substring(0, i).lowercase() + "://" + host.lowercase() + (if (slash < 0) "" else rest.substring(slash))
        }
        return x.replace("/?", "?").trimEnd('/')
    }

    private fun resolve(url: String): String = url.trim()
        .replace("{hwid}", java.net.URLEncoder.encode(Store.deviceUuid, "UTF-8"), ignoreCase = true)
        .replace("{pubkey}", com.ajkvpn.kh.core.DeviceKey.publicKey(), ignoreCase = true)

    /** Self-signed mode: any certificate is accepted, but the first one seen is pinned (SHA-256) and must stay the same. */
    private fun relaxedContext(pin: String, seen: Array<String>): javax.net.ssl.SSLContext {
        val tm = object : javax.net.ssl.X509TrustManager {
            override fun checkClientTrusted(chain: Array<java.security.cert.X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<java.security.cert.X509Certificate>?, authType: String?) {
                val leaf = chain?.firstOrNull() ?: throw java.security.cert.CertificateException("No certificate")
                val fp = java.security.MessageDigest.getInstance("SHA-256").digest(leaf.encoded).joinToString("") { "%02x".format(it) }
                if (pin.isNotEmpty() && fp != pin) throw java.security.cert.CertificateException("Server certificate changed")
                seen[0] = fp
            }
            override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> = arrayOf()
        }
        val ctx = javax.net.ssl.SSLContext.getInstance("TLS")
        ctx.init(null, arrayOf<javax.net.ssl.TrustManager>(tm), java.security.SecureRandom())
        return ctx
    }

    private fun relax(c: HttpURLConnection, pin: String, seen: Array<String>) {
        if (c !is javax.net.ssl.HttpsURLConnection) return
        c.sslSocketFactory = relaxedContext(pin, seen).socketFactory
        c.hostnameVerifier = javax.net.ssl.HostnameVerifier { _, _ -> true }
    }

    private fun trustProblem(e: Throwable?): Boolean {
        var t = e
        while (t != null) {
            if (t is java.security.cert.CertPathValidatorException || t is javax.net.ssl.SSLHandshakeException || t is java.security.cert.CertificateException) return true
            t = t.cause
        }
        return false
    }

    /**
     * The routes a download is tried on, in order. A VPN may be connected (AJKVPN's own, V2Box, ...): the tunnel can refuse the panel or the
     * panel can answer 403 for the VPN's exit IP, and a phone with two SIMs / wifi has several real networks, so each one gets a try:
     *   1. the network the system uses under the VPN (the default one),
     *   2. every other real (non-VPN) network that has internet, validated first,
     *   3. the normal route (null) - what the app would use without any binding.
     */
    private fun routes(): List<android.net.Network?> {
        val out = ArrayList<android.net.Network?>()
        try {
            val cm = App.ctx.getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
            fun real(n: android.net.Network): Boolean {
                val nc = cm.getNetworkCapabilities(n) ?: return false
                return nc.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) && !nc.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)
            }
            fun validated(n: android.net.Network) =
                cm.getNetworkCapabilities(n)?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
            val all = cm.allNetworks.filter { real(it) }
            val def = if (android.os.Build.VERSION.SDK_INT >= 23) cm.activeNetwork?.takeIf { real(it) } else null
            if (def != null) out.add(def)
            out.addAll(all.filter { it != def && validated(it) })
            out.addAll(all.filter { it != def && !validated(it) })
        } catch (e: Exception) { /* normal route only */ }
        out.add(null)
        return out
    }

    /** Tries every route in turn. A server answer (body, 4xx / 5xx with a reason) ends the search; only a failed connection moves on. */
    private fun fetch(url: String, insecure: Boolean, pin: String): Fetched {
        var firstErr: java.io.IOException? = null
        var httpErr: java.io.IOException? = null          // a route that reached the panel: its answer explains more than a refused connection
        val list = routes()
        val tried = ArrayList<String>()
        if (AjkVpnService.instance != null) {
            // AJKVPN is connected. 1) THROUGH the tunnel, like every other app's traffic (works when the phone's own network refuses the panel);
            // 2) a socket the VPN service protected (the real network, outside the tunnel); then the plain routes below.
            for (via in listOf("tunnel", "protected")) {
                try {
                    return fetchProtected(url, insecure, pin, 9000, via == "tunnel")
                } catch (e: SslTrustException) {
                    throw e
                } catch (e: java.io.IOException) {
                    val m = e.message ?: ""
                    if (m.startsWith("Server says")) throw e
                    if (m.startsWith("HTTP ")) { if (httpErr == null) httpErr = e } else if (firstErr == null) firstErr = e
                    tried.add(via + " " + shortWhy(e))
                }
            }
        }
        for ((i, net) in list.withIndex()) {
            try {
                return fetchVia(url, insecure, pin, net, if (list.size > 1) 9000 else 15000)
            } catch (e: SslTrustException) {
                throw e
            } catch (e: java.io.IOException) {
                val m = e.message ?: ""
                if (m.startsWith("Server says")) throw e                 // the panel explained itself (device limit, expired ...)
                if (m.startsWith("HTTP ")) { if (httpErr == null) httpErr = e } else if (firstErr == null) firstErr = e
                tried.add((if (net == null) "normal" else "net" + i) + " " + shortWhy(e))
                // "HTTP 403" etc. and connection errors: next route
            }
        }
        val why = httpErr ?: firstErr ?: java.io.IOException("Download failed")
        // every route failed: the reason of each one, in words that ErrText keeps (no host, no IP)
        android.util.Log.w("AJKVPN-sub", "download failed: " + tried.joinToString(" | "))
        val base = ErrText.clean(why.message ?: "Download failed") ?: "Download failed"
        throw java.io.IOException(if (tried.size > 1) base + " · " + tried.joinToString(", ") else base, why)
    }

    /** One short word for why a route failed (refused / slow / dns / tls / answer). */
    private fun shortWhy(e: Throwable): String {
        val m = (e.message ?: "") + " " + (e.cause?.message ?: "")
        return when {
            m.startsWith("HTTP ") -> m.take(8).trim()
            m.contains("could not reach", true) || m.contains("tunnel open failed", true) -> "vpn-no-route"
            m.contains("ECONNREFUSED", true) || m.contains("refused", true) || m.contains("failed to connect", true) -> "refused"
            m.contains("timed out", true) || m.contains("timeout", true) -> "slow"
            m.contains("resolve", true) || m.contains("DNS", true) || m.contains("No address", true) -> "dns"
            m.contains("not a public", true) || m.contains("private", true) || m.contains("loopback", true) -> "bad-dns"
            m.contains("ssl", true) || m.contains("handshake", true) || m.contains("certificate", true) -> "tls"
            m.contains("ENETUNREACH", true) || m.contains("unreachable", true) -> "no-route"
            else -> "error"
        }
    }

    /** Turns an answer (any route) into [Fetched], or throws the refusal text. */
    private fun reply(code: Int, bytes: ByteArray, header: (String) -> String?, seen: Array<String>): Fetched {
        val text = String(bytes, Charsets.UTF_8)
        if (code !in 200..299) {
            // the panel may explain itself (device limit reached, expired, ...): show a short plain-text reason
            val t = text.trim()
            val why = t.takeIf { it.isNotEmpty() && !it.contains('<') }
                ?.lineSequence()?.firstOrNull { it.isNotBlank() }?.trim()?.take(160)       // first line only: the panel adds a Khmer copy below
            val hint = if (code == 403 && why == null) " — the panel refused this connection. If another VPN (V2Box ...) is on, turn it off and import again"
                       else ""
            throw java.io.IOException(if (why != null) "Server says: $why" else "HTTP $code$hint")
        }
        var exp = 0L
        header("Subscription-Userinfo")?.let { h ->
            Regex("expire\\s*=\\s*(\\d+)", RegexOption.IGNORE_CASE).find(h)?.let { exp = it.groupValues[1].toLongOrNull() ?: 0L }
        }
        var title = header("Profile-Title")?.trim().orEmpty()
        if (title.startsWith("base64:", true)) {
            title = try { String(android.util.Base64.decode(title.substring(7), android.util.Base64.DEFAULT), Charsets.UTF_8) } catch (e: Exception) { "" }
        }
        return Fetched(text, exp, title.take(40), seen[0])
    }

    private fun reqHeaders(): Map<String, String> = linkedMapOf(
        "User-Agent" to "AJKVPN/" + BuildConfig.VERSION_NAME + " (Android)",
        "Accept" to "text/plain, */*",
        "x-hwid" to Store.deviceUuid,
        "x-pubkey" to com.ajkvpn.kh.core.DeviceKey.publicKey(),
        "x-device-os" to "Android",
        "x-device-os-version" to (android.os.Build.VERSION.RELEASE ?: ""),
        "x-device-model" to (android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL).trim(),
        "x-app-version" to BuildConfig.VERSION_NAME)

    /** AJKVPN is connected: the download goes out on a socket the VPN service protected (always the real network). */
    private fun fetchProtected(url: String, insecure: Boolean, pin: String, connectMs: Int, viaTunnel: Boolean = false): Fetched {
        val seen = arrayOf("")
        val ctx = if (insecure) relaxedContext(pin, seen) else null
        val r = try {
            if (viaTunnel) ProtectedGet.getViaTunnel(URL(resolve(url)), reqHeaders(), ctx, !insecure, connectMs, 20000, MAX_BYTES)
            else ProtectedGet.get(URL(resolve(url)), reqHeaders(), ctx, !insecure, connectMs, 20000, MAX_BYTES)
        } catch (e: java.io.IOException) {
            if (trustProblem(e)) throw SslTrustException(if (insecure && pin.isNotEmpty()) "The server's certificate changed — it may not be your server"
                                                         else "Certificate not trusted (self-signed server). Turn on “Allow self-signed certificate”.")
            throw e
        }
        return reply(r.code, r.body, { r.headers[it.lowercase()] }, seen)
    }

    private fun fetchVia(url: String, insecure: Boolean, pin: String, net: android.net.Network?, connectMs: Int): Fetched {
        val u = URL(resolve(url))
        val c = (if (net != null) net.openConnection(u) else u.openConnection()) as HttpURLConnection
        val seen = arrayOf("")
        try {
            if (insecure) relax(c, pin, seen)
            c.connectTimeout = connectMs
            c.readTimeout = 20000
            c.instanceFollowRedirects = true
            c.requestMethod = "GET"
            c.setRequestProperty("User-Agent", "AJKVPN/" + BuildConfig.VERSION_NAME + " (Android)")
            c.setRequestProperty("Accept", "text/plain, */*")
            c.setRequestProperty("x-hwid", Store.deviceUuid)
            c.setRequestProperty("x-pubkey", com.ajkvpn.kh.core.DeviceKey.publicKey())      // seller's script encrypts links (ajk://L2.…) to it
            c.setRequestProperty("x-device-os", "Android")
            c.setRequestProperty("x-device-os-version", android.os.Build.VERSION.RELEASE ?: "")
            c.setRequestProperty("x-device-model", (android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL).trim())
            c.setRequestProperty("x-app-version", BuildConfig.VERSION_NAME)
            val code = try { c.responseCode } catch (e: Exception) {
                if (trustProblem(e)) {
                    throw SslTrustException(if (insecure && pin.isNotEmpty()) "The server's certificate changed — it may not be your server"
                                            else "Certificate not trusted (self-signed server). Turn on “Allow self-signed certificate”.")
                }
                throw e
            }
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            val buf = java.io.ByteArrayOutputStream()
            if (stream != null) stream.use { ins ->
                val tmp = ByteArray(8192)
                while (true) {
                    val n = ins.read(tmp)
                    if (n < 0) break
                    buf.write(tmp, 0, n)
                    if (buf.size() > MAX_BYTES) throw java.io.IOException("Subscription is too large")
                }
            }
            return reply(code, buf.toByteArray(), { c.getHeaderField(it) }, seen)
        } finally {
            c.disconnect()
        }
    }


    // ------------------------------------------------------------------ dates
    fun fmtDate(sec: Long): String = java.text.SimpleDateFormat("d MMM yyyy", java.util.Locale.US).format(java.util.Date(sec * 1000))

    /** "Subscription expired · 12 Dec 2026" (the text that replaces the servers of an expired subscription). */
    fun expiredText(exp: Long): String = "Subscription expired" + if (exp > 1) " · " + fmtDate(exp) else ""

    /** "in 41 days" / "tomorrow" / "today" / "3 days ago" */
    fun relative(exp: Long): String {
        val diff = exp - System.currentTimeMillis() / 1000L
        val days = Math.abs(diff) / 86400L
        return when {
            diff > 0 && days >= 2 -> "in $days days"
            diff > 0 && days == 1L -> "tomorrow"
            diff <= 0 && days >= 1 -> if (days == 1L) "yesterday" else "$days days ago"
            else -> "today"
        }
    }

    // ------------------------------------------------------------------ add (preview -> confirm -> commit)
    private fun isExpiredMsg(msg: String?) = msg != null && msg.startsWith("Server says", true) && msg.contains("expired", true)

    /**
     * Download a subscription and read what is inside, without adding anything. Blocking: call from a background thread.
     * The result goes to the confirm dialog; [commit] then adds it from the already downloaded text (no second download).
     */
    fun preview(url: String, name: String, insecure: Boolean = false): SubPreview {
        val u = url.trim()
        if (!validUrl(u)) return SubPreview(u, name, insecure, "", 0, 0, 0, 0, false, false, false, "Enter a valid https:// subscription URL (plain http:// is not allowed)")
        val old = Store.subs.firstOrNull { sameUrl(it.url, u) }
        val ins = insecure || old?.insecure == true
        val f = try { fetch(u, ins, old?.pin ?: "") } catch (e: Exception) {
            return SubPreview(u, name, ins, "", 0, 0, 0, 0, false, false, old != null, e.message ?: "Download failed",
                sslTrust = e is SslTrustException && !(ins && old?.pin?.isNotEmpty() == true))
        }
        val links = Store.extractLinks(f.body)
        if (links.isEmpty()) return SubPreview(u, name, ins, f.title, 0, 0, 0, f.expire, false, false, old != null, "No ajk:// links in this subscription")
        var servers = 0; var bad = 0; var wrong = 0; var notice = 0; var encrypted = false; var maxExp = 0L
        for (l in links) {
            if (isLocked(l)) encrypted = true
            try {
                val p = Profile.parse(l)
                if (!Store.allowedHere(p)) { bad++; wrong++; continue }
                if (p.notice) { notice++; if (p.exp > maxExp) maxExp = p.exp; continue }
                servers++
                if (p.exp > maxExp) maxExp = p.exp
            } catch (e: Exception) { bad++ }
        }
        val exp = if (f.expire > 0) f.expire else maxExp
        val expired = (servers == 0 && notice > 0) || (exp > 0 && System.currentTimeMillis() / 1000L >= exp)
        if (servers == 0 && notice == 0) {
            return SubPreview(u, name, ins, f.title, 0, bad, wrong, exp, encrypted, false, old != null,
                if (wrong > 0) "These links are locked to another device HWID" else "No valid server in this subscription")
        }
        return SubPreview(u, name, ins, f.title, servers, bad, wrong, exp, encrypted, expired, old != null, fetched = f)
    }

    /** Add the previewed subscription (after the user confirmed). Blocking. */
    fun commit(pv: SubPreview): SubResult {
        val f = pv.fetched ?: return SubResult(0, 0, 0, 0, 0, pv.error ?: "Nothing to add")
        Store.subs.firstOrNull { sameUrl(it.url, pv.url) }?.let { if (pv.insecure) it.insecure = true; return applyFetched(it, f, isNew = false) }
        val sub = Subscription(UUID.randomUUID().toString(), pv.url, pv.name.trim(), insecure = pv.insecure && pv.url.startsWith("https", true))
        return applyFetched(sub, f, isNew = true)
    }

    /** Add a new subscription and download it, without asking. Blocking: call from a background thread. */
    fun add(url: String, name: String, insecure: Boolean = false): SubResult {
        val pv = preview(url, name, insecure)
        if (pv.error != null) return SubResult(0, 0, 0, 0, 0, pv.error, sslTrust = pv.sslTrust)
        return commit(pv)
    }

    /** Re-download one subscription: its old servers are replaced by the new list. Blocking. */
    fun update(sub: Subscription): SubResult = apply(sub, isNew = false)

    private fun apply(sub: Subscription, isNew: Boolean): SubResult {
        val f = try { fetch(sub.url, sub.insecure, sub.pin) } catch (e: Exception) {
            val msg = e.message ?: "Download failed"
            // an older panel answers an expired subscription with 403 "Subscription expired": show the same text entry
            if (!isNew && isExpiredMsg(msg)) return markExpired(sub)
            return SubResult(0, 0, 0, 0, 0, msg, sslTrust = e is SslTrustException && !(sub.insecure && sub.pin.isNotEmpty()))
        }
        return applyFetched(sub, f, isNew)
    }

    private fun applyFetched(sub: Subscription, f: Fetched, isNew: Boolean): SubResult {
        if (sub.insecure && sub.pin.isEmpty() && f.fp.isNotEmpty()) sub.pin = f.fp          // trust on first use
        if (Store.extractLinks(f.body).isEmpty()) return SubResult(0, 0, 0, 0, 0, "No ajk:// links in this subscription")
        synchronized(Store) {
            if (sub.name.isBlank()) sub.name = f.title.ifBlank { "Subscription" }      // the container is called "Subscription" unless the provider names it
            val old = Store.servers.filter { it.subId == sub.id }
            // a NEW subscription shows on top of the list; an update keeps the place its servers already had
            val at = if (isNew) 0 else Store.servers.indexOfFirst { it.subId == sub.id }.coerceAtLeast(0)
            Store.servers.removeAll(old.toSet())
            // every subscription gets its own folder (reused on update, re-created if the user deleted it)
            // the folder follows the subscription by id, so renaming the folder in the app never creates a second one
            // a NEW subscription never reuses a folder that already has its name: "A" exists -> "A (1)", "A (2)", ...
            val existing = if (isNew) null
                else Store.group(sub.groupId) ?: Store.groups.firstOrNull { gr -> gr.name.equals(sub.name, true) && Store.subs.none { o -> o.id != sub.id && o.groupId == gr.id } }
            val g = existing ?: Store.addGroup(uniqueGroupName(sub.name), top = true)      // a new subscription folder is the first one in the bar
            sub.groupId = g.id
            sub.name = g.name
            // importing / updating a subscription keeps the server the user selected
            val r = Store.importText(f.body, subId = sub.id, defaultExp = f.expire, groupId = g.id, insertAt = at)
            if (r.added == 0) {
                // nothing usable (all bound to another device, or invalid): keep what the user had
                Store.servers.addAll(at.coerceIn(0, Store.servers.size), old)       // back where they were
                if (existing == null) Store.removeGroup(g.id)
                Store.save()
                return SubResult(0, 0, r.invalid, Store.wrongDevice, f.expire,
                    if (Store.wrongDevice > 0) "These links are locked to another device HWID" else "No valid server in this subscription")
            }
            if (Store.subs.none { it.id == sub.id }) Store.subs.add(sub)
            sub.lastOk = System.currentTimeMillis()
            val mine = Store.servers.filter { it.subId == sub.id }
            sub.encrypted = Store.extractLinks(f.body).any { isLocked(it) }
            sub.expired = mine.isNotEmpty() && mine.all { it.profile.notice }
            // end date: the panel header, else the latest date written in the links themselves
            sub.expire = if (f.expire > 0) f.expire else (mine.maxOfOrNull { it.profile.exp } ?: 0L)
            // the servers that were there before are still the same ones for the app: selected, connected (also when the provider
            // changed a name, the end date, or the address behind a name)
            keepIds(old, mine)
            // the text entry "Subscription expired" is never the selected server while a real one exists
            val cur = Store.find(Store.selectedId)
            if (cur == null || cur.profile.notice) Store.selectedId = (Store.servers.firstOrNull { !it.profile.notice } ?: Store.servers.firstOrNull())?.id
            Store.save()
            return SubResult(r.added, old.size, r.invalid, Store.wrongDevice, sub.expire, expired = sub.expired, encrypted = sub.encrypted)
        }
    }

    /**
     * An update downloads every server anew. One that was in the list before stays the same entry (id, last ping): first by its
     * settings, then by its name. A new id each time took the "selected" and "connected" marks away and let the first server get them.
     */
    internal fun keepIds(old: List<ServerEntry>, fresh: List<ServerEntry>) {
        val left = old.filter { !it.profile.notice }.toMutableList()
        val open = fresh.filter { !it.profile.notice }.toMutableList()
        fun pass(same: (ServerEntry, ServerEntry) -> Boolean) {
            val it = open.iterator()
            while (it.hasNext()) {
                val n = it.next()
                val o = left.firstOrNull { x -> same(x, n) } ?: continue
                left.remove(o)
                it.remove()
                o.profile = n.profile
                o.groupId = n.groupId
                o.subId = n.subId
                val at = Store.servers.indexOf(n)
                if (at >= 0) Store.servers[at] = o
            }
        }
        // two servers with the same settings: the name decides
        pass { o, n -> o.profile.name == n.profile.name && Store.linkKey(o.profile) == Store.linkKey(n.profile) }
        pass { o, n -> Store.linkKey(o.profile) == Store.linkKey(n.profile) }
        pass { o, n -> o.profile.name == n.profile.name }
    }

    /** [base] when no folder has that name, else "base (1)", "base (2)", ... */
    private fun uniqueGroupName(base: String): String {
        val b = base.trim().ifEmpty { "Subscription" }
        if (!Store.groupExists(b)) return b
        var n = 1
        while (Store.groupExists("$b ($n)")) n++
        return "$b ($n)"
    }

    // ------------------------------------------------------------------ expiry
    /** The one text entry that replaces every server of an expired subscription (never connects, no latency / edit / share). */
    private fun noticeProfile(exp: Long): Profile {
        val name = java.net.URLEncoder.encode(expiredText(exp), "UTF-8").replace("+", "%20")
        return Profile.parse("ajk://expired@expired.invalid:80?type=ws&security=none&path=%2Fajk&lock=1&notice=1&exp=${if (exp > 0) exp else 1}#$name")
    }

    /** Change ALL servers of [sub] into the text "Subscription expired · date". The next update brings them back if it was renewed. */
    fun markExpired(sub: Subscription): SubResult {
        synchronized(Store) {
            val old = Store.servers.filter { it.subId == sub.id }
            val exp = if (sub.expire > 0) sub.expire else (old.maxOfOrNull { it.profile.exp } ?: 0L)
            val gid = Store.group(sub.groupId)?.id
            val at = Store.servers.indexOfFirst { it.subId == sub.id }.coerceAtLeast(0)
            Store.servers.removeAll(old.toSet())
            Store.add(noticeProfile(exp), select = false, groupId = gid, at = at).subId = sub.id
            sub.expire = exp
            sub.expired = true
            // never leave the text entry selected while a real server exists
            val cur = Store.find(Store.selectedId)
            if (cur == null || cur.profile.notice) Store.selectedId = (Store.servers.firstOrNull { !it.profile.notice } ?: Store.servers.firstOrNull())?.id
            Store.save()
            return SubResult(0, old.size, 0, 0, exp, expired = true, encrypted = sub.encrypted)
        }
    }

    private val lastTry = HashMap<String, Long>()

    /**
     * Subscriptions that need an automatic update now: every subscription once per hour, plus the ones whose end date has passed,
     * plus the ones that show "expired" and may have been renewed.
     */
    private fun due(now: Long): List<Subscription> = Store.subs.filter { s ->
        val tried = now - (lastTry[s.id] ?: 0L)
        val passed = s.expire > 0 && now >= s.expire
        val recheck = s.expired && tried >= RECHECK_SEC
        val hourly = !s.expired && now - s.lastOk / 1000L >= AUTO_SEC && tried >= RETRY_SEC
        (passed && !s.expired && tried >= 60L) || recheck || hourly
    }

    private const val AUTO_SEC = 60 * 60L          // automatic update every 1 hour
    private const val RETRY_SEC = 5 * 60L          // after a failed automatic update, try again after 5 minutes
    private const val RECHECK_SEC = 15 * 60L

    /** [updated] = subscriptions downloaded again, [stateChanged] = ones that just expired or were just renewed. */
    /** [ok]: subscriptions downloaded fine (name, real servers) - shown as "Update successful" after the hourly check. */
    class AutoResult(val updated: Int, val stateChanged: Int, val ok: List<Pair<String, Int>> = emptyList())

    /** Unix seconds of the next subscription end date still in the future, 0 = none (used to schedule the next check). */
    fun nextExpiry(): Long {
        val now = System.currentTimeMillis() / 1000L
        return Store.subs.filter { it.expire > now && !it.expired }.minOfOrNull { it.expire } ?: 0L
    }

    /**
     * Automatic update, run when the app opens / returns and then by a timer: every subscription is downloaded again once per hour
     * (its old servers are replaced by the new list). A subscription whose end date has passed and whose update fails, or is still
     * expired, becomes the text "Subscription expired · date". A failed hourly update (no network, ...) leaves the list alone.
     * Blocking: background thread.
     */
    fun autoUpdate(): AutoResult {
        val now = System.currentTimeMillis() / 1000L
        var updated = 0
        var state = 0
        val ok = ArrayList<Pair<String, Int>>()
        for (sub in due(now)) {
            lastTry[sub.id] = now
            val wasExpired = sub.expired
            val passed = sub.expire > 0 && now >= sub.expire
            val r = update(sub)
            if (r.error != null) {
                // "Server says: Device limit reached" etc. is not an expiry: leave the list alone
                val other = r.error.startsWith("Server says", true) && !r.error.contains("expired", true)
                if (!wasExpired && passed && !other) { markExpired(sub); updated++; state++ }
                continue
            }
            updated++
            if (wasExpired != sub.expired) state++                       // expired just now, or renewed (real servers are back)
            if (!sub.expired) ok.add(sub.name to Store.servers.count { it.subId == sub.id && !it.profile.notice })
        }
        return AutoResult(updated, state, ok)
    }

    /** Remove a subscription and the servers it brought in. */
    fun remove(sub: Subscription) {
        synchronized(Store) {
            Store.servers.removeAll { it.subId == sub.id }
            Store.subs.removeAll { it.id == sub.id }
            // the subscription's folder goes too (its servers are already gone)
            val gid = Store.group(sub.groupId)?.id ?: Store.groups.firstOrNull { it.name.equals(sub.name, true) && Store.servers.none { s -> s.groupId == it.id } }?.id
            if (gid != null) Store.removeGroup(gid)
            if (Store.find(Store.selectedId) == null) Store.selectedId = Store.servers.firstOrNull()?.id
            Store.save()
        }
    }
}
