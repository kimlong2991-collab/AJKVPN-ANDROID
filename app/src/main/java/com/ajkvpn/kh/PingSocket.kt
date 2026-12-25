package com.ajkvpn.kh

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import com.ajkvpn.kh.core.IcmpRelay
import java.io.FileDescriptor
import java.io.IOException
import java.net.InetAddress

/** Android's ping socket: echo requests and their answers without root (used by EZ Tunnel ICMP servers). */
class PingSocket : IcmpRelay.Pinger {
    private val fd: FileDescriptor = try {
        Os.socket(OsConstants.AF_INET, OsConstants.SOCK_DGRAM, OsConstants.IPPROTO_ICMP)
    } catch (e: ErrnoException) {
        throw IOException("This phone does not let apps send pings")
    }

    init {
        for (o in listOf(OsConstants.SO_RCVBUF, OsConstants.SO_SNDBUF))
            try { Os.setsockoptInt(fd, OsConstants.SOL_SOCKET, o, 1 shl 20) } catch (ignored: Throwable) { }   // Android 8+
    }

    override fun send(icmp: ByteArray, len: Int, to: InetAddress) {
        try { Os.sendto(fd, icmp, 0, len, 0, to, 0) } catch (e: ErrnoException) { throw IOException(e.message) }
    }

    /** Waits half a second at most: closing the socket would not wake a blocked read. */
    override fun receive(buf: ByteArray): Int = try {
        val p = StructPollfd().also { it.fd = fd; it.events = OsConstants.POLLIN.toShort() }
        if (Os.poll(arrayOf(p), 500) <= 0) 0 else Os.read(fd, buf, 0, buf.size)
    } catch (e: ErrnoException) {
        throw IOException(e.message)
    }

    override fun close() {
        try { Os.close(fd) } catch (ignored: ErrnoException) { }
    }
}
