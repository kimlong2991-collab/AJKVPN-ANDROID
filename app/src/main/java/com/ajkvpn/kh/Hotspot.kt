package com.ajkvpn.kh

import android.content.Context
import android.net.ConnectivityManager
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InterfaceAddress
import java.net.NetworkInterface

/**
 * The phone's own address on its hotspot (Wi-Fi, USB or Bluetooth tethering). Android has no API for it and the address
 * differs per phone (since Android 11 it is random), so it is found: an interface with a private IPv4 address that is not
 * one of the networks the phone itself uses (Wi-Fi, mobile data, VPN).
 */
object Hotspot {
    private val notTether = listOf("tun", "rmnet", "ccmni", "pdp", "ppp", "v4-", "dummy", "ipsec", "p2p", "wg", "seth", "clat")

    private fun addresses(ctx: Context): List<InterfaceAddress> = found(ctx).map { it.second }

    private fun found(ctx: Context): List<Pair<String, InterfaceAddress>> {
        val out = ArrayList<Pair<String, InterfaceAddress>>()
        try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            @Suppress("DEPRECATION")
            val used = cm.allNetworks.mapNotNull { cm.getLinkProperties(it)?.interfaceName }.toSet()
            val ifs = NetworkInterface.getNetworkInterfaces() ?: return out
            while (ifs.hasMoreElements()) {
                val nif = ifs.nextElement()
                if (!nif.isUp || nif.isLoopback || nif.name in used || notTether.any { nif.name.startsWith(it) }) continue
                for (a in nif.interfaceAddresses) {
                    val ip = a?.address
                    if (ip is Inet4Address && ip.isSiteLocalAddress) out.add(nif.name to a)
                }
            }
        } catch (ignored: Exception) { }
        return out
    }

    /** Address for the guest's Wi-Fi proxy setting; null = the hotspot is off. */
    fun address(ctx: Context): String? = addresses(ctx).firstOrNull()?.address?.hostAddress

    /** Interface and subnet of every running hotspot, for root routing. */
    fun tethers(ctx: Context): List<com.ajkvpn.kh.core.RootScript.Tether> = found(ctx).mapNotNull { (name, a) ->
        val len = a.networkPrefixLength.toInt()
        if (len !in 8..30) return@mapNotNull null
        val ip = a.address.address.fold(0L) { acc, b -> (acc shl 8) or (b.toLong() and 255) }
        val net = ip and (0xffffffffL shl (32 - len))
        com.ajkvpn.kh.core.RootScript.Tether(name, "${net shr 24 and 255}.${net shr 16 and 255}.${net shr 8 and 255}.${net and 255}/$len")
    }.distinct().sortedBy { it.iface }

    private var cached: List<InterfaceAddress> = emptyList()
    private var cachedAt = 0L

    /** A guest of the hotspot: it came in on the hotspot's own address, from the same subnet. */
    @Synchronized
    fun isGuest(ctx: Context, local: InetAddress, remote: InetAddress): Boolean {
        fun ok() = cached.any { it.address == local && sameNet(it.address, remote, it.networkPrefixLength.toInt()) }
        val now = android.os.SystemClock.elapsedRealtime()
        if (cachedAt != 0L && now - cachedAt < 5000 && ok()) return true
        if (cachedAt != 0L && now - cachedAt < 500) return false
        cached = addresses(ctx)
        cachedAt = now
        return ok()
    }

    private fun sameNet(a: InetAddress, b: InetAddress, prefix: Int): Boolean {
        val x = a.address
        val y = b.address
        if (x.size != 4 || y.size != 4 || prefix !in 8..32) return false
        fun int(v: ByteArray) = v.fold(0) { acc, i -> (acc shl 8) or (i.toInt() and 255) }
        return (int(x) xor int(y)) ushr (32 - prefix) == 0 || prefix == 32 && int(x) == int(y)
    }
}
