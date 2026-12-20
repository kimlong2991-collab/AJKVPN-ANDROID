package com.ajkvpn.kh.ui

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.pm.ShortcutManagerCompat
import java.io.File

/**
 * 1.4.17 – 1.4.20 had coloured launcher icons and then an own-logo picture with a home-screen shortcut. Both are gone
 * (only the wallpaper stayed). On start this puts things back once: normal launcher icon, own logo file deleted, the
 * logo shortcut removed from the launcher's list (an already pinned one shows as disabled and can be deleted).
 */
object AppLogo {
    private const val SHORTCUT_ID = "ajk_own_logo"
    private var done = false

    fun cleanup(ctx: Context) {
        if (done) return
        done = true
        val app = ctx.applicationContext
        val f = File(app.filesDir, "logo.png")
        if (f.exists()) {
            f.delete()
            try { ShortcutManagerCompat.disableShortcuts(app, listOf(SHORTCUT_ID), "AJK VPN") } catch (e: Throwable) { }
        }
        resetOldIcons(app)
    }

    /** If a coloured icon of 1.4.17 was picked, the normal icon is switched back on (the old aliases stay hidden). */
    private fun resetOldIcons(ctx: Context) {
        val pm = ctx.packageManager
        val pkg = ctx.packageName
        val old = listOf("Icon_Purple", "Icon_Pink", "Icon_Red", "Icon_Gold", "Icon_Green", "Icon_Silver")
        try {
            val anyOld = old.any {
                pm.getComponentEnabledSetting(ComponentName(pkg, "$pkg.$it")) == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            }
            val main = ComponentName(pkg, "$pkg.MainActivity")
            if (!anyOld && pm.getComponentEnabledSetting(main) != PackageManager.COMPONENT_ENABLED_STATE_DISABLED) return
            pm.setComponentEnabledSetting(main, PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, PackageManager.DONT_KILL_APP)
            for (n in old) pm.setComponentEnabledSetting(ComponentName(pkg, "$pkg.$n"),
                PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, PackageManager.DONT_KILL_APP)
        } catch (e: Throwable) { }
    }
}
