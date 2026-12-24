package com.ajkvpn.kh

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import androidx.core.app.NotificationCompat
import java.util.UUID

/**
 * One tap on / off from outside the app: Control Center tile ([VpnTile], Android 7+), home-screen widget ([VpnWidget],
 * every Android) and the "Connect" notification (every Android; on by default on 5 / 6, which have no tiles for apps).
 */
object VpnToggle {
    const val ACTION_TOGGLE = "com.ajkvpn.kh.TOGGLE"
    const val ACTION_ON = "com.ajkvpn.kh.ON"
    /** Opens the app and connects: the first time, when the disclosure or Android's VPN permission is still missing. */
    const val ACTION_OPEN_CONNECT = "com.ajkvpn.kh.OPEN_CONNECT"
    private const val EXTRA_KEY = "k"
    private const val PREFS = "ajkvpn_ui"
    private const val CHANNEL = "vpn_switch"
    private const val NOTIF_ID = 2

    val isOn: Boolean get() = VpnState.status == Status.CONNECTED || VpnState.status == Status.CONNECTING

    /**
     * The VPN ran before, so it can (most likely) start without a screen. Used to draw the buttons. VpnService.prepare() is not asked
     * here: it takes the VPN over and would switch off another VPN app that is running. Only a tap may do that ([connect]).
     */
    private fun likelyReady(ctx: Context): Boolean {
        Store.init(ctx)
        return Store.hasConsent() && ui(ctx).getBoolean("vpn_granted", false) && Store.selected() != null
    }

    fun granted(ctx: Context, yes: Boolean) {
        if (ui(ctx).getBoolean("vpn_granted", false) != yes) ui(ctx).edit().putBoolean("vpn_granted", yes).apply()
    }

    private fun ui(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** False = the app has to be opened first ([openIntent]). */
    fun toggle(ctx: Context): Boolean {
        if (isOn) {
            AjkVpnService.stop(ctx)
            return true
        }
        return connect(ctx)
    }

    fun connect(ctx: Context): Boolean {
        if (isOn) return true
        return try {
            Store.init(ctx)
            val id = Store.selected()?.id
            if (id == null || !Store.hasConsent()) return false
            if (VpnService.prepare(ctx.applicationContext) != null) {
                granted(ctx, false)
                return false
            }
            AjkVpnService.start(ctx, id, pick = true)
            true
        } catch (e: Exception) {                         // Android 12+ refused a start from the background
            false
        }
    }

    // ---- "open and connect" carries a key only this app knows: another app that opens the screen cannot switch the VPN on
    private fun key(ctx: Context): String {
        val p = ui(ctx)
        return p.getString("switch_key", null) ?: UUID.randomUUID().toString().also { p.edit().putString("switch_key", it).apply() }
    }

    fun openIntent(ctx: Context): Intent = Intent(ctx, MainScreen::class.java).setAction(ACTION_OPEN_CONNECT)
        .putExtra(EXTRA_KEY, key(ctx)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun isOpenConnect(ctx: Context, i: Intent): Boolean =
        i.action == ACTION_OPEN_CONNECT && i.getStringExtra(EXTRA_KEY) == key(ctx)

    fun flags(): Int = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0)

    fun openPending(ctx: Context): PendingIntent = PendingIntent.getActivity(ctx, 21, openIntent(ctx), flags())

    /** What a button outside the app does when tapped. */
    fun pending(ctx: Context, action: String): PendingIntent =
        if (isOn || likelyReady(ctx)) PendingIntent.getBroadcast(ctx, if (action == ACTION_ON) 22 else 23, Intent(ctx, VpnSwitch::class.java).setAction(action), flags())
        else openPending(ctx)

    // ------------------------------------------------------------------ "Connect" notification while the VPN is off
    /** Android 7+ has the tile, so it is off there until the user wants it. */
    fun notifOn(ctx: Context): Boolean =
        ui(ctx).getBoolean("connect_notif", Build.VERSION.SDK_INT < 24)

    fun setNotif(ctx: Context, on: Boolean) {
        ui(ctx).edit().putBoolean("connect_notif", on).apply()
        refresh(ctx)
    }

    /** The VPN went on / off, or something the buttons show changed. Any thread. */
    fun refresh(context: Context) {
        val ctx = context.applicationContext
        Store.io.execute {
            try { VpnWidget.update(ctx) } catch (e: Exception) { android.util.Log.w("AJK", "widget: ${e.message}") }
            try { notification(ctx) } catch (e: Exception) { android.util.Log.w("AJK", "notification: ${e.message}") }
        }
    }

    @Synchronized
    private fun notification(ctx: Context) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val server = Store.selected()
        if (isOn || server == null || !notifOn(ctx)) {
            nm.cancel(NOTIF_ID)
            return
        }
        if (Build.VERSION.SDK_INT >= 26) {
            val ch = NotificationChannel(CHANNEL, L10n.t("Connect button"), NotificationManager.IMPORTANCE_LOW)
            ch.setShowBadge(false)
            nm.createNotificationChannel(ch)
        }
        val on = pending(ctx, ACTION_ON)
        nm.notify(NOTIF_ID, NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_power)
            .setContentTitle(ctx.getString(R.string.app_title))
            .setContentText(L10n.t("Not connected") + " · " + server.profile.name)
            .setContentIntent(PendingIntent.getActivity(ctx, 0, Intent(ctx, MainScreen::class.java), flags()))
            .setOngoing(true)
            .setShowWhen(false)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(R.drawable.ic_power, L10n.t("Connect"), on)
            .build())
    }
}

/** Taps on the widget and on the notification's "Connect" button. Not exported: only this app's own buttons reach it. */
class VpnSwitch : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val done = if (intent.action == VpnToggle.ACTION_ON) VpnToggle.connect(ctx) else VpnToggle.toggle(ctx)
        if (done) return
        try { ctx.startActivity(VpnToggle.openIntent(ctx)) } catch (ignored: Exception) { }
        VpnToggle.refresh(ctx)                           // the button opens the app itself from now on
    }
}
