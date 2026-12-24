package com.ajkvpn.kh

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.widget.RemoteViews

/** Home-screen button (Android 5 and newer): tap = connect, tap again = disconnect. */
class VpnWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) = VpnToggle.refresh(context)

    companion object {
        /** Reads the server list: background thread. */
        fun update(ctx: Context) {
            val m = AppWidgetManager.getInstance(ctx) ?: return          // devices without widgets
            val me = ComponentName(ctx, VpnWidget::class.java)
            if (m.getAppWidgetIds(me)?.isNotEmpty() != true) return
            val st = VpnState.status
            val name = Store.find(if (VpnToggle.isOn) VpnState.serverId else Store.selectedId)?.profile?.name
            val v = RemoteViews(ctx.packageName, R.layout.widget_vpn)
            v.setTextViewText(R.id.w_state, L10n.t(ctx.getString(when (st) {
                Status.CONNECTED -> R.string.st_connected
                Status.CONNECTING -> R.string.st_connecting
                Status.ERROR -> R.string.st_error
                else -> R.string.st_idle_hint
            })))
            v.setTextViewText(R.id.w_name, name ?: ctx.getString(R.string.app_title))
            v.setInt(R.id.w_btn, "setBackgroundResource", when (st) {
                Status.CONNECTED -> R.drawable.widget_on
                Status.CONNECTING -> R.drawable.widget_busy
                else -> R.drawable.widget_off
            })
            v.setContentDescription(R.id.w_btn, L10n.t(ctx.getString(if (VpnToggle.isOn) R.string.disconnect else R.string.connect)))
            v.setOnClickPendingIntent(R.id.w_root, VpnToggle.pending(ctx, VpnToggle.ACTION_TOGGLE))
            m.updateAppWidget(me, v)
        }
    }
}
