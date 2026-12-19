package com.ajkvpn.kh.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.ajkvpn.kh.App
import com.ajkvpn.kh.Status
import com.ajkvpn.kh.VpnState
import java.net.InetAddress
import java.net.Socket

/**
 * Another VPN app (V2Box, v2rayNG, ...) is connected while AJKVPN is not: every normal socket of this app then goes through THAT tunnel,
 * so a latency test (and the server address lookup) can time out or be answered by the other VPN's DNS.
 * When the other VPN allows apps to bypass it, a socket bound to the real network (wifi / mobile) goes straight out. These helpers find that
 * network; callers try it first and fall back to the normal route when it does not help (a VPN that does not allow bypass).
 */
object RealNet {
    private fun cm(): ConnectivityManager? =
        try { App.ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager } catch (e: Exception) { null }

    private fun isReal(cm: ConnectivityManager, n: Network): Boolean {
        val nc = cm.getNetworkCapabilities(n) ?: return false
        return nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && !nc.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
    }

    /** true = a VPN is the default network and it is not AJKVPN's own. */
    @JvmStatic fun foreignVpnActive(): Boolean {
        val st = VpnState.status
        if (st == Status.CONNECTED || st == Status.CONNECTING) return false      // our own tunnel: the app is excluded from it already
        return try {
            val c = cm() ?: return false
            val n = c.activeNetwork ?: return false
            c.getNetworkCapabilities(n)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        } catch (e: Exception) { false }
    }

    /** The real network to bind to: validated wifi, then any validated one, then any real one with internet. null = none found. */
    @JvmStatic fun best(): Network? {
        return try {
            val c = cm() ?: return null
            val all = c.allNetworks.filter { isReal(c, it) }
            fun valid(n: Network) = c.getNetworkCapabilities(n)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
            fun wifi(n: Network) = c.getNetworkCapabilities(n)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            all.firstOrNull { valid(it) && wifi(it) } ?: all.firstOrNull { valid(it) } ?: all.firstOrNull()
        } catch (e: Exception) { null }
    }

    /** Resolve [host] on [net] (not through the other VPN's DNS). null when that fails. */
    @JvmStatic fun resolve(net: Network, host: String): Array<InetAddress>? =
        try { net.getAllByName(host) } catch (e: Exception) { null }

    /** Bind [s] to [net]; false when Android refuses (the other VPN does not allow bypass). */
    @JvmStatic fun bind(net: Network, s: Socket): Boolean =
        try { net.bindSocket(s); true } catch (e: Exception) { false }
}
