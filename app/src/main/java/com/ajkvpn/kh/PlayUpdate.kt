package com.ajkvpn.kh

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.IntentSenderRequest
import com.google.android.play.core.appupdate.AppUpdateInfo
import com.google.android.play.core.appupdate.AppUpdateManager
import com.google.android.play.core.appupdate.AppUpdateManagerFactory
import com.google.android.play.core.appupdate.AppUpdateOptions
import com.google.android.play.core.install.InstallStateUpdatedListener
import com.google.android.play.core.install.model.AppUpdateType
import com.google.android.play.core.install.model.InstallStatus
import com.google.android.play.core.install.model.UpdateAvailability

/**
 * Google Play In-App Updates (Android 5.0+, the same minimum as the app).
 *
 * Normal release: "flexible" update. Google Play asks once, downloads in the background, the app shows the progress and
 * installs when the user taps Restart.
 * Release published with inAppUpdatePriority 4 or 5 (Play Developer API): required, Google's full-screen "immediate" update.
 */
object PlayUpdate : UpdateSource {
    private const val PREFS = "ajkvpn_ui"
    private const val KEY_LATER_CODE = "upd_later_code"
    private const val KEY_LATER_AT = "upd_later_at"
    private const val KEY_IMMEDIATE = "upd_immediate"
    private const val SNOOZE_MS = 24 * 60 * 60 * 1000L
    private const val REQUIRED_PRIORITY = 4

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
    override var listener: (() -> Unit)? = null
    override val background = true

    /** Set by the screen: opens Google Play's window, and shows the sheet when a download ended without it. */
    private var launcher: ActivityResultLauncher<IntentSenderRequest>? = null
    private var showSheet: (() -> Unit)? = null

    private var manager: AppUpdateManager? = null
    private var watching = false
    private var flowOpen = false
    private var readyDeclined = false      // "Later" on a finished download: not asked again until the next app start

    private fun manager(ctx: Context): AppUpdateManager =
        manager ?: AppUpdateManagerFactory.create(ctx.applicationContext).also { manager = it }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun set(s: UpdateState, why: String = "") {
        state = s
        error = why
        listener?.invoke()
    }

    // ------------------------------------------------------------------ screen
    fun attach(l: ActivityResultLauncher<IntentSenderRequest>, show: () -> Unit) {
        launcher = l
        showSheet = show
    }

    /** After a rotation the new screen may be attached already: only the own one is removed. */
    fun detach(l: ActivityResultLauncher<IntentSenderRequest>) {
        if (launcher !== l) return
        launcher = null
        showSheet = null
    }

    // ------------------------------------------------------------------ check
    private fun query(ctx: Context, ok: (AppUpdateInfo) -> Unit, failed: () -> Unit) {
        try {
            manager(ctx).appUpdateInfo
                .addOnSuccessListener { ok(it) }
                .addOnFailureListener { failed() }      // no Play Store, not installed from Play, no internet ...
        } catch (e: Exception) {
            failed()
        }
    }

    private fun running(i: AppUpdateInfo) = when (i.installStatus()) {
        InstallStatus.PENDING, InstallStatus.DOWNLOADING, InstallStatus.INSTALLING -> true
        else -> false
    }

    private fun take(i: AppUpdateInfo) {
        val size = i.totalBytesToDownload()
        info = UpdateInfo(
            versionCode = i.availableVersionCode().toLong(),
            version = "",                                  // Google Play only tells the code
            title = "New version available",
            description = "",
            url = "",
            size = size,
            force = i.updatePriority() >= REQUIRED_PRIORITY
        )
        if (total <= 0L) total = size
    }

    override fun check(context: Context, result: (info: UpdateInfo?, ok: Boolean) -> Unit) {
        val ctx = context.applicationContext
        if (info != null && (state == UpdateState.DOWNLOADING || state == UpdateState.READY || state == UpdateState.WAITING)) {
            result(info, true)
            return
        }
        query(ctx, { i ->
            val downloaded = i.installStatus() == InstallStatus.DOWNLOADED
            val offered = i.updateAvailability() == UpdateAvailability.UPDATE_AVAILABLE ||
                i.updateAvailability() == UpdateAvailability.DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS
            if (downloaded || running(i) || offered) {
                total = 0L
                done = 0L
                take(i)
                when {
                    downloaded -> ready()                  // downloaded last time, app closed before the restart
                    running(i) -> { watch(ctx); progress(i.bytesDownloaded(), i.totalBytesToDownload()) }
                    else -> set(UpdateState.IDLE)
                }
                result(info, true)
            } else {
                info = null
                set(UpdateState.IDLE)
                result(null, i.updateAvailability() == UpdateAvailability.UPDATE_NOT_AVAILABLE)
            }
        }, { result(null, false) })
    }

    // ------------------------------------------------------------------ download
    override fun download(context: Context) {
        if (state == UpdateState.DOWNLOADING || state == UpdateState.WAITING) return
        val ctx = context.applicationContext
        set(UpdateState.WAITING)
        // always a fresh answer: one AppUpdateInfo can start only one update
        query(ctx, { i ->
            if (i.installStatus() == InstallStatus.DOWNLOADED) {
                take(i)
                ready()
            } else {
                val first = if (info?.force == true) AppUpdateType.IMMEDIATE else AppUpdateType.FLEXIBLE
                val second = if (first == AppUpdateType.IMMEDIATE) AppUpdateType.FLEXIBLE else AppUpdateType.IMMEDIATE
                val type = listOf(first, second).firstOrNull { i.isUpdateTypeAllowed(it) }
                done = 0L
                total = i.totalBytesToDownload()
                when {
                    type == null -> {                      // not possible inside the app on this phone: the store page
                        if (openStore(context)) set(UpdateState.IDLE)
                        else set(UpdateState.FAILED, "Could not open Google Play")
                    }
                    !start(ctx, i, type) -> set(UpdateState.FAILED, "Google Play could not start the update. Try again.")
                }
            }
        }, { set(UpdateState.FAILED, "Google Play did not answer. Check your internet and try again.") })
    }

    private fun start(ctx: Context, i: AppUpdateInfo, type: Int): Boolean {
        val l = launcher ?: return false
        watch(ctx)
        flowOpen = try {
            manager(ctx).startUpdateFlowForResult(i, l, AppUpdateOptions.newBuilder(type).build())
        } catch (e: Exception) {
            false
        }
        prefs(ctx).edit().putBoolean(KEY_IMMEDIATE, flowOpen && type == AppUpdateType.IMMEDIATE).apply()
        if (!flowOpen) unwatch()
        return flowOpen
    }

    /** Answer of Google Play's own window. */
    fun onFlowResult(ctx: Context, code: Int) {
        flowOpen = false
        if (code == Activity.RESULT_OK) {
            // the download may already have reported progress, or even its end
            if (state == UpdateState.WAITING) set(UpdateState.DOWNLOADING)
            return
        }
        prefs(ctx).edit().putBoolean(KEY_IMMEDIATE, false).apply()
        unwatch()
        if (code == Activity.RESULT_CANCELED) set(UpdateState.IDLE)
        else set(UpdateState.FAILED, "Google Play could not start the update. Try again.")
    }

    private val installs = InstallStateUpdatedListener { s ->
        when (s.installStatus()) {
            InstallStatus.PENDING, InstallStatus.DOWNLOADING -> progress(s.bytesDownloaded(), s.totalBytesToDownload())
            InstallStatus.DOWNLOADED -> {
                ready()
                if (listener == null) showSheet?.invoke()
            }
            InstallStatus.FAILED -> { unwatch(); set(UpdateState.FAILED, "Google Play could not finish the update. Try again.") }
            InstallStatus.CANCELED -> { unwatch(); set(UpdateState.IDLE) }
            InstallStatus.INSTALLED -> unwatch()
        }
    }

    private fun watch(ctx: Context) {
        if (watching) return
        watching = true
        manager(ctx).registerListener(installs)
    }

    private fun unwatch() {
        if (!watching) return
        watching = false
        manager?.unregisterListener(installs)
    }

    private fun progress(bytes: Long, all: Long) {
        done = bytes
        if (all > 0) total = all
        set(UpdateState.DOWNLOADING)
    }

    private fun ready() {
        unwatch()
        if (total > 0) done = total
        set(UpdateState.READY)
    }

    /** Google Play offers no cancel to apps; the user can stop the download in the Play Store. */
    override fun cancel() {}

    // ------------------------------------------------------------------ install
    /** Google Play closes the app, installs and opens it again. */
    override fun install(ctx: Context): Boolean = try {
        manager(ctx).completeUpdate().addOnFailureListener {
            set(UpdateState.FAILED, "Google Play could not finish the update. Try again.")
        }
        true
    } catch (e: Exception) {
        false
    }

    /** Back in the app: a finished download is offered again, an interrupted required update goes on. */
    fun onResume(context: Context) {
        val ctx = context.applicationContext
        if (flowOpen) {                                    // Play's window is gone and gave no answer
            flowOpen = false
            if (state == UpdateState.WAITING) set(UpdateState.IDLE)
        }
        if (!autoChecked) return
        query(ctx, { i ->
            when {
                i.installStatus() == InstallStatus.DOWNLOADED -> {
                    if (state != UpdateState.READY) { take(i); ready() }
                    if (!readyDeclined) showSheet?.invoke()
                }
                i.updateAvailability() == UpdateAvailability.DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS &&
                    prefs(ctx).getBoolean(KEY_IMMEDIATE, false) && i.isUpdateTypeAllowed(AppUpdateType.IMMEDIATE) ->
                    if (!flowOpen) start(ctx, i, AppUpdateType.IMMEDIATE)
            }
        }, {})
    }

    // ------------------------------------------------------------------ later
    override fun later(ctx: Context) {
        when (state) {
            UpdateState.READY -> readyDeclined = true
            UpdateState.IDLE, UpdateState.FAILED -> info?.let {
                prefs(ctx).edit().putLong(KEY_LATER_CODE, it.versionCode).putLong(KEY_LATER_AT, System.currentTimeMillis()).apply()
            }
            else -> {}
        }
    }

    override fun snoozed(ctx: Context): Boolean {
        val i = info ?: return false
        if (i.force || state != UpdateState.IDLE) return false
        val p = prefs(ctx)
        val age = System.currentTimeMillis() - p.getLong(KEY_LATER_AT, 0L)
        return p.getLong(KEY_LATER_CODE, 0L) == i.versionCode && age in 0 until SNOOZE_MS
    }

    // ------------------------------------------------------------------ store page
    fun openStore(ctx: Context): Boolean {
        fun open(url: String, inPlay: Boolean): Boolean = try {
            val i = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (inPlay) i.setPackage("com.android.vending")
            ctx.startActivity(i)
            true
        } catch (e: Exception) {
            false
        }
        return open("market://details?id=" + ctx.packageName, true) ||
            open("https://play.google.com/store/apps/details?id=" + ctx.packageName, false)
    }
}
