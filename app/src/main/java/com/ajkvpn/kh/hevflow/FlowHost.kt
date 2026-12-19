package com.ajkvpn.kh.hevflow

import com.ajkvpn.kh.core.Tunnel
import java.io.IOException

/**
 * Everything the hev style flow needs from the network stack that owns it. [com.ajkvpn.kh.core.NetStack]
 * implements it, so the flow code never touches NetStack internals and has no dependency on how packets reach
 * the TUN or how tunnels are opened.
 */
interface FlowHost {
    /** Writes one IPv4 packet to the TUN. Must consume [b] before returning (the buffer is reused). */
    fun writePacket(b: ByteArray, len: Int)

    /** Opens the upstream tunnel (AJK, VayDNS or V2ray, whichever the profile uses) for one connection. */
    @Throws(IOException::class)
    fun openTcp(host: String, port: Int): Tunnel

    /** Runs a flow's reader / writer / closer task on the stack's thread pool. */
    fun execute(task: Runnable)

    /** Next IPv4 identification value. */
    fun nextPacketId(): Int

    /** Called once when a flow closes so the stack drops it from its session table. */
    fun flowClosed(key: Any, flow: TcpFlow)

    /** Payload byte counters for the UI. */
    fun addUp(n: Long)
    fun addDown(n: Long)
}
