package com.ajkvpn.kh.ui

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import com.ajkvpn.kh.R

/**
 * App icon choice (Settings > Theme > App icon). Every icon is an activity-alias in the manifest that opens MainScreen;
 * exactly one is enabled, and the launcher shows that one. ".MainActivity" is the default icon (same name as the launcher
 * entry of older versions, so existing home-screen icons keep working).
 */
object AppIcons {
    class Icon(val id: String, val name: String, val alias: String, val res: Int)

    val all = listOf(
        Icon("default", "Blue", "com.ajkvpn.kh.MainActivity", R.mipmap.ic_launcher),
        Icon("purple", "Purple", "com.ajkvpn.kh.Icon_Purple", R.mipmap.ic_launcher_purple),
        Icon("pink", "Pink", "com.ajkvpn.kh.Icon_Pink", R.mipmap.ic_launcher_pink),
        Icon("red", "Red", "com.ajkvpn.kh.Icon_Red", R.mipmap.ic_launcher_red),
        Icon("gold", "Gold", "com.ajkvpn.kh.Icon_Gold", R.mipmap.ic_launcher_gold),
        Icon("green", "Green", "com.ajkvpn.kh.Icon_Green", R.mipmap.ic_launcher_green),
        Icon("silver", "Silver", "com.ajkvpn.kh.Icon_Silver", R.mipmap.ic_launcher_silver),
    )

    /** The icon the launcher shows now. */
    fun current(ctx: Context): Icon {
        val pm = ctx.packageManager
        for (i in all) {
            val st = pm.getComponentEnabledSetting(ComponentName(ctx.packageName, i.alias))
            val on = st == PackageManager.COMPONENT_ENABLED_STATE_ENABLED ||
                (st == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT && i.id == "default")
            if (on) return i
        }
        return all[0]
    }

    /**
     * Shows [id] on the home screen: the new alias is enabled first, then the others are disabled (so there is never a
     * moment without a launcher entry). The launcher may take a few seconds; some launchers move the icon to the end.
     */
    fun select(ctx: Context, id: String) {
        val pick = all.firstOrNull { it.id == id } ?: return
        if (current(ctx).id == pick.id) return
        val pm = ctx.packageManager
        pm.setComponentEnabledSetting(ComponentName(ctx.packageName, pick.alias),
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP)
        for (i in all) if (i.id != pick.id) {
            pm.setComponentEnabledSetting(ComponentName(ctx.packageName, i.alias),
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
        }
    }
}
