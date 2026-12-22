package com.ajkvpn.kh

import android.content.Context
import com.ajkvpn.kh.core.RootScript
import java.io.File
import java.net.NetworkInterface

/**
 * Hotspot guests (Wi-Fi, USB, Bluetooth) use the VPN with nothing to set on their side: routed with root, see [RootScript].
 * Runs while the VPN is connected and follows the hotspot being turned on and off.
 */
class RootHotspot(
    private val ctx: Context,
    private val tunAddress: String,
    private val mtu: Int,
    private val dns: String,
    private val noRoot: () -> Unit,
) {
    @Volatile private var on = true
    private val thread = Thread({ loop() }, "ajk-root-hotspot").apply { isDaemon = true }

    fun start() = thread.start()

    /** Ends the watch; the rules stay (guests then have no internet, never a leak) until [clean] or the next connect. */
    fun stop() {
        on = false
        thread.interrupt()
    }

    private fun loop() {
        try {
            if (!Root.allowed()) {
                if (on) { state = State.REFUSED; noRoot() }
                return
            }
            val dir = Root.dir(ctx).path
            queue { Root.run(RootScript.offload(dir)) }
            var last = ""
            var lost = false
            var ticks = 0
            while (on) {
                val tun = tunName()
                val guests = Hotspot.tethers(ctx).filter { RootScript.valid(it) }
                val now = if (tun == null || guests.isEmpty()) "" else "$tun $guests"
                if (now.isEmpty()) {
                    if (last.isNotEmpty()) queue { Root.run(RootScript.clean(dir)); Root.run(RootScript.offload(dir)) }
                    last = ""
                    state = State.WAITING
                } else if (now != last || lost) {
                    lost = false
                    ticks = 0
                    last = now
                    if (!apply(tun!!, guests)) { lost = true; Thread.sleep(12_000) }     // e.g. a kernel without NAT: no tight loop
                } else if (++ticks <= 3 || ticks % 4 == 0) {
                    // Android finishes a new hotspot (fast path!) after its address shows, so look more often at first
                    queue { if (Root.run(RootScript.check(guests))?.contains("missing") == true) lost = true }
                }
                Thread.sleep(3000)
            }
        } catch (e: InterruptedException) {
            // stopped
        } catch (e: Exception) {
            android.util.Log.w("AjkVpn", "Hotspot by root: ${e.message}")
        }
    }

    private fun apply(tun: String, guests: List<RootScript.Tether>): Boolean {
        var ok = false
        queue {
            Store.rootRules = true
            val out = Root.run(RootScript.apply(tun, mtu, dns, guests))
            val bad = out?.filter { it.startsWith("failed") }.orEmpty()
            ok = out != null && out.contains("ok") && bad.isEmpty()
            if (!ok) android.util.Log.w("AjkVpn", "Hotspot by root: $out")
            state = if (ok) State.ACTIVE else State.FAILED
        }
        return ok
    }

    /** Runs [job] in line with all other root jobs and waits for it; skipped once this watch has ended. */
    private fun queue(job: () -> Unit) {
        val done = java.util.concurrent.CountDownLatch(1)
        Root.later { try { if (on) job() } finally { done.countDown() } }
        done.await()
    }

    private fun tunName(): String? = try {
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            .filter { n -> n.isUp && n.inetAddresses.toList().any { it.hostAddress == tunAddress } }
            .maxByOrNull { it.index }?.name                 // right after a reconnect the old one may still be there
    } catch (e: Exception) { null }

    enum class State { WAITING, ACTIVE, FAILED, REFUSED }

    companion object {
        /** For the line under the switch in Settings. */
        @Volatile var state = State.WAITING

        /** Root was just allowed in Settings: an old "refused" no longer counts. */
        fun granted() { if (state == State.REFUSED) state = State.WAITING }

        /** Removes all rules, if any were set (also by an earlier run of the app that was killed). */
        fun clean(ctx: Context) {
            state = State.WAITING
            val dir = File(ctx.filesDir, "root")
            if (!Store.rootRules && !File(dir, "offload.old").exists()) return
            Root.later { Root.run(RootScript.clean(dir.path)); Store.rootRules = false }
        }
    }
}
