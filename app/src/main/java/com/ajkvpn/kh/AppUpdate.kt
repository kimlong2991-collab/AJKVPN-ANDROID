package com.ajkvpn.kh

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.core.content.FileProvider
import java.io.File

/**
 * In-app update of the website APK: reads appupdate.json, downloads the APK and opens the Android installer.
 * The download lives here (not in the sheet), so it goes on when the screen is rotated or left.
 */
object AppUpdate : UpdateSource {
    override var autoChecked = false
    override var info: UpdateInfo? = null
        private set
    override var state = UpdateState.IDLE
        private set
    override var done = 0L
        private set
    override var total = 0L
        private set
    override var error = ""
        private set
    var file: File? = null
        private set
    override var listener: (() -> Unit)? = null
    override val background = false

    private val ui = Handler(Looper.getMainLooper())
    @Volatile private var job = 0

    private fun installed(ctx: Context): PackageInfo = ctx.packageManager.getPackageInfo(ctx.packageName, 0)

    @Suppress("DEPRECATION")
    private fun code(p: PackageInfo): Long = if (Build.VERSION.SDK_INT >= 28) p.longVersionCode else p.versionCode.toLong()

    /** Android 7+ installers take a content:// link; older ones only a file they can read themselves. */
    private fun dir(ctx: Context): File =
        File((if (Build.VERSION.SDK_INT >= 24) ctx.cacheDir else ctx.externalCacheDir ?: ctx.cacheDir), "update").apply { mkdirs() }

    /** [result] on the main thread: the newer version, null = up to date; [ok] false = could not check. */
    override fun check(context: Context, result: (info: UpdateInfo?, ok: Boolean) -> Unit) {
        val ctx = context.applicationContext
        Store.io.execute {
            var found: UpdateInfo? = null
            var ok = false
            try {
                val parsed = UpdateInfo.parse(UpdateNet.text(BuildConfig.UPDATE_URL))
                if (parsed != null) {
                    ok = true
                    val me = installed(ctx)
                    if (parsed.isNewer(code(me), me.versionName ?: "")) {
                        found = if (parsed.size > 0) parsed else parsed.copy(size = UpdateNet.size(parsed.url))
                    }
                }
            } catch (e: Exception) {
                // no internet, GitHub not reachable ... : try again next time
            }
            val f = found
            ui.post {
                if (f != null) offer(ctx, f)
                result(f, ok)
            }
        }
    }

    private fun offer(ctx: Context, new: UpdateInfo) {
        if (state == UpdateState.DOWNLOADING) return
        info = new
        total = new.size
        done = 0L
        error = ""
        state = UpdateState.IDLE
        // downloaded earlier (app closed before "Install"): no second download
        val old = File(dir(ctx), name(new))
        dir(ctx).listFiles()?.forEach { if (it.name != old.name) it.delete() }
        file = if (old.exists() && problem(ctx, old) == null) old else null
        if (file != null) {
            state = UpdateState.READY
            total = old.length()
            done = total
        }
    }

    private fun name(i: UpdateInfo) = "AJKVPN-" + (if (i.versionCode > 0) i.versionCode.toString() else i.version.replace(Regex("[^0-9A-Za-z.]"), "_")) + ".apk"

    override fun download(context: Context) {
        val ctx = context.applicationContext
        val i = info ?: return
        if (state == UpdateState.DOWNLOADING) return
        val mine = ++job
        state = UpdateState.DOWNLOADING
        done = 0L
        error = ""
        file = null
        listener?.invoke()
        Store.io.execute {
            val target = File(dir(ctx), name(i))
            var failed: String? = null
            var finished = false
            try {
                var last = 0L
                finished = UpdateNet.download(i.url, target, i.size, { job != mine }) { d, t ->
                    val now = System.currentTimeMillis()
                    if (now - last >= 80 || d == t) {             // about 12 screen updates a second
                        last = now
                        ui.post { if (job == mine && state == UpdateState.DOWNLOADING) { done = d; total = t; listener?.invoke() } }
                    }
                }
                if (finished) {
                    failed = problem(ctx, target)
                    if (failed != null) target.delete()
                }
            } catch (e: Exception) {
                failed = "Download failed. Check your internet and try again."
            }
            val f = failed
            ui.post {
                if (job != mine) return@post
                if (f != null) { state = UpdateState.FAILED; error = f }
                else if (finished) { state = UpdateState.READY; file = target; done = target.length(); total = done }
                listener?.invoke()
            }
        }
    }

    override fun cancel() {
        if (state != UpdateState.DOWNLOADING) return
        job++
        state = UpdateState.IDLE
        done = 0L
        listener?.invoke()
    }

    /** Why this APK must not be installed, or null when it is a newer version of this app. */
    @Suppress("DEPRECATION")
    private fun problem(ctx: Context, apk: File): String? {
        val pm = ctx.packageManager
        val new = pm.getPackageArchiveInfo(apk.path, 0) ?: return "The downloaded file is not a valid APK."
        if (new.packageName != ctx.packageName) return "The downloaded APK is a different app."
        if (code(new) <= code(installed(ctx))) return "The APK on the server is not newer than your version."
        // Android refuses another signing key anyway; this only says why
        val a = pm.getPackageArchiveInfo(apk.path, PackageManager.GET_SIGNATURES)?.signatures
        val b = pm.getPackageInfo(ctx.packageName, PackageManager.GET_SIGNATURES).signatures
        if (a != null && b != null && a.isNotEmpty() && b.isNotEmpty() && a.map { it.toCharsString() }.toSet() != b.map { it.toCharsString() }.toSet()) {
            return "The APK is signed with a different key, so it cannot update this app."
        }
        return null
    }

    /** Android 8+: the user has to allow this app to install apps, once. */
    override fun canInstall(ctx: Context): Boolean = Build.VERSION.SDK_INT < 26 || ctx.packageManager.canRequestPackageInstalls()

    override fun openInstallSetting(ctx: Context): Boolean = try {
        ctx.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + ctx.packageName)))
        true
    } catch (e: Exception) {
        false
    }

    override fun install(ctx: Context): Boolean = try {
        val apk = file!!
        val uri = if (Build.VERSION.SDK_INT >= 24) FileProvider.getUriForFile(ctx, ctx.packageName + ".qr", apk) else Uri.fromFile(apk)
        val i = Intent(Intent.ACTION_VIEW)
        i.setDataAndType(uri, "application/vnd.android.package-archive")
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(i)
        true
    } catch (e: Exception) {
        false
    }
}
