package com.ajkvpn.kh

import android.content.Context

enum class UpdateState {
    IDLE,
    WAITING,        // Google Play is asked, or its own window is open
    DOWNLOADING,
    READY,
    FAILED
}

/**
 * Where updates come from. Everything here is called, and calls back, on the main thread.
 *  - [PlayUpdate]: Google Play In-App Updates, for the Play bundle (.aab)
 *  - [AppUpdate]: appupdate.json + APK, for the APK from the website (Play cannot update that one)
 */
interface UpdateSource {
    /** The quiet check at app start runs once per process. */
    var autoChecked: Boolean
    val info: UpdateInfo?
    val state: UpdateState
    val done: Long
    val total: Long
    val error: String
    /** The sheet on screen, told about every change. */
    var listener: (() -> Unit)?
    /** true = the download goes on without the sheet and cannot be cancelled by the app. */
    val background: Boolean

    /** [result]: the newer version, null = up to date; ok false = could not check. */
    fun check(context: Context, result: (info: UpdateInfo?, ok: Boolean) -> Unit)
    fun download(context: Context)
    fun cancel()
    fun install(ctx: Context): Boolean

    fun canInstall(ctx: Context): Boolean = true
    fun openInstallSetting(ctx: Context): Boolean = false

    /** The user closed the sheet. */
    fun later(ctx: Context) {}
    /** The user chose "Later" for this version not long ago: the check at app start stays quiet. */
    fun snoozed(ctx: Context): Boolean = false
}

/** SELF_UPDATE is a build constant, so R8 drops the other updater from each release build. */
val updater: UpdateSource get() = if (BuildConfig.SELF_UPDATE) AppUpdate else PlayUpdate

fun installedVersion(ctx: Context): String = try {
    ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: ""
} catch (e: Exception) {
    ""
}
