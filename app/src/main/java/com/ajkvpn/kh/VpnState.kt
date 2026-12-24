package com.ajkvpn.kh

import android.os.Handler
import android.os.Looper
import java.util.concurrent.CopyOnWriteArrayList

enum class Status { IDLE, CONNECTING, CONNECTED, ERROR }

/** Process-wide VPN state shared between the service and the UI. Listeners are always called on the main thread. */
object VpnState {
    @Volatile var status: Status = Status.IDLE
    @Volatile var error: String? = null
    @Volatile var serverId: String? = null
    /** This connection goes through Cloudflare WARP, and how far it is: 1 = to the server, 2 = to Cloudflare, 3 = waiting for internet, 4 = connected. */
    @Volatile var warp: Boolean = false
    @Volatile var stage: Int = 1
    /** Smart connect is still looking for the fastest working server (status CONNECTING). */
    @Volatile var picking: Boolean = false
    @Volatile var percent: Int = 0          // stage 3: download speed on the way to "good"
    @Volatile var kbps: Int = 0
    @Volatile var connectedAt: Long = 0L
    @Volatile var upBytes: Long = 0L
    @Volatile var downBytes: Long = 0L

    private val main = Handler(Looper.getMainLooper())
    val listeners = CopyOnWriteArrayList<() -> Unit>()

    fun set(s: Status, err: String? = null) {
        val was = status
        status = s
        error = ErrText.clean(err)          // toasts / status line never show the server host, domain or IP
        if (s != Status.CONNECTING) picking = false
        if (s == Status.CONNECTING) { stage = 1; percent = 0; kbps = 0 }
        if (s == Status.CONNECTED) stage = 4
        if (s == Status.CONNECTED) connectedAt = System.currentTimeMillis()
        if (s == Status.IDLE || s == Status.ERROR) { upBytes = 0; downBytes = 0 }
        changed()
        if (s != was) VpnToggle.refresh(App.ctx)          // widget and "Connect" notification
    }

    fun changed() {
        main.post { for (l in listeners) l() }
    }
}
