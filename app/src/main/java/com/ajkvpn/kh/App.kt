package com.ajkvpn.kh

import android.app.Application
import android.os.Looper
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        ctx = applicationContext
        L10n.init(this)
        // lock-link encryption: the developer's own key from build config (empty = built-in key)
        com.ajkvpn.kh.core.Profile.configureLock(BuildConfig.LOCK_KEY, BuildConfig.LOCK_AAD, BuildConfig.LOCK_ACCEPT_LEGACY)
        // EZ Tunnel servers: the program is packed as a native library, the only place Android lets an app run a program from
        com.ajkvpn.kh.core.EzTunnel.init(File(applicationInfo.nativeLibraryDir, "libeztunnel.so"), File(filesDir, "ez")) { PingSocket() }
        Store.init(this)
        Store.loadAsync()          // servers / subscriptions load in the background: the first screen never waits for them
        // stable device ID (same HWID shown in the menu) + name: the server's device limit counts by this ID
        com.ajkvpn.kh.core.AjkChannel.setDevice(Store.deviceUuid, "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} - Android")
        VpnToggle.refresh(this)    // a widget may still show the state of a killed process
        Integrity.verify(this)
        com.ajkvpn.kh.core.AjkChannel.setAttest(Integrity.currentSha256(this))   // server's SHA256 check (Android only)
        // killed while hotspot guests were routed into the VPN, and the VPN did not come back: give them normal internet
        android.os.Handler(Looper.getMainLooper()).postDelayed({
            if (AjkVpnService.instance == null) RootHotspot.clean(this)
        }, 15_000)
        val old = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            if (t === Looper.getMainLooper().thread) {
                // keep the trace so the next launch can show it
                try {
                    val sw = StringWriter()
                    e.printStackTrace(PrintWriter(sw))
                    File(filesDir, CRASH_FILE).writeText(sw.toString().take(6000))
                } catch (x: Exception) { /* ignore */ }
                old?.uncaughtException(t, e)
            } else {
                // a failure on a worker thread (network/tunnel) must never take the whole app down
                android.util.Log.e("AJK", "background thread " + t.name + " failed", e)
            }
        }
    }

    companion object {
        @Volatile lateinit var ctx: android.content.Context
        const val CRASH_FILE = "last_crash.txt"
    }
}
