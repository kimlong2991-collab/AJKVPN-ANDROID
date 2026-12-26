package com.ajkvpn.kh

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import com.ajkvpn.kh.core.Profile
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.Executors

/** A server in the list. [pingMs] is runtime only (not saved). */
class ServerEntry(val id: String, var profile: Profile, var pingMs: Int = PING_NONE, var groupId: String? = null, var subId: String? = null) {
    /** A latency test is queued / running. The last measured ms stays on screen meanwhile (no "..." flicker). */
    @Volatile var testing = false
    companion object {
        const val PING_NONE = -1
        const val PING_TESTING = -2
        const val PING_FAILED = -3
    }
}

/**
 * A saved subscription URL. [lastOk] = unix ms of the last successful update, 0 = never.
 * [expire] = unix seconds when the subscription ends (0 = unknown / never), [encrypted] = its links were ajk://L1.… locked links,
 * [expired] = the servers were replaced by the text entry "Subscription expired · date".
 */
class Subscription(val id: String, var url: String, var name: String, var lastOk: Long = 0,
                   var insecure: Boolean = false, var pin: String = "", var groupId: String? = null,
                   var expire: Long = 0, var encrypted: Boolean = false, var expired: Boolean = false,
                   /** the container in the "All" list is folded: its servers are hidden */
                   var collapsed: Boolean = false)

/** A folder of servers. */
class ServerGroup(val id: String, var name: String)

data class ImportResult(val added: Int, val duplicates: Int, val invalid: Int, val newIds: List<String> = emptyList())

object Store {
    /** A server that came from an encrypted subscription (ajk://L1 / L2 links): it cannot be deleted one by one (remove the whole subscription instead). */
    fun noDelete(e: ServerEntry): Boolean {
        val sid = e.subId ?: return false
        return e.profile.lock || subs.any { it.id == sid && it.encrypted }
    }

    private const val PREFS = "ajkvpn"
    private const val KEY_SERVERS = "servers"
    private const val KEY_SELECTED = "selected"
    private const val KEY_DNS1 = "dns1"
    private const val KEY_DNS2 = "dns2"
    private const val KEY_LAN = "bypass_lan"
    private const val KEY_WARP = "cloudflare_warp"
    private const val KEY_SHARE = "share_hotspot"
    private const val KEY_CC = "congestion"
    private const val KEY_DNSCACHE = "dns_cache"
    private const val KEY_SMART = "smart_connect"
    private const val KEY_MUX = "mux"
    private const val KEY_MUXN = "mux_sessions"
    private const val KEY_QUIC = "quic"
    private const val KEY_DNSON = "dns_on"
    private const val KEY_DEVICE = "device_uuid"
    private const val KEY_DKPRIV = "device_key_priv"
    private const val KEY_DKPUB = "device_key_pub"
    private const val KEY_GROUPS = "groups"
    private const val KEY_GROUP = "cur_group"
    private const val KEY_SUBS = "subscriptions"
    private const val KEY_CONSENT = "vpn_consent_version"
    private const val KEY_CONSENT_AT = "vpn_consent_at"

    /** Bump when the VPN data disclosure changes in a material way: the user is then asked again. */
    const val CONSENT_VERSION = 1

    private val LINK_RE = Regex("(?:ajk|vless|vmess)://[^\\s\"'<>]+", RegexOption.IGNORE_CASE)

    private lateinit var prefs: SharedPreferences
    // The lists are filled by loadData() on a background thread right after the app starts, so the first screen never waits for
    // the Keystore / link decryption. Reading them before that is still safe: the getter waits for the load (only if really needed).
    private val _servers = ArrayList<ServerEntry>()
    private val _groups = ArrayList<ServerGroup>()
    private val _subs = ArrayList<Subscription>()
    val servers: ArrayList<ServerEntry> get() { ensureLoaded(); return _servers }
    val groups: ArrayList<ServerGroup> get() { ensureLoaded(); return _groups }
    val subs: ArrayList<Subscription> get() { ensureLoaded(); return _subs }

    @Volatile private var loaded = false
    private val pendingLock = Any()
    private val pending = ArrayList<() -> Unit>()

    /** True once servers, folders and subscriptions are in memory. */
    val isLoaded: Boolean get() = loaded

    /** Loads the server list (blocking). Cheap when already loaded. Call it from a background thread. */
    fun ensureLoaded() {
        if (loaded) return
        synchronized(this) { if (!loaded) loadData() }
    }

    /** Starts loading in the background (no wait). */
    fun loadAsync() {
        if (!loaded) io.execute { try { ensureLoaded() } catch (e: Exception) { android.util.Log.e("AJK", "load failed", e) } }
    }

    /** Runs [cb] on the main thread as soon as the list is loaded (immediately, on the caller's thread, if it already is). */
    fun whenLoaded(cb: () -> Unit) {
        synchronized(pendingLock) { if (!loaded) { pending.add(cb); return } }
        cb()
    }

    /** Folder shown in the list; null = "All". */
    var currentGroup: String? = null
    val io = Executors.newCachedThreadPool()

    var selectedId: String? = null
    var dns1: String = ""
    var dns2: String = ""
    var bypassLan: Boolean = true
    /** Cloudflare WARP behind the server: phone -> server -> WARP (Warp.kt). */
    var warp: Boolean = false
    /** WARP model: false = WireGuard, true = usque (MASQUE). */
    var warpUsque: Boolean = false
    /** Proxy for the guests of this phone's hotspot. */
    var shareHotspot: Boolean = false
    /** Root mode: hotspot guests are routed (no proxy) and the VPN comes back when the phone kills the cleared app. */
    var rootMode: Boolean = false

    /** The server the VPN is on with; stays when the app is killed, so the service can carry on. Null = switched off. */
    var resumeId: String?
        get() = prefs.getString("resume_id", null)
        set(v) { prefs.edit().putString("resume_id", v).apply() }

    /** Root rules were set and not removed yet. */
    var rootRules: Boolean
        get() = prefs.getBoolean("root_rules", false)
        set(v) { prefs.edit().putBoolean("root_rules", v).apply() }

    /** TCP congestion control requested from the server: 0 = server default, 1 = BBR, 2 = CUBIC, 3 = BBR v2, 4 = BBR v3. */
    var congestion: Int = CC_BBR3
    var dnsCache: Boolean = true
    // ---- UDP transport (UdpSheet): 0 = automatic
    /** Port hopping: 0 = every packet, > 0 = every n seconds, -1 = off. */
    var udpHop: Int = 0
    var udpUp: Int = 0
    var udpDown: Int = 0
    var udpMtu: Int = 0
    /** Receive window in MB: the largest, and what a connection starts with. */
    var udpWinMax: Int = 0
    var udpWinLow: Int = 0
    var udpIdle: Int = 30
    var udpPmtud: Boolean = true

    private fun loadUdp() {
        udpHop = prefs.getInt("udp_hop", 0).coerceIn(-1, 300)
        udpUp = prefs.getInt("udp_up", 0).coerceIn(0, 10_000)
        udpDown = prefs.getInt("udp_down", 0).coerceIn(0, 10_000)
        udpMtu = prefs.getInt("udp_mtu", 0).let { if (it in 1280..1500) it else 0 }
        udpWinMax = prefs.getInt("udp_win_max", 0).coerceIn(0, 64)
        udpWinLow = prefs.getInt("udp_win_low", 0).coerceIn(0, 64)
        udpIdle = prefs.getInt("udp_idle", 30).coerceIn(10, 300)
        udpPmtud = prefs.getBoolean("udp_pmtud", true)
        applyUdp()
    }

    private fun applyUdp() {
        com.ajkvpn.kh.core.AjkUdp.hop = udpHop
        com.ajkvpn.kh.core.AjkUdp.upMbps = udpUp
        com.ajkvpn.kh.core.AjkUdp.downMbps = udpDown
        com.ajkvpn.kh.core.AjkUdp.mtu = udpMtu
        com.ajkvpn.kh.core.AjkUdp.windowMax = udpWinMax
        com.ajkvpn.kh.core.AjkUdp.windowLow = udpWinLow
        com.ajkvpn.kh.core.AjkUdp.idleSec = udpIdle
        com.ajkvpn.kh.core.AjkUdp.pmtud = udpPmtud
    }

    fun saveUdp() {
        prefs.edit().putInt("udp_hop", udpHop).putInt("udp_up", udpUp).putInt("udp_down", udpDown).putInt("udp_mtu", udpMtu)
            .putInt("udp_win_max", udpWinMax).putInt("udp_win_low", udpWinLow).putInt("udp_idle", udpIdle).putBoolean("udp_pmtud", udpPmtud).apply()
        applyUdp()
    }

    fun resetUdp() {
        udpHop = 0; udpUp = 0; udpDown = 0; udpMtu = 0; udpWinMax = 0; udpWinLow = 0; udpIdle = 30; udpPmtud = true
        saveUdp()
    }

    /** Smart connect: "Connect" tests the servers and takes the fastest one that works; a server that stops working is replaced. */
    var smartConnect: Boolean = false
    /** AJK-MUX (XTCP / XUDP): app connections share a few warm tunnels. Old servers are detected and get the old way. */
    var mux: Boolean = true
    /** Parallel mux tunnels: 2, 4 or 8. */
    var muxSessions: Int = 4
    /** QUIC / HTTP3 (UDP 443) through the tunnel instead of refusing it so apps use TCP. */
    var quic: Boolean = false
    var dnsOn: Boolean = false                 // true = use the custom dns1 / dns2, false = no DNS server is set at all

    /** This install's own ID, AJK-XXXX-XXXX-XXXX-XXXX (shown in Settings). Locked links can be bound to it. */
    var deviceUuid: String = ""
        private set

    private fun newDeviceUuid(): String {
        val a = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        val r = java.security.SecureRandom()
        val sb = StringBuilder("AJK")
        for (i in 0 until 16) { if (i % 4 == 0) sb.append('-'); sb.append(a[r.nextInt(32)]) }
        return sb.toString()
    }

    /** True when [p] may be used on this device (not bound, or bound to this device's UUID). */
    fun allowedHere(p: Profile) = p.bind.isEmpty() || p.bind == deviceUuid

    const val CC_DEFAULT = 0
    const val CC_BBR = 1
    const val CC_CUBIC = 2
    const val CC_BBR2 = 3
    const val CC_BBR3 = 4

    /** Fast part: settings only (a few preference reads). The heavy part (servers, subscriptions, keys) is [loadData]. */
    @Synchronized
    fun init(ctx: Context) {
        if (::prefs.isInitialized) return
        prefs = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        // self-signed servers: the certificate seen on first use is remembered (SHA-256) and must not change
        com.ajkvpn.kh.core.TlsPins.setBackend(object : com.ajkvpn.kh.core.TlsPins.Backend {
            override fun get(key: String): String? = prefs.getString("pin:$key", null)
            override fun put(key: String, fingerprint: String) { prefs.edit().putString("pin:$key", fingerprint).apply() }
            override fun remove(key: String) { prefs.edit().remove("pin:$key").apply() }
        })
        currentGroup = prefs.getString(KEY_GROUP, null)          // checked against the folders in loadData()
        selectedId = prefs.getString(KEY_SELECTED, null)         // checked against the servers in loadData()
        dns1 = prefs.getString(KEY_DNS1, dns1) ?: dns1
        dns2 = prefs.getString(KEY_DNS2, dns2) ?: dns2
        bypassLan = prefs.getBoolean(KEY_LAN, true)
        warp = prefs.getBoolean(KEY_WARP, false)
        warpUsque = prefs.getBoolean("warp_usque", false)
        // First install (nothing saved yet): hotspot sharing off, BBR v3 (servers without it use BBR). Updates keep the
        // user's own choice.
        shareHotspot = prefs.getBoolean(KEY_SHARE, false)
        rootMode = prefs.getBoolean("root_mode", false)
        congestion = prefs.getInt(KEY_CC, CC_BBR3).let { if (it in 0..4) it else CC_BBR3 }
        dnsCache = prefs.getBoolean(KEY_DNSCACHE, true)
        loadUdp()
        smartConnect = prefs.getBoolean(KEY_SMART, false)        // off until the user turns it on
        mux = prefs.getBoolean(KEY_MUX, true)
        muxSessions = prefs.getInt(KEY_MUXN, 4).let { if (it == 2 || it == 4 || it == 8) it else 4 }
        quic = prefs.getBoolean(KEY_QUIC, false)
        dnsOn = prefs.getBoolean(KEY_DNSON, false)
        // First install only (nothing saved yet): DNS switch on with Google DNS. Updates keep the user's own choice.
        if (!prefs.contains(KEY_DEVICE) && !prefs.contains(KEY_SERVERS) && !prefs.contains(KEY_DNSON)) {
            dnsOn = true; dns1 = "8.8.8.8"; dns2 = "8.8.4.4"
            prefs.edit().putBoolean(KEY_DNSON, true).putString(KEY_DNS1, dns1).putString(KEY_DNS2, dns2).apply()
        }
        // Upgrades from old versions: the old defaults (8.8.8.8 + 1.1.1.1) are cleared once. With the DNS switch off
        // (or no valid DNS typed in) the app uses the VPS's own IP as the DNS server on DNS / DNS2 servers (see AjkVpnService).
        if (!prefs.getBoolean("dns_ipvps_v1", false)) {
            if (dns1.trim() == "8.8.8.8" && dns2.trim() == "1.1.1.1") {
                dnsOn = false; dns1 = ""; dns2 = ""
                prefs.edit().putBoolean(KEY_DNSON, false).putString(KEY_DNS1, "").putString(KEY_DNS2, "").apply()
            }
            prefs.edit().putBoolean("dns_ipvps_v1", true).apply()
        }
        deviceUuid = prefs.getString(KEY_DEVICE, null) ?: newDeviceUuid().also { prefs.edit().putString(KEY_DEVICE, it).apply() }
    }

    /** Heavy part (Keystore decrypt + parsing every link). Runs once, under the Store lock, normally on a background thread. */
    private fun loadData() {
        val rawSubs = prefs.getString(KEY_SUBS, null)
        val rawServers = prefs.getString(KEY_SERVERS, null)
        val rawDkPriv = prefs.getString(KEY_DKPRIV, null)
        val subsJson = SecureStore.decrypt(rawSubs) ?: "[]"
        val serversJson = SecureStore.decrypt(rawServers) ?: "[]"
        _servers.clear()
        _groups.clear()
        _subs.clear()
        try {
            val sa = JSONArray(subsJson)
            for (i in 0 until sa.length()) {
                val o = sa.getJSONObject(i)
                _subs.add(Subscription(o.getString("id"), o.getString("url"), o.optString("name", "Subscription"), o.optLong("ok", 0),
                    o.optBoolean("insecure", false), o.optString("pin", ""), o.optString("gid", "").ifEmpty { null },
                    o.optLong("exp", 0), o.optBoolean("enc", false), o.optBoolean("expired", false), o.optBoolean("col", false)))
            }
        } catch (e: Exception) { /* no subscriptions */ }
        try {
            val ga = JSONArray(prefs.getString(KEY_GROUPS, "[]"))
            for (i in 0 until ga.length()) {
                val o = ga.getJSONObject(i)
                _groups.add(ServerGroup(o.getString("id"), o.getString("name")))
            }
        } catch (e: Exception) { /* no groups */ }
        try {
            val arr = JSONArray(serversJson)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                try {
                    val gid = o.optString("group", "").ifEmpty { null }?.takeIf { g -> _groups.any { it.id == g } }
                    val sid = o.optString("sub", "").ifEmpty { null }?.takeIf { x -> _subs.any { it.id == x } }
                    _servers.add(ServerEntry(o.getString("id"), Profile.parse(o.getString("link")), groupId = gid, subId = sid))
                } catch (e: Exception) { /* skip corrupt entry */ }
            }
        } catch (e: Exception) { /* empty list */ }
        currentGroup = currentGroup?.takeIf { g -> _groups.any { it.id == g } }
        // this install's own key pair for L2 locked links (the private part stays in app-private storage)
        if (!com.ajkvpn.kh.core.DeviceKey.load(SecureStore.decrypt(rawDkPriv), prefs.getString(KEY_DKPUB, null))) {
            val k = com.ajkvpn.kh.core.DeviceKey.generate()
            prefs.edit().putString(KEY_DKPRIV, SecureStore.encrypt(k[0])).putString(KEY_DKPUB, k[1]).apply()
        }
        if (_servers.none { it.id == selectedId }) selectedId = _servers.firstOrNull()?.id
        // upgrade from older versions: re-save secrets encrypted (only when the Keystore works on this device)
        if (SecureStore.available()) {
            if (rawDkPriv != null && !SecureStore.isEncrypted(rawDkPriv) && SecureStore.decrypt(rawDkPriv) != null)
                prefs.edit().putString(KEY_DKPRIV, SecureStore.encrypt(rawDkPriv)).apply()
            if ((rawServers != null && !SecureStore.isEncrypted(rawServers)) || (rawSubs != null && !SecureStore.isEncrypted(rawSubs))) saveNow()
        }
        val run: List<() -> Unit>
        synchronized(pendingLock) {
            loaded = true
            run = ArrayList(pending)
            pending.clear()
        }
        if (run.isNotEmpty()) android.os.Handler(android.os.Looper.getMainLooper()).post { run.forEach { it() } }
    }

    // ------------------------------------------------------------------ VPN disclosure consent
    /** True when the user accepted the current VPN data disclosure. The VPN never starts without it. */
    @Synchronized
    fun hasConsent(): Boolean = ::prefs.isInitialized && prefs.getInt(KEY_CONSENT, 0) >= CONSENT_VERSION

    @Synchronized
    fun giveConsent() {
        prefs.edit().putInt(KEY_CONSENT, CONSENT_VERSION).putLong(KEY_CONSENT_AT, System.currentTimeMillis()).apply()
    }

    /** Forget a pinned self-signed certificate (the server was edited or deleted). */
    fun forgetPin(p: Profile) {
        com.ajkvpn.kh.core.TlsPins.forget(p.serverName(), p.port)
    }

    @Synchronized
    fun save() {
        ensureLoaded()                                  // never write the (still empty) lists over the saved ones
        saveNow()
    }

    private fun saveNow() {
        val arr = JSONArray()
        for (s in _servers) {
            val o = JSONObject().put("id", s.id).put("link", s.profile.toLink())
            s.groupId?.let { o.put("group", it) }
            s.subId?.let { o.put("sub", it) }
            arr.put(o)
        }
        val ga = JSONArray()
        for (g in _groups) ga.put(JSONObject().put("id", g.id).put("name", g.name))
        val sb = JSONArray()
        for (x in _subs) sb.put(JSONObject().put("id", x.id).put("url", x.url).put("name", x.name).put("ok", x.lastOk)
            .put("insecure", x.insecure).put("pin", x.pin).put("gid", x.groupId ?: "")
            .put("exp", x.expire).put("enc", x.encrypted).put("expired", x.expired).put("col", x.collapsed))
        prefs.edit()
            .putString(KEY_SUBS, SecureStore.encrypt(sb.toString()))
            .putString(KEY_SERVERS, SecureStore.encrypt(arr.toString()))
            .putString(KEY_GROUPS, ga.toString())
            .putString(KEY_GROUP, currentGroup)
            .putString(KEY_SELECTED, selectedId)
            .putString(KEY_DNS1, dns1)
            .putString(KEY_DNS2, dns2)
            .putBoolean(KEY_LAN, bypassLan)
            .putBoolean(KEY_WARP, warp)
            .putBoolean("warp_usque", warpUsque)
            .putBoolean(KEY_SHARE, shareHotspot)
            .putBoolean("root_mode", rootMode)
            .putInt(KEY_CC, congestion)
            .putBoolean(KEY_DNSCACHE, dnsCache)
            .putBoolean(KEY_SMART, smartConnect)
            .putBoolean(KEY_MUX, mux)
            .putInt(KEY_MUXN, muxSessions)
            .putBoolean(KEY_QUIC, quic)
            .putBoolean(KEY_DNSON, dnsOn)
            .apply()
    }

    fun find(id: String?): ServerEntry? = if (id == null) null else servers.firstOrNull { it.id == id }

    fun selected(): ServerEntry? = find(selectedId)

    /** New servers land in the folder that is open (or [groupId]) and show on TOP of the list (at = 0) unless [at] says otherwise. */
    fun add(p: Profile, select: Boolean = false, groupId: String? = currentGroup, at: Int = 0): ServerEntry {
        val e = ServerEntry(UUID.randomUUID().toString(), p, groupId = groupId)
        servers.add(at.coerceIn(0, servers.size), e)
        if (select || selectedId == null) selectedId = e.id
        save()
        return e
    }

    fun remove(id: String) {
        find(id)?.let { forgetPin(it.profile) }
        servers.removeAll { it.id == id }
        if (selectedId == id) selectedId = servers.firstOrNull()?.id
        save()
    }

    // ------------------------------------------------------------------ groups
    fun group(id: String?): ServerGroup? = if (id == null) null else groups.firstOrNull { it.id == id }

    fun groupExists(name: String, except: String? = null) =
        groups.any { it.id != except && it.name.equals(name.trim(), ignoreCase = true) }

    /** [top] = the new folder is the first one in the folder bar (used for a new subscription), else it goes last. */
    fun addGroup(name: String, top: Boolean = false): ServerGroup {
        val g = ServerGroup(UUID.randomUUID().toString(), name.trim())
        if (top) groups.add(0, g) else groups.add(g)
        save()
        return g
    }

    fun renameGroup(id: String, name: String) {
        group(id)?.name = name.trim()
        subs.firstOrNull { it.groupId == id }?.name = name.trim()        // a subscription folder: the subscription takes the new name
        save()
    }

    /** Deleting a group never deletes servers: they go back to "no group". */
    fun removeGroup(id: String) {
        for (s in servers) if (s.groupId == id) s.groupId = null
        groups.removeAll { it.id == id }
        if (currentGroup == id) currentGroup = null
        save()
    }

    /** Undo of [removeGroup]. */
    fun restoreGroup(g: ServerGroup, index: Int, memberIds: Collection<String>) {
        if (groups.none { it.id == g.id }) groups.add(index.coerceIn(0, groups.size), g)
        for (s in servers) if (s.id in memberIds) s.groupId = g.id
        save()
    }

    /** A folder that belongs to a subscription: its servers cannot leave and no other server can join. */
    fun isSubGroup(id: String?): Boolean = id != null && subs.any { it.groupId == id }

    fun moveToGroup(ids: Collection<String>, groupId: String?) {
        val gid = if (groupId != null && group(groupId) == null) null else groupId
        if (isSubGroup(gid)) return                                   // nothing can be moved INTO a subscription folder
        for (s in servers) if (s.id in ids && s.subId == null) s.groupId = gid   // subscription servers never move out
        save()
    }

    /** Servers in a folder (null = all of them). */
    fun count(groupId: String?): Int = if (groupId == null) servers.size else servers.count { it.groupId == groupId }

    /** What the list shows right now. */
    fun visible(): List<ServerEntry> {
        val g = currentGroup ?: return servers.toList()
        return servers.filter { it.groupId == g }
    }

    /** Off = empty (see AjkVpnService.vpsDns); on = only the valid ones typed in Settings. */
    fun dnsServers(): List<String> {
        if (!dnsOn) return emptyList()
        val re = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")
        return listOf(dns1.trim(), dns2.trim()).filter { re.matches(it) }
    }

    // ------------------------------------------------------------------ import / export
    fun extractLinks(text: String): List<String> {
        var links = LINK_RE.findAll(text)
            .map { it.value.substringBefore("](").trimEnd(',', ';', ')', '.', ']') }
            .toList()
        if (links.isEmpty()) {
            // some people share a base64 blob containing the links
            val decoded = try {
                String(Base64.decode(text.trim(), Base64.DEFAULT or Base64.URL_SAFE), Charsets.UTF_8)
            } catch (e: Exception) { null }
            if (decoded != null) links = LINK_RE.findAll(decoded).map { it.value }.toList()
        }
        return links
    }

    /** A server's link without its name and expiry: the same server stays the same after renaming ("AJK (1)") or a subscription end date. */
    internal fun linkKey(p: Profile): String { val c = p.copy(); c.name = ""; c.exp = 0L; return c.toLink() }

    fun hasNewLinks(text: String): Boolean {
        val known = servers.map { linkKey(it.profile) }.toSet()
        return extractLinks(text).any { l ->
            try { linkKey(Profile.parse(l)) !in known } catch (e: Exception) { false }
        }
    }

    /** How many links of the last import were refused because they are bound to another device UUID. */
    @Volatile var wrongDevice = 0

    /** "AJK" taken -> "AJK (1)", then "AJK (2)" ...; a name that is already numbered ("AJK (1)") is counted up from its base. */
    fun uniqueName(name: String): String {
        val n = name.trim().ifEmpty { "AJK" }
        val taken = servers.map { it.profile.name.trim().lowercase() }.toSet()
        if (n.lowercase() !in taken) return n
        val base = n.replace(Regex("\\s*\\(\\d+\\)$"), "").ifEmpty { n }
        var i = 1
        while ("$base ($i)".lowercase() in taken) i++
        return "$base ($i)"
    }

    /**
     * Imports every ajk:// link in [text]. A link that is already in the list is imported again under a numbered name
     * ("AJK (1)"); the same link twice inside one text is only taken once.
     */
    /**
     * The server the user picked (or is connected to) stays selected, whatever is imported: clipboard, QR, link or subscription.
     * Only when nothing usable is selected (empty list, "Subscription expired" entry) does the first new server get it.
     */
    fun importText(text: String, subId: String? = null, defaultExp: Long = 0L, groupId: String? = currentGroup, insertAt: Int = 0): ImportResult {
        wrongDevice = 0
        val newIds = ArrayList<String>()
        var added = 0
        var dup = 0
        var bad = 0
        val batch = HashSet<String>()
        for (l in extractLinks(text)) {
            try {
                val p = Profile.parse(l)
                if (!allowedHere(p)) { bad++; wrongDevice++; continue }          // locked link made for another device UUID
                if (!batch.add(p.toLink())) { dup++; continue }
                // subscription header expiry only fills links that carry no expiry of their own
                if (defaultExp > 0 && p.exp == 0L) p.exp = defaultExp
                p.name = uniqueName(p.name)
                // new servers go on TOP of the list, in the order of the import (first link = first card)
                val e = add(p, groupId = groupId, at = insertAt + added)
                e.subId = subId
                newIds.add(e.id)
                added++
            } catch (e: Exception) { bad++ }
        }
        if (subId == null && selected()?.profile?.notice != false)
            newIds.firstOrNull { find(it)?.profile?.notice == false }?.let { selectedId = it; save() }
        if (subId != null) save()                    // subId is set after add(), persist it
        return ImportResult(added, dup, bad, newIds)
    }

    fun exportAll(): String = servers.filter { !it.profile.lock }.joinToString("\n") { it.profile.toLink(true) }

    // ------------------------------------------------------------------ latency test

    /** Latency tests run a few at a time (a long list used to open hundreds of sockets at once and fail / lag). */
    private val pingPool = java.util.concurrent.ThreadPoolExecutor(
        8, 8, 20L, java.util.concurrent.TimeUnit.SECONDS, java.util.concurrent.LinkedBlockingQueue()
    ).apply { allowCoreThreadTimeOut(true) }
    private val foreignPing = java.util.concurrent.Semaphore(3)
    /** Full AJK handshake to the server and on to 1.1.1.1:443; result goes to [entry].pingMs. */
    fun ping(entry: ServerEntry, done: () -> Unit) {
        if (entry.profile.notice) return                         // text entry ("Subscription expired"): nothing to test
        if (entry.testing) return                                // already queued / running
        entry.testing = true
        if (entry.pingMs < 0) entry.pingMs = ServerEntry.PING_TESTING      // keep an existing ms value visible while re-testing
        done()
        val p = entry.profile.copy()
        pingPool.execute {
            // another VPN (V2Box ...) connected: the test crosses its tunnel too. Few at a time (it throttles a burst of new
            // connections), one full try, and if the end-to-end probe does not get through, the plain TCP time to the server is shown.
            val foreign = com.ajkvpn.kh.core.RealNet.foreignVpnActive()
            val limit = if (foreign) 10000 else 6000
            var ms = ServerEntry.PING_FAILED
            if (foreign) foreignPing.acquireUninterruptibly()
            try {
                val c = com.ajkvpn.kh.core.AjkClient(p)
                try {
                    // real round trip on an open connection (like a speed test), after an end-to-end check of the server
                    ms = try {
                        c.latency(limit).toInt().coerceAtLeast(1)
                    } catch (first: Exception) {
                        // the connected server shares its tunnel with every app (right after connecting all of them reconnect at
                        // once): one busy moment is not a dead server, so try once more before showing "Timeout"
                        if (VpnState.status == Status.CONNECTED && VpnState.serverId == entry.id) {
                            Thread.sleep(1500)
                            c.latency(limit).toInt().coerceAtLeast(1)
                        } else throw first
                    }
                } catch (e: Exception) {
                    if (foreign) {
                        try {
                            var best = Long.MAX_VALUE
                            repeat(3) { try { best = minOf(best, c.tcpPing()) } catch (x: Exception) { } }
                            ms = if (best == Long.MAX_VALUE) ServerEntry.PING_FAILED else best.toInt().coerceAtLeast(1)
                        } catch (x: Exception) { ms = ServerEntry.PING_FAILED }
                    }
                }
            } finally {
                if (foreign) foreignPing.release()
            }
            entry.pingMs = ms
            entry.testing = false
            done()
        }
    }
}
