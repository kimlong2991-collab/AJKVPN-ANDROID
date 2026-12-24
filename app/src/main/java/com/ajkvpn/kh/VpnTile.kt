package com.ajkvpn.kh

import android.annotation.SuppressLint
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Context
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.annotation.RequiresApi

/** Button in the Control Center / Quick Settings (Android 7+): tap = connect, tap again = disconnect. */
@RequiresApi(24)
class VpnTile : TileService() {
    private var shown = ""
    private val listener: () -> Unit = { show() }

    override fun onStartListening() {
        shown = ""
        VpnState.listeners.remove(listener)
        VpnState.listeners.add(listener)
        Store.init(this)
        show()
        if (!Store.isLoaded) Store.whenLoaded { show() }       // the server's name follows as soon as the list is read
    }

    override fun onStopListening() { VpnState.listeners.remove(listener) }

    override fun onDestroy() {
        VpnState.listeners.remove(listener)
        super.onDestroy()
    }

    override fun onClick() {
        if (VpnToggle.toggle(this)) show() else openApp()
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    @Suppress("DEPRECATION")
    private fun openApp() {
        try {
            if (Build.VERSION.SDK_INT >= 34) startActivityAndCollapse(VpnToggle.openPending(this))
            else startActivityAndCollapse(VpnToggle.openIntent(this))
        } catch (ignored: Exception) { }
    }

    private fun show() {
        val t = qsTile ?: return
        val st = VpnState.status
        val name = if (Store.isLoaded) Store.find(if (VpnToggle.isOn) VpnState.serverId else Store.selectedId)?.profile?.name.orEmpty() else ""
        val sub = when (st) {
            Status.CONNECTING -> L10n.t(if (VpnState.picking) "Finding the fastest server…" else getString(R.string.st_connecting))
            Status.CONNECTED -> name.ifEmpty { L10n.t(getString(R.string.st_connected)) }
            else -> name.ifEmpty { L10n.t(getString(R.string.st_idle)) }
        }
        val now = "$st|$sub"
        if (now == shown) return                               // the speed ticker calls this every second
        t.state = if (VpnToggle.isOn) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        t.label = getString(R.string.app_title)
        if (Build.VERSION.SDK_INT >= 29) t.subtitle = sub
        t.contentDescription = getString(R.string.app_title) + ", " + sub
        t.icon = Icon.createWithResource(this, R.drawable.ic_power)
        try {
            t.updateTile()
            shown = now
        } catch (ignored: Exception) { }                       // the panel was closed meanwhile
    }

    companion object {
        /** Android 13+: the system's own "Add tile?" question. [result] on the main thread: true = it is there now. */
        @RequiresApi(33)
        fun askToAdd(ctx: Context, result: (Boolean) -> Unit) {
            val sb = ctx.getSystemService(StatusBarManager::class.java) ?: return result(false)
            sb.requestAddTileService(
                ComponentName(ctx, VpnTile::class.java), ctx.getString(R.string.app_title),
                Icon.createWithResource(ctx, R.drawable.ic_power), ctx.mainExecutor
            ) { code ->
                result(code == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED || code == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED)
            }
        }
    }
}
