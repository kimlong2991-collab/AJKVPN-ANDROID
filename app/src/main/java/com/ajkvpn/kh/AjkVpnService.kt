package com.ajkvpn.kh

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.ajkvpn.kh.core.AjkClient
import com.ajkvpn.kh.core.DataPlane
import com.ajkvpn.kh.core.NetStack
import com.ajkvpn.kh.core.Profile
import com.ajkvpn.kh.core.Routes
import com.ajkvpn.kh.core.RustPlane
import com.ajkvpn.kh.core.NetGuard
import com.ajkvpn.kh.core.AjakTun
import com.ajkvpn.kh.core.TunPlane
import com.ajkvpn.kh.core.ShareProxy
import com.ajkvpn.kh.core.SmartPick
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException

/**
 * Full-device VPN. Android's TUN device feeds our own TUN engine ([TunPlane], libajaktun.so); when it does not load, the older
 * Rust core ([RustPlane], libajkcore.so), else the Java [NetStack]; every flow is carried
 * through an AJK tunnel (WebSocket, XHTTP or AJKDNS; TLS except on DNS).
 */
class AjkVpnService : VpnService() {

    companion object {
        /** The running service (null when AJKVPN is not connected): its protect() lets a socket bypass the tunnel. */
        @Volatile var instance: AjkVpnService? = null

        private const val TUN_IP = "10.233.0.2"
        private val IPV4 = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")
        private const val VDNS = "10.233.0.1"      // virtual DNS address answered by the server (ws / xhttp)
        const val ACTION_START = "com.ajkvpn.kh.START"
        const val ACTION_STOP = "com.ajkvpn.kh.STOP"
        /** Sent by the root keeper after the phone killed the app while the VPN was on. */
        const val ACTION_RESUME = "com.ajkvpn.kh.RESUME"
        const val EXTRA_ID = "server_id"
        private const val EXTRA_PICK = "smart_pick"
        private const val BAD_MS = 5 * 60_000L
        private const val CLEANUP_MS = 3000L
        private const val CHANNEL = "vpn_status"
        private const val NOTIF_ID = 1

        /** [pick]: the "Connect" button, so Smart connect (when on) may choose another server. A tapped server is taken as it is. */
        fun start(ctx: Context, serverId: String, pick: Boolean = false) {
            val i = Intent(ctx, AjkVpnService::class.java).setAction(ACTION_START).putExtra(EXTRA_ID, serverId).putExtra(EXTRA_PICK, pick)
            ContextCompat.startForegroundService(ctx, i)
        }

        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, AjkVpnService::class.java).setAction(ACTION_STOP))
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()
    private var session = 0                       // increments on every start; stale workers compare against it
    private var pfd: ParcelFileDescriptor? = null
    private var stack: DataPlane? = null
    /** The clean-up of the last session; the next one starts when it is through. */
    private var cleanup: Thread? = null
    /** The interface of the last session: stays until the next one is up, so no app falls out of the VPN in between. */
    private var oldTun: ParcelFileDescriptor? = null
    private var client: AjkClient? = null
    private var share: ShareProxy? = null         // hotspot guests
    private var rootShare: RootHotspot? = null    // hotspot guests with root: routed, no proxy
    @Volatile private var retries = 0             // tries left after the app was killed (the network may not be up yet)
    @Volatile private var running = false
    private var serverName = ""

    // ---- network watch. Everything that may mean "the old connections are dead" goes to one place, the guard (core/NetGuard): it cuts
    // them, and asks the server for a real answer until there is one. Sources: Android's callback (another default network, the
    // network coming back, another IPv4 address), the address itself every 2 s (Android 5 / 6 have no such callback, and some
    // phones miss events: carrier re-attach, VoLTE call, 4G <-> 5G), and the traffic (nothing comes back, connections fail).
    private var netCb: ConnectivityManager.NetworkCallback? = null
    private var screenOn: android.content.BroadcastReceiver? = null
    @Volatile private var guard: NetGuard? = null
    @Volatile private var curNet: Network? = null
    @Volatile private var netLost = false
    @Volatile private var addr: Set<String> = emptySet()       // the address the tunnels go out from

    private fun registerNetWatch(my: Int) {
        val c = client ?: return
        val g = NetGuard(object : NetGuard.Env {
            override fun running() = alive(my)
            override fun up(): Long {
                // the guard asks every 2 s: the moment to look at the address as well
                val now = localIpv4()
                val old = addr
                if (now.isNotEmpty()) {
                    addr = now
                    if (old.isNotEmpty() && old != now) guard?.changed()
                }
                return stack?.flowUp() ?: 0L
            }
            override fun down() = stack?.flowDown() ?: 0L
            override fun trouble() = c.failing() || stack?.trouble() == true
            override fun online() = localIpv4().isNotEmpty() || (Build.VERSION.SDK_INT >= 24 && curNet != null)
            override fun check(): Boolean {
                val ok = SmartPick.check(c)
                if (ok) main.post { if (alive(my)) tellAndroid() }
                return ok
            }
            override fun reset() { if (alive(my)) resetPath(c) }      // never the connections of the next session
            override fun state(recovering: Boolean) {
                main.post { if (alive(my)) { restoring = recovering; if (VpnState.status == Status.CONNECTED) updateNotificationSpeed() } }
            }
            override fun dead(tries: Int) = Store.smartConnect && System.currentTimeMillis() > quietUntil && replaceDead(my, c)
        })
        synchronized(lock) {
            if (!alive(my)) return
            guard = g
            restoring = false
        }
        g.start()
        try {
            val rc = object : android.content.BroadcastReceiver() {
                override fun onReceive(ctx: Context?, i: Intent?) { guard?.poke() }
            }
            registerReceiver(rc, android.content.IntentFilter(Intent.ACTION_SCREEN_ON))     // a system broadcast
            screenOn = rc
            if (!alive(my)) { screenOn = null; unregisterReceiver(rc); return }
        } catch (ignored: Exception) { }
        if (Build.VERSION.SDK_INT < 24 || netCb != null) return
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    val prev = curNet
                    curNet = network
                    setUnderlying(network)
                    if ((prev != null && prev != network) || netLost) {
                        netLost = false
                        guard?.changed()
                    }
                }

                override fun onLost(network: Network) {
                    if (network == curNet) {
                        curNet = null
                        netLost = true
                        setUnderlying(null)
                    }
                }

                override fun onLinkPropertiesChanged(network: Network, lp: android.net.LinkProperties) {
                    if (network != curNet) return
                    // The address the tunnels really use, not every one that comes or goes (carrier, hotspot, IPv6 privacy)
                    val now = localIpv4()
                    val old = addr
                    if (now.isEmpty()) return
                    addr = now
                    if (old.isNotEmpty() && old != now) guard?.changed()
                }
            }
            cm.registerDefaultNetworkCallback(cb)
            netCb = cb
        } catch (ignored: Exception) { }
    }

    /** Tells Android which real network carries the VPN: correct metered / bandwidth info and network validation for apps. */
    private fun setUnderlying(n: Network?) {
        if (Build.VERSION.SDK_INT < 22) return
        try { setUnderlyingNetworks(if (n == null) null else arrayOf(n)) } catch (ignored: Exception) { }
    }

    /**
     * Android itself tests the VPN and remembers "no internet" from a bad moment; apps that ask it (Facebook, TikTok, Play Store) then
     * stay offline although everything works again. Only when it thinks so: test again.
     */
    private fun tellAndroid() {
        if (Build.VERSION.SDK_INT < 23) return
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            for (n in cm.allNetworks) {
                val nc = cm.getNetworkCapabilities(n) ?: continue
                if (nc.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) &&
                    !nc.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)) cm.reportNetworkConnectivity(n, true)
            }
        } catch (ignored: Exception) { }
    }

    /** Everything opened so far is closed and forgotten; apps reconnect at once, over the network there is now. */
    private fun resetPath(c: AjkClient) {
        try { c.resetConnections() } catch (ignored: Exception) { }
        try { share?.reset() } catch (ignored: Exception) { }
        try { stack?.networkChanged(true) } catch (ignored: Exception) { }
    }

    /** No internet for some seconds, being repaired: shown in the notification. */
    @Volatile private var restoring = false

    /**
     * The phone's IPv4 address towards the internet: the one every tunnel socket uses (this app is outside the VPN). No packet
     * is sent. Before, ALL interfaces were compared, so the carrier's VoLTE / standby data interface coming and going, or the
     * hotspot, "changed the network" and every running game and call was cut although Wi-Fi was fine.
     */
    private fun localIpv4(): Set<String> = try {
        java.net.DatagramSocket().use { s ->
            s.connect(java.net.InetSocketAddress(java.net.InetAddress.getByAddress(byteArrayOf(1, 1, 1, 1)), 53))
            val a = s.localAddress
            if (a is java.net.Inet4Address && !a.isAnyLocalAddress) setOf(a.hostAddress ?: "") else emptySet()
        }
    } catch (e: Exception) {
        emptySet()
    }

    private fun unregisterNetWatch() {
        guard?.stop()
        guard = null
        restoring = false
        screenOn?.let { try { unregisterReceiver(it) } catch (ignored: Exception) { } }
        screenOn = null
        val cb = netCb ?: return
        netCb = null
        curNet = null
        netLost = false
        try {
            (getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).unregisterNetworkCallback(cb)
        } catch (ignored: Exception) { }
    }

    private var notifLastUp = 0L
    private var notifLastDown = 0L
    private var notifLastTime = 0L

    private val ticker = object : Runnable {
        override fun run() {
            val s = stack
            if (running && s != null && VpnState.status == Status.CONNECTED) {
                VpnState.upBytes = s.bytesUp() + (share?.bytesUp() ?: 0L)
                VpnState.downBytes = s.bytesDown() + (share?.bytesDown() ?: 0L)
                VpnState.changed()
                updateNotificationSpeed()
                main.postDelayed(this, 1000)
            }
        }
    }

    /** Refreshes the ongoing notification with current ↓/↑ throughput. */
    private fun updateNotificationSpeed() {
        val now = System.currentTimeMillis()
        if (notifLastTime == 0L) {
            notifLastUp = VpnState.upBytes
            notifLastDown = VpnState.downBytes
            notifLastTime = now
            return
        }
        val dt = (now - notifLastTime).coerceAtLeast(1)
        val down = ((VpnState.downBytes - notifLastDown).coerceAtLeast(0) * 1000 / dt)
        val up = ((VpnState.upBytes - notifLastUp).coerceAtLeast(0) * 1000 / dt)
        notifLastDown = VpnState.downBytes
        notifLastUp = VpnState.upBytes
        notifLastTime = now
        val text = (if (restoring) L10n.t("Restoring the internet…") else L10n.t(getString(R.string.st_connected))) + " · " + serverName + "   ↓ " + speed(down) + "  ↑ " + speed(up)
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification(text))
    }

    /** Live speed in bits per second, like a speed test: 800 bps, 950 Kbps, 1.2 Mbps, 1.05 Gbps. */
    private fun speed(bytesPerSec: Long): String {
        val b = bytesPerSec * 8
        return when {
            b < 1000 -> "$b bps"
            b < 1_000_000 -> String.format(java.util.Locale.US, "%.0f Kbps", b / 1000.0)
            b < 1_000_000_000 -> String.format(java.util.Locale.US, "%.1f Mbps", b / 1_000_000.0)
            else -> String.format(java.util.Locale.US, "%.2f Gbps", b / 1_000_000_000.0)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Store.init(this)
        val action = intent?.action
        when (action) {
            ACTION_STOP -> {
                teardown(Status.IDLE, null)
                return START_NOT_STICKY
            }
            ACTION_START -> {
                showForeground(buildNotification(L10n.t(getString(R.string.st_connecting))))
                if (!guardsPass()) return START_NOT_STICKY
                val entry = Store.find(intent?.getStringExtra(EXTRA_ID))
                if (entry == null) {
                    teardown(Status.ERROR, "Server not found")
                    return START_NOT_STICKY
                }
                bad.clear()
                if (intent?.getBooleanExtra(EXTRA_PICK, false) != true || !pick()) begin(entry)
            }
            VpnService.SERVICE_INTERFACE -> {
                // Started by Android itself (Settings > VPN > Always-on VPN / "Block connections without VPN").
                // Only allowed when the user already accepted the disclosure and granted the VPN permission.
                val entry = Store.selected()
                if (entry == null || !Store.hasConsent() || VpnService.prepare(this) != null) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                showForeground(buildNotification(L10n.t(getString(R.string.st_connecting))))
                if (!guardsPass()) return START_NOT_STICKY
                bad.clear()
                if (!pick()) begin(entry)
            }
            // The app was killed while the VPN was on (cleared from recents, low memory) and Android (no intent) or the
            // root keeper started the service again: carry on with the same server.
            null, ACTION_RESUME -> if (!running) return resume(action != null)
            else -> if (!running) { stopSelf() }
        }
        return if (running) START_STICKY else START_NOT_STICKY
    }

    private fun resume(mustShow: Boolean): Int {
        val id = Store.resumeId
        try {
            // started by the keeper: Android wants the notification even when there is nothing to do
            if (mustShow || id != null) showForeground(buildNotification(L10n.t(getString(R.string.st_connecting))))
        } catch (e: Exception) {                         // Android 12+: not allowed from the background right now
            android.util.Log.w("AjkVpn", "resume: ${e.message}")
            stopSelf()
            return START_NOT_STICKY
        }
        val entry = Store.find(id)
        if (entry == null) {
            teardown(Status.IDLE, null)
            return START_NOT_STICKY
        }
        if (!guardsPass()) return START_NOT_STICKY
        begin(entry, 12)
        return START_STICKY
    }

    /** The VPN never starts without the accepted data disclosure, the Android VPN permission and an intact app signature. */
    private fun guardsPass(): Boolean {
        if (!Store.hasConsent()) {
            teardown(Status.ERROR, "Open AJK VPN and accept the VPN data disclosure first")
            return false
        }
        if (VpnService.prepare(this) != null) {
            teardown(Status.ERROR, "VPN permission has not been granted")
            return false
        }
        if (Integrity.tampered) {
            teardown(Status.ERROR, "App signature could not be verified")
            return false
        }
        VpnToggle.granted(this, true)
        return true
    }

    // ------------------------------------------------------------------ Smart connect
    /** Servers that failed, and when: not tried again for a while. Main thread. */
    private val bad = HashMap<String, Long>()
    @Volatile private var quietUntil = 0L

    /** What Smart connect may use, best guess first: the selected one, then by the last known ping. Main thread. */
    private fun candidates(): List<SmartPick.Item> {
        val now = System.currentTimeMillis()
        bad.values.removeAll { now - it > BAD_MS }
        return Store.servers.filter { e ->
            val p = e.profile
            !p.notice && !p.isExpired() && Store.allowedHere(p) && !bad.containsKey(e.id)
        }.sortedWith(compareBy({ SmartPick.isSlow(it.profile) }, { it.id != Store.selectedId }, {
            when {
                it.pingMs >= 0 -> it.pingMs
                it.pingMs == ServerEntry.PING_FAILED -> Int.MAX_VALUE
                else -> 1_000_000
            }
        })).map { e ->
            val p = e.profile.copy()
            SmartPick.Item(e.id, SmartPick.isSlow(p)) { SmartPick.measure(p) }
        }
    }

    /** Tests the servers and connects to the fastest that works. False = switched off, or nothing to choose from. Main thread. */
    private fun pick(): Boolean {
        if (!Store.smartConnect) return false
        val list = candidates()
        if (list.isEmpty()) return false
        val my: Int
        synchronized(lock) {
            closeResources(true)
            my = ++session
            running = true
            retries = 0
        }
        VpnState.serverId = Store.selectedId
        VpnState.warp = false
        VpnState.picking = true
        VpnState.set(Status.CONNECTING)
        showForeground(buildNotification(L10n.t("Finding the fastest server…")))
        Thread({
            val r = SmartPick.best(list) { alive(my) }
            main.post {
                if (!alive(my)) return@post
                val e = Store.find(r?.id)
                if (e == null) teardown(Status.ERROR, "No working server found") else take(e)
            }
        }, "ajk-pick").apply { isDaemon = true }.start()
        return true
    }

    private fun take(e: ServerEntry) {
        Store.selectedId = e.id
        Store.save()
        begin(e)
    }

    /** This server does not work. Smart connect goes on with another one; else the VPN ends with the reason. Main thread. */
    private fun serverFailed(id: String?, reason: String) {
        if (id != null) bad[id] = System.currentTimeMillis()
        if (!pick()) teardown(Status.ERROR, reason)
    }

    /**
     * While connected (guard thread): the server stopped answering and new connections did not help. The others are tested with the
     * VPN still up. False = nothing changes: none answers (then it is the phone's own internet), or this one is the best again.
     */
    private fun replaceDead(my: Int, c: AjkClient): Boolean {
        val box = java.util.concurrent.LinkedBlockingQueue<List<SmartPick.Item>>()
        main.post { box.add(candidates()) }
        val list = try { box.take() } catch (e: InterruptedException) { return false }
        val r = SmartPick.best(list) { alive(my) }
        if (r == null || r.id == VpnState.serverId) {    // do not test them all again at once
            quietUntil = System.currentTimeMillis() + 60_000
            return false
        }
        main.post {
            val now = VpnState.serverId
            val e = Store.find(r.id)
            if (alive(my) && e != null) {
                if (now != null) bad[now] = System.currentTimeMillis()
                take(e)
            }
        }
        return true
    }

    private fun begin(entry: ServerEntry, tries: Int = 0) {
        val my: Int
        synchronized(lock) {
            closeResources(true)
            my = ++session
            running = true
            retries = tries
        }
        Store.resumeId = entry.id
        if (Store.rootMode) Root.keep(this) else Root.release(this)
        if (!(Store.rootMode && Store.shareHotspot)) RootHotspot.clean(this)     // left over from before
        serverName = entry.profile.name
        VpnState.serverId = entry.id
        VpnState.warp = Store.warp
        VpnState.picking = false
        VpnState.set(Status.CONNECTING)
        val profile = entry.profile.copy()
        val dns = Store.dnsServers()                     // empty when the DNS switch is off
        val lan = Store.bypassLan
        val cc = Store.congestion
        val dnsCache = Store.dnsCache
        // no mux, QUIC refused (the settings no longer offer them; old saved values are ignored)
        val tune = Tune(false, Store.muxSessions, false)
        Thread({ runVpn(my, profile, dns, lan, cc, dnsCache, tune) }, "ajk-vpn-$my").apply { isDaemon = true }.start()
    }

    /** Speed settings read once per connect. */
    private class Tune(val mux: Boolean, val muxSessions: Int, val quic: Boolean)

    private fun alive(my: Int) = running && session == my

    private fun runVpn(my: Int, profile: Profile, dns: List<String>, bypassLan: Boolean, cc: Int, dnsCache: Boolean, tune: Tune) {
        awaitCleanup()
        if (!alive(my)) return
        addr = localIpv4()                               // from here on a change is noticed
        var opened: AjkClient? = null
        val client: AjkClient
        val fast = retries == 0 && !VpnState.warp && profile.type != Profile.TYPE_DNS && profile.type != Profile.TYPE_DNS2 &&
            profile.type != Profile.TYPE_VAYDNS
        try {
            if (profile.notice) throw java.io.IOException("Subscription expired - renew it, then update the subscription")
            if (profile.isExpired()) throw java.io.IOException("This server has expired")
            if (!Store.allowedHere(profile)) throw java.io.IOException("This server is locked to another device")
            client = AjkClient(profile)
            opened = client
            client.setCongestion(cc)                     // BBR / CUBIC requested from the server for every tunnel
            client.setLocalDns { phoneDns() }            // DNS switch off on V2RAY / SOCKS5
            AjkClient.resetPathState()                   // nothing learned on an earlier network / connection carries over
            client.setMux(tune.mux, tune.muxSessions)    // XTCP / XUDP: app connections share a few warm tunnels
            // One tap = connected, like v2rayNG: the VPN interface comes up at once and the server is checked while it is
            // already in use ([verify] switches it off again when it is dead). Before, everything waited for that check:
            // DNS, TCP, TLS, the transport and a connection to 1.1.1.1.
            // Checked first as before: DNS tunnels (slow to open, their address is needed for the interface), WARP, and
            // coming back after the app was killed (the network may not be up yet).
            if (!fast) client.probe("1.1.1.1", 443, 12000)
        } catch (e: Exception) {
            opened?.shutdown()                           // its DNS / VDNS tunnel would go on in the background
            if (retries > 0 && alive(my) && e is IOException && !profile.notice && !profile.isExpired() && Store.allowedHere(profile)) {
                retries--
                try { Thread.sleep(5000) } catch (x: InterruptedException) { return }
                if (alive(my)) runVpn(my, profile, dns, bypassLan, cc, dnsCache, tune)
                return
            }
            if (alive(my)) main.post { if (alive(my)) serverFailed(VpnState.serverId, hide(profile, friendly(e))) }
            return
        }
        if (!alive(my)) { client.shutdown(); return }

        // Cloudflare WARP on: its answer first, so "connected" is never shown for a dead WARP
        if (VpnState.warp) {
            main.post { if (alive(my)) { VpnState.stage = 2; VpnState.changed() } }
            runWarp(my, client, profile, dns, bypassLan)
            return
        }

        // No own DNS typed in: use the VPS itself as the DNS server (DNS / DNS2 servers dial the VPS directly, so its address
        // is the real VPS IP). The server answers it with its own resolver; no Google / Cloudflare, and Android can validate
        // the network, which Facebook / TikTok need before they stop saying "no internet".
        val dnsUse = if (dns.isNotEmpty()) dns else vpsDns(profile)
        val tun = try {
            if (alive(my)) establishTun(dnsUse, bypassLan, AjakTun.MTU)   // the built-in engines use the same
            else { client.shutdown(); return }
        } catch (e: Exception) {
            client.shutdown()
            if (alive(my)) main.post { if (alive(my)) teardown(Status.ERROR, "Could not create VPN interface: ${e.message}") }
            return
        }
        if (tun == null) {
            client.shutdown()
            if (alive(my)) main.post { if (alive(my)) teardown(Status.ERROR, "VPN permission was revoked") }
            return
        }

        if (alive(my)) dropOldTun()

        // AjakTun first (libajaktun.so, our own Rust engine): raw IP packets of the VPN interface <-> the AJK client, for every
        // server type, without SOCKS5 or local ports. Any problem: the built-in engines below.
        val check = if (fast) profile else null
        val plane = startAjakTun(client, tun, tune.quic, dnsCache)
        if (plane != null) {
            runPlane(my, plane, client, tun, dnsUse, check)
            return
        }

        // Rust core first (packet engine + WS / XHTTP natively); any problem falls back to the Java engine.
        // Rust core only where it dials the server itself (WebSocket, XHTTP). DNS, DNS2, VDNS, SOCKS5, V2RAY, gRPC and
        // HTTPUpgrade keep the Java engine exactly as in 1.3: through the Rust engine they took a loopback detour that
        // made DNS / DNS2 slower.
        val rust: RustPlane? = if (!RustPlane.nativeTransport(profile)) null else try {
            val r = RustPlane.start(profile, client, dnsUse, cc, dnsCache, tune.quic, tune.mux, tune.muxSessions)
            try {
                r.attach(tun.fd)
                r
            } catch (e: Exception) {
                r.stop()
                android.util.Log.w("AjkVpn", "Rust core attach failed, Java engine used: ${e.message}")
                null
            }
        } catch (e: Throwable) {
            android.util.Log.w("AjkVpn", "Rust core not used: ${e.message}")
            null
        }
        if (rust != null) {
            runRust(my, rust, client, tun, dnsUse, check)
            return
        }

        val input = FileInputStream(tun.fileDescriptor)
        val output = FileOutputStream(tun.fileDescriptor)
        val sink = NetStack.Sink { b, off, len ->
            try {
                synchronized(output) { output.write(b, off, len) }
            } catch (e: IOException) {
                // tun closed while shutting down
            }
        }
        val s = NetStack(sink, client)
        s.setDnsCache(dnsCache)
        s.setAllowQuic(tune.quic)                        // QUIC / HTTP3 through the tunnel (XUDP) instead of refusing it
        synchronized(lock) {
            if (!alive(my)) {
                s.stop()
                client.shutdown()
                try { tun.close() } catch (ignored: IOException) { }
                return
            }
            pfd = tun
            stack = s
            this.client = client
        }
        client.enablePool(true)                          // keep ready connections: new flows skip TCP/TLS/WS setup
        registerNetWatch(my)
        if (check != null) verify(my, client, check)
        startShare(my, client, dnsUse)
        s.warmDns(dnsUse)                                // DNS tunnel is open before the first lookup
        main.post {
            if (alive(my)) {
                VpnState.set(Status.CONNECTED)
                holdWifi(true)
                notifLastUp = 0L
                notifLastDown = 0L
                notifLastTime = 0L
                showForeground(buildNotification(L10n.t(getString(R.string.st_connected)) + " · " + serverName))
                main.postDelayed(ticker, 1000)
            }
        }

        val buf = ByteArray(32767)
        try {
            while (alive(my)) {
                val n = input.read(buf)
                if (n < 0) break
                if (n > 0) s.input(buf, n)
            }
        } catch (e: IOException) {
            // closed
        }
        if (alive(my)) main.post { if (alive(my)) teardown(Status.IDLE, null) }
    }

    /**
     * The check of a fast connect, next to the running VPN: a real answer from the internet, for every server type. A dead server or a
     * wrong secret still ends in "Connection failed" with the reason. Tried again before that, each time with new connections: a
     * first packet is easily lost on mobile data, or the network is just changing. Without a network it waits for one.
     */
    private fun verify(my: Int, client: AjkClient, profile: Profile) {
        Thread({
            var tries = 0
            var waited = 0
            while (alive(my)) {
                if (SmartPick.check(client)) {
                    main.post { if (alive(my)) tellAndroid() }
                    return@Thread
                }
                if (!alive(my) || guard?.recovering() == true) return@Thread       // the network changed meanwhile: the guard goes on
                if (localIpv4().isEmpty() && waited++ < 60) {
                    try { Thread.sleep(1000) } catch (e: InterruptedException) { return@Thread }
                    continue
                }
                if (++tries >= 3) break
                if (!alive(my)) return@Thread
                resetPath(client)
                try { Thread.sleep(400L * tries) } catch (e: InterruptedException) { return@Thread }
            }
            if (!alive(my)) return@Thread
            val why = try {                              // the reason in words
                client.probe("1.1.1.1", 443, 8000)
                IOException("The server answers but gives no internet (user expired, limit reached or switched off?)")
            } catch (e: Exception) { e }
            if (guard?.recovering() == true) return@Thread
            main.post { if (alive(my)) serverFailed(VpnState.serverId, hide(profile, friendly(why))) }
        }, "ajk-verify").apply { isDaemon = true }.start()
    }

    /**
     * "Share VPN over hotspot". Root mode: guests are routed into the VPN interface and set nothing. Else (or when root is
     * refused): a proxy on the hotspot's address. The VPN works without either.
     */
    private fun startShare(my: Int, client: AjkClient, dns: List<String>, address: String = TUN_IP, mtu: Int = AjakTun.MTU) {
        if (!Store.shareHotspot) return
        if (Store.rootMode) {
            val r = RootHotspot(this, address, mtu, dns.firstOrNull { IPV4.matches(it) } ?: VDNS) { startProxy(my, client) }
            synchronized(lock) {
                if (!alive(my)) return
                rootShare = r
                r.start()
            }
            return
        }
        startProxy(my, client)
    }

    private fun startProxy(my: Int, client: AjkClient) {
        for (i in 0 until 5) {                           // a reconnect: the old session may still hold the port
            try {
                val p = ShareProxy(client, "0.0.0.0", ShareProxy.PORT) { local, remote -> Hotspot.isGuest(this, local, remote) }
                synchronized(lock) {
                    if (alive(my)) { share = p; return }
                }
                p.stop()
                return
            } catch (e: IOException) {
                android.util.Log.w("AjkVpn", "Hotspot proxy: ${e.message}")
                try { Thread.sleep(100) } catch (x: InterruptedException) { return }
            }
        }
    }

    /** Phone -> server -> Cloudflare WARP: the interface's packets go into WireGuard, its datagrams through the server. */
    private fun runWarp(my: Int, client: AjkClient, profile: Profile, dns: List<String>, bypassLan: Boolean) {
        val w = try {
            Warp.connect(this, client)
        } catch (e: Exception) {
            client.shutdown()
            if (alive(my)) main.post { if (alive(my)) teardown(Status.ERROR, hide(profile, friendly(e))) }
            return
        }
        val tun = try {
            if (alive(my)) establishTun(dns.ifEmpty { Warp.DNS }, bypassLan, Warp.MTU, w.address) else null
        } catch (e: Exception) {
            if (alive(my)) main.post { if (alive(my)) teardown(Status.ERROR, "Could not create VPN interface: ${e.message}") }
            null
        }
        val ok = synchronized(lock) {
            if (tun == null || !alive(my)) false
            else { pfd = tun; stack = w; this.client = client; true }
        }
        if (tun == null || !ok) {
            w.stop()
            client.shutdown()
            try { tun?.close() } catch (ignored: IOException) { }
            if (tun == null && alive(my)) main.post { if (alive(my)) teardown(Status.ERROR, "VPN permission was revoked") }
            return
        }
        dropOldTun()
        w.attach(FileOutputStream(tun.fileDescriptor))
        client.enablePool(true)                          // hotspot guests use it
        registerNetWatch(my)
        startShare(my, client, dns.ifEmpty { Warp.DNS }, w.address, Warp.MTU)
        // apps can already use it; "connected" is shown when downloads really run
        main.post { if (alive(my)) { VpnState.stage = 3; VpnState.changed() } }
        Thread({
            val good = w.internet({ alive(my) }) { percent, kbps ->
                main.post { if (alive(my)) { VpnState.percent = percent; VpnState.kbps = kbps; VpnState.changed() } }
            }
            main.post {
                if (!alive(my)) return@post
                if (!good) {
                    teardown(Status.ERROR, "Cloudflare WARP is connected but no internet comes through. Turn it off in Settings or try another server")
                    return@post
                }
                VpnState.set(Status.CONNECTED)
                holdWifi(true)
                notifLastUp = w.bytesUp()
                notifLastDown = w.bytesDown()
                notifLastTime = 0L
                showForeground(buildNotification(L10n.t(getString(R.string.st_connected)) + " · " + serverName))
                main.postDelayed(ticker, 1000)
            }
        }, "ajk-warp-ready").apply { isDaemon = true }.start()
        val input = FileInputStream(tun.fileDescriptor)
        val buf = ByteArray(32767)
        try {
            while (alive(my)) {
                val n = input.read(buf)
                if (n < 0) break
                if (n > 0) w.input(buf, n)
            }
        } catch (e: IOException) {
            // closed
        }
        if (alive(my)) main.post { if (alive(my)) teardown(Status.IDLE, null) }
    }

    /** Our own TUN engine (libajaktun.so) on the VPN interface, on its own copy of the descriptor; null = not available / failed to start. */
    private fun startAjakTun(client: AjkClient, tun: ParcelFileDescriptor, quic: Boolean, dnsCache: Boolean): TunPlane? = try {
        TunPlane(client, tun.fd, TUN_IP, AjakTun.MTU, quic, dnsCache)   // same MTU as the interface
    } catch (e: Throwable) {
        android.util.Log.w("AjkVpn", "Built-in engine used: ${e.message}")
        null
    }

    /** The engine reads and writes the VPN interface itself; this thread only keeps the session's lifetime. */
    private fun runPlane(my: Int, p: TunPlane, client: AjkClient, tun: ParcelFileDescriptor, dns: List<String>, check: Profile?) {
        synchronized(lock) {
            if (!alive(my)) {
                p.stop()
                client.shutdown()
                try { tun.close() } catch (ignored: IOException) { }
                return
            }
            pfd = tun
            stack = p
            this.client = client
        }
        client.enablePool(true)                          // keep ready connections: new flows skip TCP/TLS/WS setup
        registerNetWatch(my)
        if (check != null) verify(my, client, check)
        startShare(my, client, dns, mtu = AjakTun.MTU)
        p.warmDns(dns)                                   // DNS tunnel is open before the first lookup
        main.post {
            if (alive(my)) {
                VpnState.set(Status.CONNECTED)
                holdWifi(true)
                notifLastUp = 0L
                notifLastDown = 0L
                notifLastTime = 0L
                showForeground(buildNotification(L10n.t(getString(R.string.st_connected)) + " · " + serverName))
                main.postDelayed(ticker, 1000)
            }
        }
        while (alive(my)) {
            try { Thread.sleep(500) } catch (e: InterruptedException) { break }
        }
    }

    /** The Rust engine reads and writes the TUN itself; this thread only keeps the session's lifetime. */
    private fun runRust(my: Int, r: RustPlane, client: AjkClient, tun: ParcelFileDescriptor, dns: List<String>, check: Profile?) {
        synchronized(lock) {
            if (!alive(my)) {
                r.stop()
                client.shutdown()
                try { tun.close() } catch (ignored: IOException) { }
                return
            }
            pfd = tun
            stack = r
            this.client = client
        }
        // the Java client only carries flows in "java" mode (V2RAY, gRPC, SOCKS5, DNS ...): no idle warm tunnels otherwise
        if (!r.isNative()) client.enablePool(true)
        registerNetWatch(my)
        if (check != null) verify(my, client, check)
        startShare(my, client, dns)
        main.post {
            if (alive(my)) {
                VpnState.set(Status.CONNECTED)
                holdWifi(true)
                notifLastUp = 0L
                notifLastDown = 0L
                notifLastTime = 0L
                showForeground(buildNotification(L10n.t(getString(R.string.st_connected)) + " · " + serverName))
                main.postDelayed(ticker, 1000)
            }
        }
        while (alive(my)) {
            try { Thread.sleep(500) } catch (e: InterruptedException) { break }
        }
    }

    /** DNS servers of the real (non-VPN) network, IPv4 first. Read each time, so a Wi-Fi / mobile switch is followed. */
    private fun phoneDns(): List<java.net.InetAddress> {
        val cm = getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val active = if (Build.VERSION.SDK_INT >= 23) cm.activeNetwork else null
        for (n in listOfNotNull(active) + cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(n) ?: continue
            if (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) continue
            val dns = cm.getLinkProperties(n)?.dnsServers.orEmpty()
            if (dns.isNotEmpty()) return dns.sortedBy { if (it is java.net.Inet4Address) 0 else 1 }
        }
        return emptyList()
    }

    private fun vpsDns(p: Profile): List<String> {
        // ws / xhttp (often behind a CDN, so the address is not the VPS): a virtual DNS address the server maps to its own
        // resolvers. DNS / DNS2 dial the VPS directly, so there its real IP is used (works with older servers too).
        if (p.type != Profile.TYPE_DNS && p.type != Profile.TYPE_DNS2 && p.type != Profile.TYPE_VAYDNS) return listOf(VDNS)
        return try {
            val ip = java.net.InetAddress.getAllByName(p.address.trim()).firstOrNull { it is java.net.Inet4Address }
            if (ip != null) listOf(ip.hostAddress ?: "") .filter { it.isNotEmpty() } else emptyList()
        } catch (e: Exception) { emptyList() }
    }

    private fun establishTun(dns: List<String>, bypassLan: Boolean, mtu: Int = AjakTun.MTU, address: String = TUN_IP): ParcelFileDescriptor? {
        for (blockV6 in listOf(true, false)) {
            try {
                val b = Builder()
                    .setSession(serverName.ifEmpty { getString(R.string.app_title) })
                    .setMtu(mtu)
                    .addAddress(address, 30)          // /30 like V2Ray apps
                    .setBlocking(true)
                for (d in dns) b.addDnsServer(d)
                if (bypassLan && dns.contains(VDNS)) b.addRoute(VDNS, 32)   // 10.x is a LAN range: send the virtual DNS address into the tunnel anyway
                if (bypassLan) {
                    for (c in Routes.ipv4Except(Routes.LAN)) b.addRoute(c.address, c.prefix)
                } else {
                    b.addRoute("0.0.0.0", 0)
                }
                if (blockV6) b.addRoute("::", 0)             // swallow IPv6 so nothing leaks outside the tunnel
                try { b.addDisallowedApplication(packageName) } catch (ignored: Exception) { }
                if (Build.VERSION.SDK_INT >= 29) b.setMetered(false)
                return b.establish()
            } catch (e: Exception) {
                if (!blockV6) throw e
            }
        }
        return null
    }

    /** A locked server never reveals its address / host in error messages. */
    private fun hide(p: Profile, msg: String): String {
        if (!p.lock) return msg
        var m = msg
        for (x in listOf(p.address, p.host, p.sni)) if (x.isNotEmpty()) m = m.replace(x, "server", ignoreCase = true)
        return m
    }

    private fun friendly(e: Exception): String {
        val m = e.message ?: e.javaClass.simpleName
        return when {
            e is java.net.UnknownHostException -> "Cannot resolve server address"
            e is java.net.ConnectException -> "Server refused the connection (check address and port)"
            e is java.net.SocketTimeoutException -> "Server timed out"
            else -> m
        }
    }

    /**
     * Releases the tun + stack. Must be called with [lock] or from [teardown].
     *
     * [next]: another session follows (server switched). Before, the old interface was closed while the new one was being opened, and
     * which came first was luck. When the old one went first, the apps fell back to the phone's own network for a moment, opened their
     * connections there and hung on them: "connected", but no internet. Now:
     *  1. the engine ends every connection of the apps (they connect again at once), with the interface still up to tell them;
     *  2. the old client is closed, so it cannot disturb the new one (they share UDP ports, the VDNS tunnel, addresses);
     *  3. the new session starts ([awaitCleanup]) and only its new interface takes the place of the old one ([dropOldTun]).
     */
    private fun closeResources(next: Boolean = false) {
        running = false
        unregisterNetWatch()
        main.removeCallbacks(ticker)
        val s = stack
        val p = pfd
        val c = client
        val sh = share
        rootShare?.stop()
        rootShare = null
        share = null
        stack = null
        pfd = null
        client = null
        if (next) {
            if (p != null) { closeTun(oldTun); oldTun = p }
        } else {
            closeTun(oldTun)
            oldTun = null
        }
        val before = cleanup
        cleanup = Thread({
            try { before?.join(CLEANUP_MS) } catch (ignored: InterruptedException) { }
            try { s?.stop() } catch (ignored: Throwable) { }
            try { c?.shutdown() } catch (ignored: Throwable) { }
            try { sh?.stop() } catch (ignored: Throwable) { }
            if (!next) closeTun(p)
        }, "ajk-cleanup").apply { start() }
    }

    private fun closeTun(p: ParcelFileDescriptor?) { try { p?.close() } catch (ignored: IOException) { } }

    /** Session thread: the last session is really over (normally a few ms; never waits long for a hanging one). */
    private fun awaitCleanup() {
        val t = synchronized(lock) { cleanup } ?: return
        try { t.join(CLEANUP_MS) } catch (ignored: InterruptedException) { }
    }

    /** The new interface is up. */
    private fun dropOldTun() { synchronized(lock) { closeTun(oldTun); oldTun = null } }

    private var wifiLock: android.net.wifi.WifiManager.WifiLock? = null

    /**
     * Wi-Fi power save lets the radio sleep between beacons (~100-300 ms), so ping jumps high / low / high and short
     * bursts stall. While connected a low-latency lock (Android 10+; high-performance before) keeps it awake.
     */
    private fun holdWifi(on: Boolean) {
        try {
            if (on) {
                if (wifiLock?.isHeld == true) return
                val wm = applicationContext.getSystemService(android.content.Context.WIFI_SERVICE) as android.net.wifi.WifiManager
                @Suppress("DEPRECATION")
                val mode = if (Build.VERSION.SDK_INT >= 29) android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                           else android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF
                wifiLock = wm.createWifiLock(mode, "AJKVPN:lowlatency").apply { setReferenceCounted(false); acquire() }
            } else {
                wifiLock?.let { if (it.isHeld) it.release() }
                wifiLock = null
            }
        } catch (e: Exception) {
            // no Wi-Fi on this device / not allowed: nothing to hold
        }
    }

    private fun teardown(status: Status, error: String?) {
        holdWifi(false)
        synchronized(lock) {
            session++
            closeResources()
        }
        // off on purpose, by an error or by another VPN app: nothing may bring it back, guests get normal internet again
        Store.resumeId = null
        Root.release(this)
        RootHotspot.clean(this)
        VpnState.set(status, error)
        stopForeground(true)
        if (status == Status.ERROR) {
            // keep the failure visible in the UI; the service itself is no longer needed
        }
        stopSelf()
    }

    override fun onRevoke() {
        teardown(Status.IDLE, null)
    }

    /** The running tunnel client (null when not connected): lets the app open a TCP flow THROUGH the VPN, like any other app's traffic. */
    fun tunnel(): com.ajkvpn.kh.core.Upstream? = if (running) client else null

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        synchronized(lock) {
            session++
            closeResources()
        }
        RootHotspot.clean(this)
        if (VpnState.status != Status.ERROR) VpnState.set(Status.IDLE)
        super.onDestroy()
    }

    // ------------------------------------------------------------------ notification
    private fun showForeground(n: Notification) {
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    private fun buildNotification(text: String): Notification {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            run {                                  // re-creating only updates the name (follows the app language)
                val ch = NotificationChannel(CHANNEL, L10n.t(getString(R.string.notif_channel_vpn)), NotificationManager.IMPORTANCE_LOW)
                ch.setShowBadge(false)
                nm.createNotificationChannel(ch)
            }
        }
        val immutable = if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainScreen::class.java), immutable or PendingIntent.FLAG_UPDATE_CURRENT)
        val stopI = PendingIntent.getService(
            this, 1, Intent(this, AjkVpnService::class.java).setAction(ACTION_STOP), immutable or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_power)
            .setContentTitle(getString(R.string.app_title))
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(0, L10n.t(getString(R.string.disconnect)), stopI)
            .build()
    }
}
