package com.ajkvpn.kh

import com.ajkvpn.kh.ui.Spinner
import com.ajkvpn.kh.ui.PingQueue
import android.view.Gravity
import com.ajkvpn.kh.ui.FlagText
import android.Manifest
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.ColorDrawable
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.graphics.drawable.AnimationDrawable
import android.provider.Settings
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.DefaultItemAnimator
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.ajkvpn.kh.databinding.ActivityMainBinding
import com.ajkvpn.kh.ui.Anim
import com.ajkvpn.kh.ui.GroupChips
import com.ajkvpn.kh.ui.DrawerItem
import com.ajkvpn.kh.ui.NightLook
import com.ajkvpn.kh.ui.Orb
import com.ajkvpn.kh.ui.Palette
import com.ajkvpn.kh.ui.ScrollMotion
import com.ajkvpn.kh.ui.LogoMood
import com.ajkvpn.kh.ui.HwidCard
import com.ajkvpn.kh.ui.LangRow
import com.ajkvpn.kh.ui.LanguageSheet
import com.ajkvpn.kh.ui.ThemedMenu
import com.ajkvpn.kh.ui.Themes
import com.ajkvpn.kh.ui.Ui
import com.ajkvpn.kh.ui.UiScale
import com.ajkvpn.kh.ui.dp
import com.ajkvpn.kh.ui.dpi

open class MainActivity : AppCompatActivity() {

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(UiScale.wrap(base))      // same compact size on every display size / font size
    }

    private lateinit var b: ActivityMainBinding
    private lateinit var adapter: ServerAdapter

    private val listener: () -> Unit = { render() }
    private val themeListener: (Palette) -> Unit = { skinAll(it) }
    private val ui = Handler(Looper.getMainLooper())
    private val hideToastRun = Runnable { hideToast() }

    private var lastStatus: Status? = null
    private lateinit var mood: LogoMood           // header logo: angry red anime when connect fails, normal otherwise
    private var pulse: ObjectAnimator? = null
    private var drawerOpen = false
    private var drawerW = 0
    private var sbTop = 0
    private var sbBottom = 0

    private var lastClipTs = 0L
    private var dismissedClip: String? = null
    private var pendingClip: String? = null

    private var lastDown = 0L
    private var lastUp = 0L
    private var lastSample = 0L
    private var lastConnPing = 0L
    private var lastConnPingId: String? = null
    private var downTxt = "↓ 0 bps"
    private var upTxt = "↑ 0 bps"

    private val drawerCurve = PathInterpolator(0.2f, 0.9f, 0.25f, 1f)
    private val itemCurve = PathInterpolator(0.2f, 0.9f, 0.3f, 1f)

    private var itemAnim: RecyclerView.ItemAnimator? = null
    private var emptyAction: () -> Unit = { importFromClipboard() }
    private val switchRun = Runnable { refreshList(waterfall = true) }
    private val restoreAnimRun = Runnable { if (b.rvServers.itemAnimator == null) b.rvServers.itemAnimator = itemAnim }
    private var waterfallPending = false

    private val backCb = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            toggleDrawer(false)
        }
    }

    private val vpnPermission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode == RESULT_OK) startSelected() else toast("VPN permission is required to connect")
    }
    private val notifPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    // ------------------------------------------------------------------ wallpaper (Settings > Theme)
    private var wallpaperDone: (() -> Unit)? = null
    private val wallpaperPick = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@registerForActivityResult
        val done = wallpaperDone
        Thread({
            val r = try { Result.success(com.ajkvpn.kh.ui.Wallpaper.set(this, uri)) } catch (e: Throwable) { Result.failure(e) }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                r.onSuccess { smart ->
                    // the Smart theme takes the picture's colours and is shown at once; cards become 80 % opaque
                    Themes.setSmart(smart, true)
                    Themes.refresh()
                    skinAll(Themes.current)
                    toastSuccess(L10n.t("Wallpaper set · Smart theme from its colours"))
                }.onFailure { toast(L10n.t("Could not use this image") + ": " + (it.message ?: "")) }
                done?.invoke()
            }
        }, "ajk-wallpaper").apply { isDaemon = true }.start()
    }

    /** Opens the gallery / file picker for a wallpaper; [done] runs after it was applied. */
    fun chooseWallpaper(done: () -> Unit) {
        wallpaperDone = done
        try { wallpaperPick.launch("image/*") } catch (e: Exception) { toast(L10n.t("No app to pick an image")) }
    }

    /** Back to the plain theme background; the Smart theme goes away with the picture. */
    fun removeWallpaper() {
        com.ajkvpn.kh.ui.Wallpaper.clear(this)
        Themes.setSmart(null, false)
        Themes.refresh()                // cards solid again
        skinAll(Themes.current)
    }

    /** Wallpaper dim changed (slider): repaint the background only. */
    fun wallpaperDimChanged() { window.setBackgroundDrawable(windowBg(Themes.current)) }

    private fun windowBg(p: Palette): android.graphics.drawable.Drawable =
        com.ajkvpn.kh.ui.Wallpaper.drawable(p) ?: ColorDrawable(p.bg)
    private val qrScan = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val text = it.data?.getStringExtra(QrScanActivity.EXTRA_TEXT)
        if (it.resultCode == RESULT_OK && !text.isNullOrBlank()) Store.whenLoaded { if (!isDestroyed) doImport(text) }
    }

    // ------------------------------------------------------------------ app update
    private val updateSheet by lazy { UpdateSheet(this) }
    private var updatePending = false        // found while the screen was not visible: shown on return

    private fun showUpdate() {
        if (isFinishing || isDestroyed) return
        if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) {
            updatePending = false
            updateSheet.show()
        } else updatePending = true
    }

    /** Google Play's own update window (Play builds only). */
    private val playFlow = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) {
        if (!BuildConfig.SELF_UPDATE) PlayUpdate.onFlowResult(this, it.resultCode)
    }

    private fun checkUpdate(manual: Boolean) {
        if (manual) toast("Checking for update…")
        updater.autoChecked = true
        updater.check(this) { info, ok ->
            if (!ok) updater.autoChecked = false
            if (isFinishing || isDestroyed) return@check
            when {
                info != null -> if (manual || !updater.snoozed(this)) showUpdate()
                !manual -> {}
                ok -> toast("You have the latest version")
                !BuildConfig.SELF_UPDATE && PlayUpdate.openStore(this) -> {}      // Play gave no answer: its page has the Update button
                else -> toast("Could not check for update")
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (updatePending) ui.post { showUpdate() }
        updateSheet.onResume()
        if (!BuildConfig.SELF_UPDATE) PlayUpdate.onResume(this)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (updateSheet.showing) outState.putBoolean("update_sheet", true)
    }

    // ------------------------------------------------------------------ lifecycle
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Themes.init(this)
        Store.init(this)
        com.ajkvpn.kh.ui.Wallpaper.init(this)
        com.ajkvpn.kh.ui.AppLogo.cleanup(this)       // 1.4.17-1.4.20 icon / logo choices are gone
        window.setBackgroundDrawable(windowBg(Themes.current))
        b = ActivityMainBinding.inflate(layoutInflater)
        L10n.views(b.root)              // fixed layout texts (before any data is bound)
        setContentView(b.root)
        WindowCompat.setDecorFitsSystemWindows(window, false)

        ViewCompat.setOnApplyWindowInsetsListener(b.root) { _, insets ->
            val sb = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            sbTop = sb.top
            sbBottom = sb.bottom
            applyInsets()
            insets
        }

        adapter = ServerAdapter(
            onClick = { onServerClicked(it) },
            onEdit = { id -> Store.find(id)?.takeIf { !it.profile.lock }?.let { EditServerSheet(this, it) { refreshList(); render() }.show() } },
            onShare = { id -> Store.find(id)?.takeIf { !it.profile.lock }?.let { ShareSheet(this, it.profile.toShareLink(), profile = it.profile).show() } },
            onDelete = { deleteServer(it) },
            onPing = { id -> Store.find(id)?.let { e -> pingOne(e) } },
            onMenu = { id, v -> showMenu(id, v) },
            onToggle = { sid ->                                   // container header: expand / hide its servers
                Store.subs.firstOrNull { it.id == sid }?.let { it.collapsed = !it.collapsed; Store.save(); refreshList() }
            },
            onSubUpdate = { sid -> Store.subs.firstOrNull { it.id == sid }?.let { updateSubscriptionNow(it) } },
            onSubMenu = { sid, v -> Store.subs.firstOrNull { it.id == sid }?.groupId?.let { showGroupMenu(it, v) } }
        )
        // RecyclerView can throw "Called attach on a child which is not detached" when the list changes while a
        // swipe / entrance animation still owns a row; recover by re-laying out instead of crashing.
        b.rvServers.layoutManager = object : LinearLayoutManager(this) {
            override fun onLayoutChildren(recycler: RecyclerView.Recycler, state: RecyclerView.State) {
                try {
                    super.onLayoutChildren(recycler, state)
                } catch (e: IndexOutOfBoundsException) {
                    b.rvServers.post { adapter.notifyDataSetChanged() }
                } catch (e: IllegalArgumentException) {
                    b.rvServers.post { adapter.notifyDataSetChanged() }
                }
            }
        }
        b.rvServers.adapter = adapter
        SubBoxDecoration(adapter).attach(b.rvServers)                  // soft panel behind a subscription and its servers
        // many servers: rows keep their size, a few more off-screen rows stay bound, and one pool serves the list
        b.rvServers.setHasFixedSize(true)
        b.rvServers.setItemViewCacheSize(12)
        b.rvServers.recycledViewPool.setMaxRecycledViews(0, 24)
        (b.rvServers.itemAnimator as? DefaultItemAnimator)?.supportsChangeAnimations = false
        itemAnim = b.rvServers.itemAnimator
        attachSwipe()
        ScrollMotion(b.rvServers).attach()          // cards fade / glide in and out while scrolling up or down
        // header logo: soft cross-fade between the eye-glow frames with no light flash. Only the OLD frame fades out
        // (drawn on top of the new one, which is already fully opaque). Fading both at once made the two frames
        // half-transparent together and the light background behind the logo shone through on every frame change.
        logoFades()
        mood = LogoMood(b.logoBox, b.ivLogo, b.logoAngryRing, b.logoAnger)

        // holiday scene: stands on the footer
        b.footer.addOnLayoutChangeListener { _, _, top, _, _, _, _, _, _ ->
            b.holiday.place(sbTop, top + dpi(3))
            placeOrb()
        }

        // drawer geometry: 78% of the screen, max 300dp
        drawerW = minOf((resources.displayMetrics.widthPixels * 0.78f).toInt(), dpi(300))
        b.drawer.layoutParams.width = drawerW
        b.drawer.translationX = -drawerW * 1.04f
        b.drawer.onClose = { toggleDrawer(false) }
        buildDrawer()
        onBackPressedDispatcher.addCallback(this, backCb)

        b.btnMenu.setOnClickListener { toggleDrawer(!drawerOpen) }
        b.dscrim.setOnClickListener { toggleDrawer(false) }
        b.btnPower.setOnClickListener { onConnectClicked() }
        b.btnPower.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.94f).scaleY(0.94f).setDuration(90).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    v.animate().scaleX(1f).scaleY(1f).setDuration(220).setInterpolator(OvershootInterpolator(3f)).start()
            }
            false
        }
        b.btnEmptyImport.setOnClickListener { emptyAction() }
        b.btnGroupAdd.setOnClickListener { createGroup() }
        b.btnScan.setOnClickListener { qrScan.launch(Intent(this, QrScanActivity::class.java)) }
        b.btnSubUpdate.setOnClickListener {
            val sub = Store.currentGroup?.let { gid -> Store.subs.firstOrNull { it.groupId == gid } }
            if (sub != null) updateSubscriptionNow(sub)
        }
        PingQueue.clear()
        b.btnTestAll.setOnClickListener { pingAll() }      // no card animation: the ms values just update in place
        b.groupChips.onPick = { switchGroup(it) }
        b.groupChips.onLong = { id, v -> showGroupMenu(id, v) }
        b.btnClipImport.setOnClickListener { pendingClip?.let { doImport(it) } }
        b.clipBanner.setOnClickListener { dismissedClip = pendingClip; hideBanner() }

        b.tvDfoot.text = "AJK VPN · v" + try {
            packageManager.getPackageInfo(packageName, 0).versionName
        } catch (e: Exception) {
            "1.0"
        }

        Themes.listeners.add(themeListener)
        skinAll(Themes.current)
        applyInsets()

        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)

        render()                       // first frame: status + "Loading servers…" only, no list work yet
        showLastCrash()
        if (!BuildConfig.SELF_UPDATE) PlayUpdate.attach(playFlow) { showUpdate() }
        if (savedInstanceState?.getBoolean("update_sheet") == true && updater.info != null) updatePending = true
        else if (!updater.autoChecked) ui.postDelayed({ checkUpdate(false) }, 2500)
        // the server list is filled in as soon as the background load is done (the screen is already open by then)
        val firstLoad = !Store.isLoaded
        Store.whenLoaded {
            if (isDestroyed || isFinishing) return@whenLoaded
            render()
            refreshList(waterfall = firstLoad)     // servers drop in with the usual cascade only when they were really loading
            if (savedInstanceState == null) handleIntent(intent)
            if (hasWindowFocus()) checkClipboard()
            scheduleSubCheck(1500)     // subscription update only after the list is shown
        }
    }

    /** If the app crashed last time, show the error so it can be copied and reported. */
    private fun showLastCrash() {
        val f = java.io.File(filesDir, App.CRASH_FILE)
        if (!f.exists()) return
        val trace = try { f.readText() } catch (e: Exception) { "" }
        f.delete()
        if (trace.isNotBlank()) ui.postDelayed({ ShareSheet(this, trace, "App closed unexpectedly").show() }, 400)
    }

    override fun onDestroy() {
        updateSheet.dismiss()
        if (!BuildConfig.SELF_UPDATE) PlayUpdate.detach(playFlow)
        Themes.listeners.remove(themeListener)
        ui.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun logoAnim(): AnimationDrawable? = b.ivLogo.drawable as? AnimationDrawable

    private fun logoFades() {
        logoAnim()?.apply {
            setEnterFadeDuration(0)
            setExitFadeDuration(110)
        }
    }

    /** Runs the header logo only while the screen is visible (no battery use in the background). */
    private fun animatorsOn(): Boolean = try {
        Settings.Global.getFloat(contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f
    } catch (e: Exception) { true }

    private fun startLogo() {
        val a = logoAnim() ?: return
        val on = animatorsOn()
        if (mood.angryNow) { if (on) mood.resume(); return }    // still failed: keep the angry face
        if (on) { if (!a.isRunning) a.start() } else { a.stop(); a.selectDrawable(8) }   // animations off: eyes-open frame
    }

    override fun onStart() {
        super.onStart()
        startLogo()
        VpnState.listeners.add(listener)
        render()
        if (Store.isLoaded) scheduleSubCheck(1500)   // expired subscriptions update / turn into "Subscription expired" by themselves (after the screen is up)
    }

    override fun onStop() {
        logoAnim()?.stop()
        mood.pause()
        ui.removeCallbacks(expiryRun)
        VpnState.listeners.remove(listener)
        pulse?.cancel()
        pulse = null
        lastStatus = null   // replay the state animation on return
        super.onStop()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) checkClipboard()   // clipboard can only be read while focused on Android 10+
    }

    private fun handleIntent(i: Intent?) {
        i ?: return
        val text = when (i.action) {
            Intent.ACTION_VIEW -> i.dataString
            Intent.ACTION_SEND -> i.getStringExtra(Intent.EXTRA_TEXT)
            else -> null
        }
        if (text.isNullOrBlank()) return
        // Links and text shared by other apps / web pages are never imported silently: a server added this way could
        // carry your traffic, so the user has to confirm first.
        i.action = null
        confirmDialog(
            this, L10n.t("Import from another app?"),
            L10n.t("Another app or web page wants to add VPN servers or a subscription to AJK VPN. Only continue if you trust the source."),
            L10n.t("Import"), false, R.drawable.ic_inbox
        ) { doImport(text) }
    }

    // ------------------------------------------------------------------ theme
    private fun applyInsets() {
        b.content.setPadding(0, sbTop, 0, 0)
        b.footer.setPadding(dpi(18), dpi(12), dpi(18), dpi(14) + sbBottom)
        b.holiday.place(sbTop, b.footer.top + dpi(3))
        b.drawer.setPadding(dpi(12), dpi(22) + sbTop, dpi(12), dpi(16) + sbBottom)
        placeToast()
    }

    /** Repaints the whole screen from [p]; called for every frame of a theme fade. */
    private fun skinAll(p: Palette) {
        Ui.skin(b.root, p)
        updateSubInfo()
        window.setBackgroundDrawable(windowBg(p))
        val night = NightLook.on(p)
        footerLook(night)
        b.footer.background = if (night) null else Ui.corners(p.card, dp(26), dp(26), 0f, 0f)
        b.drawer.background = if (night) NightLook.sheet(0f, dp(28), dp(28), 0f, dp(1), 255) else Ui.corners(p.card, 0f, dp(28), dp(28), 0f)
        if (night) b.tvTitle.setTextColor(NightLook.GOLD)            // other themes: the "tx" tag has set it already
        b.toastBox.background = Ui.rrect(p.card2, dp(99))
        WindowCompat.getInsetsController(window, b.root).apply {
            isAppearanceLightStatusBars = !p.dark
            isAppearanceLightNavigationBars = !p.dark
        }
        paintPower(VpnState.status, p)
        paintStatusText(p)
        adapter.repaintVisible(b.rvServers)
    }

    private var bigPower = false

    /**
     * AnajakVPN theme: the server's name in the middle and the big round button below it. Every other theme, and screens too
     * low for it (landscape): name on the left, small button on the right.
     */
    private fun footerLook(night: Boolean) {
        val big = night && resources.configuration.screenHeightDp >= 560
        if (big == bigPower) return
        bigPower = big
        val texts = b.tvCname.parent as LinearLayout
        b.footer.orientation = if (big) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        b.footer.gravity = if (big) Gravity.CENTER_HORIZONTAL else Gravity.CENTER_VERTICAL
        val match = ViewGroup.LayoutParams.MATCH_PARENT
        val wrap = ViewGroup.LayoutParams.WRAP_CONTENT
        texts.layoutParams = if (big) LinearLayout.LayoutParams(match, wrap)
            else LinearLayout.LayoutParams(0, wrap, 1f).apply { marginEnd = dpi(12) }
        for (t in listOf(b.tvCname, b.tvCmeta)) t.gravity = if (big) Gravity.CENTER_HORIZONTAL else Gravity.START
        // room for the pulse ring around the button, as in the layout file
        val room = dpi(if (big) 156 else 86)
        val out = -dpi(if (big) 10 else 12)
        b.powerWrap.layoutParams = LinearLayout.LayoutParams(room, room).apply { setMargins(out, out, out, out) }
        val size = dpi(if (big) 112 else 62)
        for (v in listOf<View>(b.pulse, b.btnPower)) {
            val lp = v.layoutParams
            lp.width = size
            lp.height = size
            v.layoutParams = lp
        }
        val pad = dpi(if (big) 32 else 18)
        b.btnPower.setPadding(pad, pad, pad, pad)
    }

    /** Tells the backdrop where the button is: its light is drawn there. */
    private fun placeOrb() {
        val w = b.powerWrap
        b.holiday.orb(b.footer.left + w.left + w.width / 2f, b.footer.top + w.top + w.height / 2f, dp(if (bigPower) 56 else 31))
    }

    private fun statusColor(p: Palette): Int = when (VpnState.status) {
        Status.CONNECTED -> Ui.OK
        Status.CONNECTING -> Ui.WARN
        Status.ERROR -> Ui.BAD
        else -> if (NightLook.on(p)) NightLook.ORB1[0] else p.mut
    }

    private fun paintStatusText(p: Palette) {
        b.tvSub.setTextColor(statusColor(p))
        b.tvCmeta.setTextColor(if (VpnState.status == Status.ERROR) Ui.BAD else p.mut)
    }

    // ------------------------------------------------------------------ drawer
    private fun buildDrawer() {
        val list = b.dlist
        list.removeAllViews()

        fun section(t: String) {
            val tv = TextView(this)
            tv.text = L10n.t(t).uppercase()
            tv.textSize = if (L10n.isKm) 12.5f else 11f
            tv.letterSpacing = 0.08f
            tv.tag = "mut"
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            lp.setMargins(dpi(12), dpi(14), dpi(12), dpi(4))
            list.addView(tv, lp)
        }

        fun item(icon: Int, label: String, replay: Boolean = false, action: () -> Unit) {
            val row = DrawerItem(this, icon, L10n.t(label))
            row.setOnClickListener {
                toggleDrawer(false)
                action()
                if (replay) ui.postDelayed({ replayWaterfall() }, 380)      // list cascades again once the drawer is gone
            }
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            lp.topMargin = dpi(2)
            list.addView(row, lp)
        }

        section("Servers")
        item(R.drawable.ic_paste, "Import from clipboard") { importFromClipboard() }
        item(R.drawable.ic_inbox, "Import subscription URL") {
            SubscriptionSheet(this) { msg -> refreshList(); render(); toast(msg) }.show()
        }
        item(R.drawable.ic_add, "Add server manually") { EditServerSheet(this, null) { refreshList(); render() }.show() }
        section("Device")
        val hwid = HwidCard(this, Store.deviceUuid)          // tap = copy
        hwid.setOnClickListener {
            toggleDrawer(false)
            copyToClipboard("device uuid", Store.deviceUuid)
            toast("HWID copied")
        }
        list.addView(hwid, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dpi(2); marginStart = dpi(6); marginEnd = dpi(6) })
        section("App")
        val langRow = LangRow(this)                  // shows only the current language
        langRow.setOnClickListener {
            toggleDrawer(false)
            LanguageSheet(this) { code ->
                L10n.select(this, code)
                recreate()                           // rebuild the screen in the new language (the VPN keeps running)
            }.show()
        }
        list.addView(langRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dpi(2) })
        item(R.drawable.ic_palette, "Theme") { ThemeSheet(this).show() }
        item(R.drawable.ic_sliders, "Settings") { SettingsSheet(this) { toast("Saved · reconnect to apply") }.show() }
        item(R.drawable.ic_refresh, "Check for update") { checkUpdate(true) }
        item(R.drawable.ic_info, "About") { AboutSheet(this).show() }          // last item of the menu
    }

    private fun toggleDrawer(open: Boolean) {
        if (open == drawerOpen) return
        drawerOpen = open
        backCb.isEnabled = open
        val d = b.drawer
        val list = b.dlist
        val shift = dp(16)

        val bars = ValueAnimator.ofFloat(b.bars.spread, if (open) 1f else 0f)
        bars.duration = 300
        bars.addUpdateListener { b.bars.spread = it.animatedValue as Float }
        bars.start()

        d.animate().cancel()
        b.dscrim.animate().cancel()
        if (open) {
            d.visibility = View.VISIBLE
            b.dscrim.visibility = View.VISIBLE
            d.animate().translationX(0f).setDuration(400).setInterpolator(drawerCurve).start()
            b.dscrim.animate().alpha(1f).setDuration(350).start()
            // waterfall: every row drops in from the upper left, one after the other
            val rowsIn = (0 until list.childCount).map { list.getChildAt(it) }
            Anim.waterfall(rowsIn, 100L, 40L, dp(12), -shift, 430L, 1f)
        } else {
            d.animate().translationX(-drawerW * 1.04f).setDuration(400).setInterpolator(drawerCurve)
                .withEndAction { if (!drawerOpen) d.visibility = View.GONE }.start()
            b.dscrim.animate().alpha(0f).setDuration(350)
                .withEndAction { if (!drawerOpen) b.dscrim.visibility = View.GONE }.start()
            for (k in 0 until list.childCount) {
                list.getChildAt(k).animate().alpha(0f).translationX(-shift).translationY(dp(10))
                    .setStartDelay(k * 18L).setDuration(230).start()
            }
        }
    }

    // ------------------------------------------------------------------ connect
    private fun onConnectClicked() {
        when (VpnState.status) {
            Status.CONNECTING, Status.CONNECTED -> AjkVpnService.stop(this)
            else -> {
                if (Store.selected() == null) {
                    shake()
                    toast(if (Store.servers.isEmpty()) "Add a server first" else getString(R.string.no_servers_hint))
                    return
                }
                // Prominent disclosure first (once). Only after consent do we ask Android for the VPN permission.
                if (!Store.hasConsent()) {
                    DisclosureSheet(this) { Store.giveConsent(); requestVpnAndStart() }.show()
                    return
                }
                requestVpnAndStart()
            }
        }
    }

    private fun requestVpnAndStart() {
        if (!Store.hasConsent()) return
        val prep = VpnService.prepare(this)
        if (prep != null) vpnPermission.launch(prep) else startSelected()
    }

    private fun startSelected() {
        val s = Store.selected() ?: return
        AjkVpnService.start(this, s.id)
    }

    private fun onServerClicked(id: String) {
        if (Store.find(id)?.profile?.notice == true) { refreshExpired(id); return }      // text entry: cannot be selected
        if (Store.selectedId == id) return
        val prevPos = adapter.currentList.indexOfFirst { it.id == Store.selectedId }      // the card that was selected (e.g. SG)
        Store.selectedId = id
        Store.save()
        val pos = adapter.currentList.indexOfFirst { it.id == id }
        refreshList()
        if (pos >= 0) Anim.flow(b.rvServers, prevPos, pos, dp(8))      // waterfall runs card by card from the old pick to the new one (e.g. SG -> VN)
        val st = VpnState.status
        if (st == Status.CONNECTED || st == Status.CONNECTING) AjkVpnService.start(this, id)   // switch on the fly
        else render()
    }

    // ------------------------------------------------------------------ phone -> server -> Cloudflare
    private val hideRoute = Runnable {
        b.route.animate().alpha(0f).setDuration(300).withEndAction { b.route.visibility = View.GONE; placeToast() }.start()
    }

    /** The WARP connect card: shown while connecting, then a moment longer with the result. */
    private fun showRoute(st: Status, prev: Status?) {
        val v = b.route
        val open = v.visibility == View.VISIBLE
        val busy = st == Status.CONNECTING
        if (!VpnState.warp || (!busy && !open) || st == Status.IDLE || (prev == null && !busy)) {
            ui.removeCallbacks(hideRoute)
            v.animate().cancel()
            v.visibility = View.GONE
            placeToast()
            return
        }
        if (busy) {
            ui.removeCallbacks(hideRoute)
            v.animate().cancel()
            if (!open) {
                v.alpha = 0f
                v.visibility = View.VISIBLE
                placeToast()
            }
            v.animate().alpha(1f).setDuration(220).withEndAction(null).start()
        } else if (st != prev) {
            ui.removeCallbacks(hideRoute)
            ui.postDelayed(hideRoute, if (st == Status.ERROR) 4000L else 2600L)
        }
        v.show(VpnState.stage, VpnState.percent, VpnState.kbps, st == Status.ERROR, animatorsOn(), !open)
    }

    private fun placeToast() {
        val lp = b.toastBox.layoutParams as FrameLayout.LayoutParams
        lp.bottomMargin = dpi(if (b.route.visibility == View.VISIBLE) 248 else 110) + sbBottom
        b.toastBox.layoutParams = lp
    }

    // ------------------------------------------------------------------ rendering
    private fun render() {
        val st = VpnState.status
        showRoute(st, lastStatus)
        if (st != lastStatus) {
            val prev = lastStatus
            lastStatus = st
            animateState(st)
            // connect failed: angry red anime logo; idle / connecting / connected: the normal simple loop
            val moodAnim = prev != null && animatorsOn()
            if (st == Status.ERROR) mood.angry(moodAnim) else mood.normal(moodAnim)
            if (prev != null) {
                when {
                    st == Status.CONNECTED && prev == Status.CONNECTING -> if (!VpnState.warp) toast("Connected")   // the card says it
                    st == Status.IDLE && (prev == Status.CONNECTED || prev == Status.CONNECTING) -> toast("Disconnected")
                    st == Status.ERROR -> toast(VpnState.error ?: getString(R.string.st_error))
                }
            }
        }
        val loaded = Store.isLoaded
        val sel = if (loaded) Store.find(VpnState.serverId) ?: Store.selected() else null
        FlagText.set(b.tvCname, if (!loaded) L10n.t("Loading servers…") else sel?.profile?.let { if (it.notice) L10n.msg(it.name) else it.name } ?: L10n.t(getString(R.string.no_server_selected)))
        when (st) {
            Status.IDLE -> {
                b.tvSub.text = L10n.t(getString(R.string.st_idle))
                b.tvCmeta.text = if (!loaded) "" else L10n.t(if (Store.servers.isEmpty()) "Import a server to start" else "Tap a server, then connect")
            }
            Status.CONNECTING -> {
                b.tvSub.text = L10n.t(getString(R.string.st_connecting))
                b.tvCmeta.text = L10n.t(when (VpnState.stage) { 2 -> "Connecting to Cloudflare…"; 3 -> "Waiting for internet…"; else -> "Handshaking with server" })
            }
            Status.CONNECTED -> updateStats()
            Status.ERROR -> {
                b.tvSub.text = L10n.t(getString(R.string.st_error))
                b.tvCmeta.text = L10n.msg(VpnState.error ?: "")
            }
        }
        paintStatusText(Themes.current)
        if (loaded) refreshList()
    }

    // refreshes caused by latency tests are throttled: the first runs now, the rest are merged every 150 ms
    private var throttleOn = false
    private var throttleDirty = false
    private val throttleEnd = Runnable {
        throttleOn = false
        if (throttleDirty) { throttleDirty = false; refreshListSoon() }
    }
    private fun refreshListSoon() {
        if (throttleOn) { throttleDirty = true; return }
        throttleOn = true
        refreshList()
        ui.postDelayed(throttleEnd, 150)
    }

    /** [waterfall] = the list was swapped (folder change): the new cards drop in one after another. */
    private fun refreshList(waterfall: Boolean = false) {
        if (!Store.isLoaded) return                 // nothing to show yet (and no empty-state flash): the load callback calls this
        val rv = b.rvServers
        if (rv.isComputingLayout) { rv.post { refreshList(waterfall) }; return }
        refreshChips()
        val rows = ServerAdapter.rows()
        updateEmpty(rows.isEmpty())
        if (waterfall) {
            waterfallPending = true
            rv.itemAnimator = null                      // the default add / remove fades would fight the cascade
            ui.removeCallbacks(restoreAnimRun)
            ui.postDelayed(restoreAnimRun, 1500)        // safety net: the animator always comes back
        }
        // a newer submitList drops older commit callbacks, so the pending flag (not the call) carries the cascade
        adapter.submitList(rows) {
            if (waterfallPending) {
                waterfallPending = false
                rv.scrollToPosition(0)
                armWaterfall(rows.isNotEmpty())
            }
        }
    }

    /** Runs the cascade on the first frame that has the new rows, so nothing flashes before it. */
    private fun armWaterfall(animate: Boolean) {
        val rv = b.rvServers
        rv.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (rv.viewTreeObserver.isAlive) rv.viewTreeObserver.removeOnPreDrawListener(this)
                restoreAnimRun.run()
                if (animate) Anim.waterfall((0 until rv.childCount).map { rv.getChildAt(it) }, 0L, 55L, dp(26), 0f, 480L, 0.94f)
                return true
            }
        })
        rv.invalidate()
    }

    /** Same cascade on the cards that are already there (menu actions, tapping the open folder again). */
    private fun replayWaterfall(delay: Long = 0L) {
        val rv = b.rvServers
        if (rv.visibility != View.VISIBLE) return
        Anim.waterfall((0 until rv.childCount).map { rv.getChildAt(it) }, delay, 55L, dp(26), 0f, 480L, 0.94f)
    }

    private fun updateEmpty(empty: Boolean) {
        val grp = Store.group(Store.currentGroup)
        if (empty) {
            if (grp != null && Store.servers.isNotEmpty()) {
                FlagText.set(b.tvEmptyTitle, L10n.f("%s is empty", grp.name))
                b.tvEmptyHint.text = L10n.t("Pick servers to move into this group.")
                b.btnEmptyImport.text = L10n.t("Add servers")
                emptyAction = { pickServers(grp) }
            } else {
                b.tvEmptyTitle.text = L10n.t(getString(R.string.no_servers))
                b.tvEmptyHint.text = L10n.t(getString(R.string.no_servers_hint))
                b.btnEmptyImport.text = L10n.t(getString(R.string.import_clipboard))
                emptyAction = { importFromClipboard() }
            }
            if (b.emptyView.visibility != View.VISIBLE) {
                b.emptyView.alpha = 0f
                b.emptyView.visibility = View.VISIBLE
                b.emptyView.animate().alpha(1f).setDuration(280).start()
            }
        } else {
            b.emptyView.animate().cancel()
            b.emptyView.visibility = View.GONE
        }
        b.rvServers.visibility = if (empty) View.INVISIBLE else View.VISIBLE
    }

    // ------------------------------------------------------------------ groups
    private fun refreshChips() {
        val items = ArrayList<GroupChips.Item>()
        items.add(GroupChips.Item(null, L10n.t("All"), Store.servers.size))
        for (g in Store.groups) items.add(GroupChips.Item(g.id, g.name, Store.count(g.id)))
        b.groupChips.update(items, Store.currentGroup)
        updateSubInfo()
        val chips = b.groupChips
        if (Store.groups.isNotEmpty() && chips.visibility != View.VISIBLE) {
            chips.visibility = View.VISIBLE
            chips.post { chips.cascade() }
        } else if (Store.groups.isEmpty() && chips.visibility == View.VISIBLE) {
            chips.visibility = View.GONE
        }
    }

    /** Under the folder bar: the expiry date of the open subscription folder (the only place it is shown). */
    private fun updateSubInfo() {
        val tv = b.tvSubInfo
        val sub = Store.currentGroup?.let { gid -> Store.subs.firstOrNull { it.groupId == gid } }
        if (sub == null) { b.subBar.visibility = View.GONE; return }
        b.subBar.visibility = View.VISIBLE
        val p = Themes.current
        b.subBar.background = null                                  // no background behind the date / Update bar
        val n = Store.count(sub.groupId)
        val head = "SUB · " + L10n.servers(n)
        if (sub.expire > 0) {
            val expired = sub.expired || System.currentTimeMillis() / 1000L >= sub.expire
            tv.text = head + "\n" + L10n.f(if (expired) "Expired %s · %s" else "Expires %s · %s", L10n.date(Subscriptions.fmtDate(sub.expire)), L10n.msg(Subscriptions.relative(sub.expire)))
            tv.setTextColor(if (expired) Ui.BAD else p.mut)
        } else {
            tv.text = head
            tv.setTextColor(p.mut)
        }
    }

    /** Open a folder: the cards fall away, then the folder's cards cascade in. */
    private fun switchGroup(id: String?) {
        if (Store.currentGroup == id) { replayWaterfall(); return }
        Store.currentGroup = id
        Store.save()
        refreshChips()
        val rv = b.rvServers
        val kids = (0 until rv.childCount).map { rv.getChildAt(it) }
        kids.forEachIndexed { i, v ->
            v.animate().cancel()
            v.animate().alpha(0f).translationY(dp(16)).setStartDelay(minOf(i, 7) * 28L).setDuration(170)
                .setInterpolator(AccelerateInterpolator()).start()
        }
        ui.removeCallbacks(switchRun)
        ui.postDelayed(switchRun, if (kids.isEmpty()) 0L else minOf(kids.size, 7) * 28L + 170L)
    }

    private fun createGroup() {
        GroupNameSheet(this, null) { g ->
            switchGroup(g.id)
            toast(L10n.f("Group %s created", g.name))
        }.show()
    }

    private fun pickServers(g: ServerGroup) {
        if (Store.isSubGroup(g.id)) { toast("Servers cannot be added to a subscription folder"); return }
        PickServersSheet(this, g) { n ->
            toast(if (n == 1) L10n.f("1 server moved to %s", g.name) else L10n.f("%d servers moved to %s", n, g.name))
            if (Store.currentGroup == g.id) refreshList(waterfall = true) else refreshList()
        }.show()
    }

    private fun showGroupMenu(id: String, anchor: View) {
        val g = Store.group(id) ?: return
        val subscription = Store.subs.firstOrNull { it.groupId == g.id }
        val menu = ThemedMenu(this, anchor)
        if (subscription != null) menu.item(L10n.t("Update subscription"), R.drawable.ic_inbox) { updateSubscriptionNow(subscription) }
        if (subscription == null) menu.item(L10n.t("Add servers"), R.drawable.ic_add) { pickServers(g) }
        menu.item(L10n.t("Rename"), R.drawable.ic_edit) { GroupNameSheet(this, g) { refreshList() }.show() }
            .item(L10n.t("Delete group"), R.drawable.ic_trash, danger = true) { deleteGroup(g) }
            .show()
    }

    private fun deleteGroup(g: ServerGroup) {
        // a subscription folder: deleting it deletes the subscription (and its servers) too, so ask first
        val sub = Store.subs.firstOrNull { it.groupId == g.id }
        if (sub != null) {
            val cnt = Store.servers.count { it.subId == sub.id }
            confirmDialog(
                this,
                title = L10n.t("Delete subscription?"),
                message = L10n.f("Folder “%s” is a subscription. Deleting it removes the subscription and its %s. This can’t be undone.", g.name, L10n.servers(cnt))
            ) {
                val wasOpen = Store.currentGroup == g.id
                Subscriptions.remove(sub)                 // servers + folder + subscription
                refreshList(waterfall = wasOpen)
                render()
                toast("Subscription deleted")
            }
            return
        }
        val index = Store.groups.indexOf(g)
        val members = Store.servers.filter { it.groupId == g.id }.map { it.id }
        val wasOpen = Store.currentGroup == g.id
        if (wasOpen) {
            Store.removeGroup(g.id)                     // also sends the list back to "All"
            refreshList(waterfall = true)
        } else {
            Store.removeGroup(g.id)
            refreshList()
        }
        toast(L10n.f("Deleted group %s", g.name), "Undo") {
            Store.restoreGroup(g, index, members)
            if (wasOpen) { Store.currentGroup = g.id; Store.save() }
            refreshList(waterfall = wasOpen)
        }
    }

    private fun moveServer(entry: ServerEntry) {
        if (entry.subId != null) { toast("Subscription servers cannot be moved"); return }
        val prev = entry.groupId
        MoveGroupSheet(this, entry) { to ->
            refreshList()
            val name = Store.group(to)?.name
            toast(if (name != null) L10n.f("Moved to %s", name) else "Removed from group", "Undo") {
                Store.moveToGroup(listOf(entry.id), prev)
                refreshList()
            }
        }.show()
    }

    private fun updateStats() {
        val now = System.currentTimeMillis()
        if (lastSample == 0L) {
            lastDown = VpnState.downBytes
            lastUp = VpnState.upBytes
            lastSample = now
        } else if (now - lastSample >= 500) {
            val dt = now - lastSample
            downTxt = "↓ " + speed((VpnState.downBytes - lastDown).coerceAtLeast(0) * 1000 / dt)
            upTxt = "↑ " + speed((VpnState.upBytes - lastUp).coerceAtLeast(0) * 1000 / dt)
            lastDown = VpnState.downBytes
            lastUp = VpnState.upBytes
            lastSample = now
        }
        val sec = ((now - VpnState.connectedAt) / 1000).coerceAtLeast(0)
        b.tvSub.text = L10n.f("Connected · %02d:%02d:%02d", sec / 3600, (sec / 60) % 60, sec % 60)
        // ping the connected server right away, again when the server changes, then every 30 s
        val cur = Store.find(VpnState.serverId)
        if (cur != null && (cur.id != lastConnPingId || now - lastConnPing > 30_000)) {
            lastConnPing = now
            lastConnPingId = cur.id
            Store.ping(cur) { runOnUiThread { refreshListSoon() } }
        }
        val ms = cur?.pingMs ?: ServerEntry.PING_NONE
        val pingTxt = when {
            ms >= 0 -> "$ms ms"
            ms == ServerEntry.PING_FAILED -> L10n.t("Timeout")
            else -> "… ms"
        }
        b.tvCmeta.text = "$pingTxt  ·  $downTxt  ·  $upTxt"
    }

    /** Live speed in bits per second, like a speed test: 800 bps, 950 Kbps, 1.2 Mbps, 1.05 Gbps. */
    private fun speed(bytesPerSec: Long): String {
        val b = bytesPerSec * 8
        return when {
            b < 1000 -> "$b bps"
            b < 1_000_000 -> String.format(java.util.Locale.US, "%.0f Kbps", b / 1000.0)
            b < 1_000_000_000 -> String.format(java.util.Locale.US, "%.1f Mbps", b / 1_000_000.0)
            else -> String.format(java.util.Locale.US, "%.2f Gbps", b / 1_000_000_000.0)
        }
    }

    private fun paintPower(st: Status, p: Palette) {
        val connected = st == Status.CONNECTED
        if (NightLook.on(p)) {                                       // glossy: red = off, amber = connecting, green = on
            val i = if (connected) 2 else if (st == Status.CONNECTING) 1 else 0
            b.btnPower.background = Orb(NightLook.ORB1[i], NightLook.ORB2[i])
            androidx.core.widget.ImageViewCompat.setImageTintList(b.btnPower, android.content.res.ColorStateList.valueOf(android.graphics.Color.WHITE))
            b.btnPower.alpha = 1f
            Ui.glow(b.btnPower, Ui.alpha(NightLook.ORB1[i], .4f))
            b.pulse.background = Ui.oval(NightLook.ORB1[i])
            return
        }
        b.btnPower.background = if (connected) Ui.gradOval(Ui.OK2, Ui.OK) else Ui.gradOval(p.a, p.b)
        androidx.core.widget.ImageViewCompat.setImageTintList(b.btnPower, android.content.res.ColorStateList.valueOf(if (connected) android.graphics.Color.WHITE else Themes.onAccent(p)))
        b.btnPower.alpha = if (st == Status.CONNECTING) 0.6f else 1f
        Ui.glow(b.btnPower, if (connected) Ui.alpha(Ui.OK, .33f) else Ui.alpha(p.a, .4f))
        b.pulse.background = Ui.oval(if (connected) Ui.OK else p.a)
    }

    private fun animateState(st: Status) {
        paintPower(st, Themes.current)
        b.holiday.invalidate()               // its light follows the state, also when "Moving effects" is off
        when (st) {
            Status.CONNECTING -> {
                lastSample = 0L
                lastConnPingId = null       // ping the server again once the new connection is up
                startPulse(550, 0.18f)
            }
            Status.CONNECTED -> {
                lastSample = 0L
                downTxt = "↓ 0 bps"
                upTxt = "↑ 0 bps"
                startPulse(1000, 0.14f)
            }
            else -> stopPulse()
        }
        // quick pop so the state change reads even when the colour barely differs
        b.btnPower.animate().cancel()
        b.btnPower.scaleX = 0.9f
        b.btnPower.scaleY = 0.9f
        b.btnPower.animate().scaleX(1f).scaleY(1f).setDuration(300)
            .setInterpolator(OvershootInterpolator(3f)).start()
    }

    /** Ring behind the power button: web box-shadow 6px -> 12px, alternating. */
    private fun startPulse(ms: Long, startAlpha: Float) {
        pulse?.cancel()
        val a = ObjectAnimator.ofPropertyValuesHolder(
            b.pulse,
            PropertyValuesHolder.ofFloat(View.SCALE_X, 1.19f, 1.39f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 1.19f, 1.39f),
            PropertyValuesHolder.ofFloat(View.ALPHA, startAlpha, startAlpha / 2)
        )
        a.duration = ms
        a.repeatCount = ValueAnimator.INFINITE
        a.repeatMode = ValueAnimator.REVERSE
        a.interpolator = AccelerateDecelerateInterpolator()
        a.start()
        pulse = a
    }

    private fun stopPulse() {
        pulse?.cancel()
        pulse = null
        b.pulse.animate().alpha(0f).setDuration(200).start()
    }

    private fun shake() {
        ObjectAnimator.ofFloat(b.btnPower, View.TRANSLATION_X, 0f, -18f, 18f, -12f, 12f, -6f, 0f).setDuration(380).start()
    }

    // ------------------------------------------------------------------ toast
    private fun toast(msg: String, action: String? = null, onAction: (() -> Unit)? = null) {
        plainToastStyle()
        FlagText.set(b.toastText, L10n.msg(msg))
        if (action != null) {
            b.toastAction.text = L10n.t(action)
            b.toastAction.visibility = View.VISIBLE
            b.toastAction.setOnClickListener {
                hideToast()
                onAction?.invoke()
            }
        } else {
            b.toastAction.visibility = View.GONE
        }
        val box = b.toastBox
        box.animate().cancel()
        if (box.visibility != View.VISIBLE) {
            box.translationY = dp(20)
            box.alpha = 0f
            box.visibility = View.VISIBLE
        }
        box.animate().alpha(1f).translationY(0f).setDuration(250).setInterpolator(DecelerateInterpolator()).start()
        ui.removeCallbacks(hideToastRun)
        ui.postDelayed(hideToastRun, if (action != null) 5000L else 2400L)
    }

    /** Back to the normal pill (a success toast changes background, badge and scale). */
    private fun plainToastStyle() {
        b.toastText.setCompoundDrawablesRelative(null, null, null, null)
        b.toastBox.background = Ui.rrect(Themes.current.card2, dp(99))
        b.toastBox.scaleX = 1f; b.toastBox.scaleY = 1f
    }

    /**
     * "Update successful" style: a green check badge in front of the text, a soft green glass pill with a thin green edge,
     * and a small pop-in. Stays 3 s.
     */
    private fun toastSuccess(msg: String) {
        toast(msg)
        val p = Themes.current
        val bg = android.graphics.drawable.GradientDrawable(
            android.graphics.drawable.GradientDrawable.Orientation.LEFT_RIGHT,
            intArrayOf(androidx.core.graphics.ColorUtils.blendARGB(p.card2, Ui.OK, if (p.dark) 0.20f else 0.12f), p.card2))
        bg.cornerRadius = dp(99)
        bg.setStroke(dp(1).toInt().coerceAtLeast(1), Ui.alpha(Ui.OK, 0.55f))
        b.toastBox.background = bg
        val size = dp(22).toInt()
        val badge = CheckBadge(Ui.OK2, Ui.OK).apply { setBounds(0, 0, size, size) }
        b.toastText.setCompoundDrawablesRelative(badge, null, null, null)
        b.toastText.compoundDrawablePadding = dp(10).toInt()
        val box = b.toastBox
        box.scaleX = 0.9f; box.scaleY = 0.9f
        box.animate().scaleX(1f).scaleY(1f).alpha(1f).translationY(0f).setDuration(380).setInterpolator(OvershootInterpolator(2.2f)).start()
        ui.removeCallbacks(hideToastRun)
        ui.postDelayed(hideToastRun, 3000L)
    }

    /** Round green gradient badge with a white check mark (drawn, no image file). */
    private class CheckBadge(private val c1: Int, private val c2: Int) : android.graphics.drawable.Drawable() {
        private val fill = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        private val tick = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.STROKE; color = android.graphics.Color.WHITE
            strokeCap = android.graphics.Paint.Cap.ROUND; strokeJoin = android.graphics.Paint.Join.ROUND
        }
        override fun draw(c: android.graphics.Canvas) {
            val r = bounds; val w = r.width().toFloat(); val h = r.height().toFloat()
            fill.shader = android.graphics.LinearGradient(r.left.toFloat(), r.top.toFloat(), r.right.toFloat(), r.bottom.toFloat(), c1, c2, android.graphics.Shader.TileMode.CLAMP)
            c.drawCircle(r.exactCenterX(), r.exactCenterY(), w / 2f, fill)
            tick.strokeWidth = w * 0.11f
            val path = android.graphics.Path().apply {
                moveTo(r.left + w * 0.28f, r.top + h * 0.52f)
                lineTo(r.left + w * 0.44f, r.top + h * 0.67f)
                lineTo(r.left + w * 0.73f, r.top + h * 0.36f)
            }
            c.drawPath(path, tick)
        }
        override fun setAlpha(a: Int) { fill.alpha = a; tick.alpha = a }
        override fun setColorFilter(cf: android.graphics.ColorFilter?) { fill.colorFilter = cf; tick.colorFilter = cf }
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
    }

    /** "Update successful · METFONE · 6 servers" (one subscription) or "Update successful · 2 subscriptions". */
    private fun updatedText(ok: List<Pair<String, Int>>): String =     // English: toast() translates each " · " part
        if (ok.size == 1) "Update successful · " + ok[0].first + " · " + String.format(java.util.Locale.US, "%d servers", ok[0].second)
        else "Update successful · " + String.format(java.util.Locale.US, "%d subscriptions", ok.size)

    private fun hideToast() {
        val box = b.toastBox
        box.animate().cancel()
        box.animate().alpha(0f).translationY(dp(20)).setDuration(250)
            .withEndAction { if (box.alpha == 0f) box.visibility = View.GONE }.start()
    }

    // ------------------------------------------------------------------ import
    private fun importFromClipboard() {
        val text = clipboardText()
        if (text.isNullOrBlank()) {
            toast("Clipboard is empty — copy an ajk:// link or a subscription URL first")
            return
        }
        doImport(text)
    }

    /**
     * A copied / shared http(s):// URL is a subscription: download it, then add it automatically
     * (no sheet, no confirm; self-signed certificates are trusted and pinned on first use).
     */
    private fun importSubscriptionUrl(url: String) {
        hideBanner()
        dismissedClip = url
        toast("Downloading subscription…")
        Store.io.execute {
            var pv = Subscriptions.preview(url, "")
            // self-signed https panel: trust it automatically (certificate is pinned on first use), no sheet, no confirm
            if (pv.sslTrust) pv = Subscriptions.preview(url, "", insecure = true)
            val r = if (pv.error != null) SubResult(0, 0, 0, 0, 0, pv.error) else Subscriptions.commit(pv)
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                refreshList(); render()
                if (r.error != null) toast(ErrText.clean(r.error) ?: "")
                else {
                    b.rvServers.scrollToPosition(0)                       // the new subscription is on top
                    b.groupChips.post { b.groupChips.smoothScrollTo(0, 0) }
                    if (r.expired) toast(r.summary()) else toastSuccess(r.summary())   // "6 servers imported · expires …"
                    for (e in Store.servers) if (e.subId != null && e.pingMs == ServerEntry.PING_NONE) Store.ping(e) { runOnUiThread { refreshListSoon() } }
                }
            }
        }
    }

    /** Long-press menu of a subscription folder: download it again right now. */
    private fun updateSubscriptionNow(sub: Subscription) {
        if (!b.btnSubUpdate.isEnabled || Subscriptions.updating.contains(sub.id)) return      // already downloading
        Subscriptions.updating.add(sub.id)
        refreshList()                                            // the container header starts spinning
        toast("Updating subscription…")
        b.btnSubUpdate.isEnabled = false
        b.btnSubUpdate.alpha = 0.55f
        b.tvSubUpdate.text = L10n.t("Updating…")
        b.ivSubUpdate.animate().cancel()
        b.ivSubUpdate.animate().rotationBy(360f * 20).setDuration(20000L).setInterpolator(android.view.animation.LinearInterpolator()).start()
        Store.io.execute {
            val r = try { Subscriptions.update(sub) } finally { Subscriptions.updating.remove(sub.id) }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                b.ivSubUpdate.animate().cancel()
                b.ivSubUpdate.rotation = 0f
                b.btnSubUpdate.isEnabled = true
                b.btnSubUpdate.alpha = 1f
                b.tvSubUpdate.text = L10n.t("Update")
                refreshList(); render()
                val err = ErrText.clean(r.error)
                when {
                    err != null -> toast(err)
                    r.expired -> toast(r.summary())                     // "Subscription expired · date": not a success
                    else -> toastSuccess("Update successful · " + r.summary())
                }
                if (r.error == null) for (e in Store.servers) if (e.subId == sub.id && e.pingMs == ServerEntry.PING_NONE) Store.ping(e) { runOnUiThread { refreshListSoon() } }
            }
        }
    }

    // ------------------------------------------------------------------ subscription expiry
    private val expiryRun = Runnable { checkSubscriptions() }

    /**
     * A subscription whose end date has passed is updated by itself. If it is still expired, ALL its servers are changed into the
     * text "Subscription expired · date" (and back to real servers by the next check after it was renewed on the panel).
     */
    private fun scheduleSubCheck(delayMs: Long) {
        ui.removeCallbacks(expiryRun)
        ui.postDelayed(expiryRun, delayMs)
    }

    private fun checkSubscriptions() {
        ui.removeCallbacks(expiryRun)
        if (!Store.isLoaded || Store.subs.isEmpty()) return
        Store.io.execute {
            val res = Subscriptions.autoUpdate()
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                if (res.updated > 0) {
                    refreshList(); render()
                    for (e in Store.servers) if (e.subId != null && e.pingMs == ServerEntry.PING_NONE) Store.ping(e) { runOnUiThread { refreshListSoon() } }
                }
                if (res.stateChanged > 0) {                            // expiry / renewal: said in words
                    val s = Store.subs.firstOrNull { it.expired }
                    toast(if (s != null) s.name + ": " + Subscriptions.expiredText(s.expire) else "Subscription updated")
                } else if (res.ok.isNotEmpty()) {                       // the hourly check downloaded fine: "Update successful"
                    toastSuccess(updatedText(res.ok))
                }
                if (Store.subs.isNotEmpty()) {                         // look again soon: due() decides what really needs a download (hourly)
                    val next = Subscriptions.nextExpiry()
                    val secs = if (next > 0) (next - System.currentTimeMillis() / 1000L).coerceIn(1L, 600L) else 600L
                    ui.postDelayed(expiryRun, secs * 1000L + 1500L)
                }
            }
        }
    }

    /** Tap on the "Subscription expired" text entry: look for a renewal right now. */
    private fun refreshExpired(id: String) {
        val sub = Store.find(id)?.subId?.let { sid -> Store.subs.firstOrNull { it.id == sid } } ?: return
        toast(Subscriptions.expiredText(sub.expire) + " · checking…")
        Store.io.execute {
            val r = Subscriptions.update(sub)
            runOnUiThread { refreshList(); render(); toast(ErrText.clean(r.error) ?: r.summary()) }
        }
    }

    /**
     * Subscription deep link made by a panel's AJKVPN "Import" button or QR code: ajk://sub?url=<https subscription URL>&name=<title>
     * (the URL is percent-encoded). Returns the subscription URL, or null when [text] is not such a link.
     */
    private fun subDeepLink(text: String): String? {
        val t = text.trim()
        if (!Regex("^ajk://(sub|install-sub)\\?", RegexOption.IGNORE_CASE).containsMatchIn(t)) return null
        for (kv in t.substringAfter('?').substringBefore('#').split('&')) {
            if (!kv.startsWith("url=", true)) continue
            val u = try { java.net.URLDecoder.decode(kv.substring(4), "UTF-8").trim() } catch (e: Exception) { return null }
            return if (Subscriptions.validUrl(u)) u else null
        }
        return null
    }

    private fun doImport(text: String) {
        subDeepLink(text)?.let { importSubscriptionUrl(it); return }
        if (Store.extractLinks(text).isEmpty()) {
            Subscriptions.urlIn(text)?.let { importSubscriptionUrl(it); return }
        }
        val r = Store.importText(text)
        hideBanner()
        dismissedClip = text
        refreshList()
        render()
        when {
            r.added > 0 -> {
                toast(if (r.added == 1) "Server imported" else "${r.added} servers imported")
                b.rvServers.scrollToPosition(0)                          // new servers are on top: show them
                for (id in r.newIds) Store.find(id)?.let { e -> Store.ping(e) { runOnUiThread { refreshListSoon() } } }
            }
            r.duplicates > 0 -> toast("Already in your list")
            Store.wrongDevice > 0 -> toast("This link is locked to another device UUID (yours is in Settings)")
            else -> toast("No valid ajk, vless or vmess link found")
        }
    }

    private fun checkClipboard() {
        if (!Store.isLoaded) return      // the list is not ready yet: checked again right after it loads
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val desc = cm.primaryClipDescription ?: return hideBanner()
            if (!desc.hasMimeType("text/*")) return hideBanner()
            if (Build.VERSION.SDK_INT >= 26) {
                if (desc.timestamp == lastClipTs) return
                lastClipTs = desc.timestamp
            }
            val text = clipboardText() ?: return hideBanner()
            if (text == dismissedClip) return
            val subUrl = if (Store.extractLinks(text).isEmpty()) Subscriptions.urlIn(text) else null
            val newSub = subUrl != null && Store.subs.none { Subscriptions.sameUrl(it.url, subUrl) }
            if (Store.hasNewLinks(text) || newSub) {
                pendingClip = text
                val n = Store.extractLinks(text).size
                b.tvClip.text = if (newSub) L10n.t("Subscription URL found in clipboard")
                    else if (n == 1) L10n.t(getString(R.string.clip_found)) else L10n.f("%d server links in clipboard", n)
                if (b.clipBanner.visibility != View.VISIBLE) {
                    b.clipBanner.alpha = 0f
                    b.clipBanner.translationY = -dp(6)
                    b.clipBanner.visibility = View.VISIBLE
                    b.clipBanner.animate().alpha(1f).translationY(0f).setDuration(200).start()
                }
            } else hideBanner()
        } catch (e: Exception) {
            // some OEM ROMs deny clipboard access in the background; ignore
        }
    }

    private fun hideBanner() {
        pendingClip = null
        if (b.clipBanner.visibility == View.VISIBLE) {
            b.clipBanner.animate().alpha(0f).setDuration(200)
                .withEndAction { b.clipBanner.visibility = View.GONE }.start()
        }
    }

    // ------------------------------------------------------------------ list actions
    private fun showMenu(id: String, anchor: View) {
        val entry = Store.find(id) ?: return
        val locked = entry.profile.lock                    // locked: only test + move + delete
        val m = ThemedMenu(this, anchor)
        if (!locked) m.item(L10n.t(getString(R.string.edit)), R.drawable.ic_edit) {
            EditServerSheet(this, entry) { refreshList(); render() }.show()
        }
        m.item(L10n.t(getString(R.string.test)), R.drawable.ic_bolt) { pingOne(entry) }
        if (!locked) m.item(L10n.t(getString(R.string.copy_link)), R.drawable.ic_link) {
            copyToClipboard("ajk link", entry.profile.toLink(true)); toast("Copied to clipboard")
        }
        if (!locked) m.item(L10n.t(getString(R.string.duplicate)), R.drawable.ic_copy) {
            val p = entry.profile.copy()
            p.name = p.name + " copy"
            Store.add(p, groupId = if (Store.isSubGroup(entry.groupId)) null else entry.groupId, at = Store.servers.indexOf(entry) + 1)   // right under the original; never into a subscription folder
            refreshList()
        }
        if (entry.subId == null) m.item(L10n.t("Move to group"), R.drawable.ic_folder) { moveServer(entry) }   // subscription servers stay in their folder
        if (!Store.noDelete(entry)) m.item(L10n.t(getString(R.string.delete)), R.drawable.ic_trash, danger = true) { deleteServer(id) }
        m.show()
    }

    private fun deleteServer(id: String): Boolean {
        val entry = Store.find(id) ?: return false
        if (Store.noDelete(entry)) return false          // encrypted subscription: servers stay (delete the whole subscription instead)
        val st = VpnState.status
        if (VpnState.serverId == id && (st == Status.CONNECTED || st == Status.CONNECTING)) {
            toast("Disconnect before deleting this server")
            return false
        }
        val index = Store.servers.indexOf(entry)
        val wasSelected = Store.selectedId == id
        Store.remove(id)
        refreshList()
        render()
        toast(L10n.f("Deleted %s", entry.profile.name), "Undo") {
            Store.servers.add(index.coerceIn(0, Store.servers.size), entry)
            if (wasSelected) Store.selectedId = entry.id
            Store.save()
            refreshList()
            render()
        }
        return true
    }

    private fun attachSwipe() {
        val cb = object : ItemTouchHelper.SimpleCallback(0, ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT) {
            override fun onMove(rv: RecyclerView, vh: RecyclerView.ViewHolder, t: RecyclerView.ViewHolder) = false

            override fun getSwipeDirs(rv: RecyclerView, vh: RecyclerView.ViewHolder): Int {
                val row = adapter.currentList.getOrNull(vh.bindingAdapterPosition)
                return if (row?.noDelete == true || row?.header == true) 0 else super.getSwipeDirs(rv, vh)
            }

            override fun onSwiped(vh: RecyclerView.ViewHolder, direction: Int) {
                val pos = vh.bindingAdapterPosition
                if (pos == RecyclerView.NO_POSITION) return
                val id = adapter.currentList.getOrNull(pos)?.id ?: return
                // never change the list from inside the swipe callback: let ItemTouchHelper finish with the row first
                b.rvServers.post { if (!deleteServer(id)) adapter.notifyDataSetChanged() }
            }
        }
        ItemTouchHelper(cb).attachToRecyclerView(b.rvServers)
    }

    // ping check chosen by the user: loading signs, then the results appear one by one (see PingQueue)
    private var pingTicking = false
    private var pingBtnSpins = false
    private val pingTick = object : Runnable {
        override fun run() {
            if (PingQueue.step()) { refreshList(); paintPingButton() }
            if (PingQueue.idle()) pingTicking = false else ui.postDelayed(this, 130)   // 130 ms between two servers
        }
    }

    private fun startPingTicks() {
        paintPingButton()
        if (!pingTicking) { pingTicking = true; ui.postDelayed(pingTick, 450) }        // the loading sign is seen first
    }

    private fun paintPingButton() {
        val spin = PingQueue.runningAll()
        if (spin == pingBtnSpins) return
        pingBtnSpins = spin
        val btn = b.btnTestAll as FrameLayout
        btn.foreground = if (spin) Spinner(dpi(22), Themes.current.a).also {
            btn.foregroundGravity = Gravity.FILL
        } else null
        btn.getChildAt(0).visibility = if (spin) View.INVISIBLE else View.VISIBLE
    }

    private fun pingOne(e: ServerEntry) {
        if (e.profile.notice) return
        PingQueue.startOne(e.id)
        Store.ping(e) { runOnUiThread { refreshListSoon() } }
        refreshListSoon()                                   // also when a test of it was already running
        startPingTicks()
    }

    private fun pingAll(announce: Boolean = true) {
        if (PingQueue.runningAll()) return                  // still showing the last check
        if (Store.servers.isEmpty()) { if (announce) toast(getString(R.string.no_servers)); return }
        if (announce) toast("Testing latency…")
        // the connected server first, then the folder that is open, then the rest
        val conn = if (VpnState.status == Status.CONNECTED) Store.find(VpnState.serverId) else null
        val first = Store.visible()
        val order = listOfNotNull(conn) + (first + Store.servers.filter { e -> first.none { it === e } }).filter { it !== conn }
        // results are shown top to bottom, as the list is on screen
        PingQueue.startAll(ServerAdapter.rows().filter { !it.header && !it.notice }.map { it.id })
        for (e in order) Store.ping(e) { runOnUiThread { refreshListSoon() } }
        refreshList()
        startPingTicks()
    }
}
