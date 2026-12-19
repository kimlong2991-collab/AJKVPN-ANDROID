package com.ajkvpn.kh

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import com.ajkvpn.kh.ui.Palette
import com.ajkvpn.kh.ui.Skinnable
import com.ajkvpn.kh.ui.Themes
import com.ajkvpn.kh.ui.Ui
import com.ajkvpn.kh.ui.dp
import com.ajkvpn.kh.ui.dpi

/** "App update" bottom sheet, for Google Play and for the website APK: the ring around the app icon is the progress. */
class UpdateSheet(private val activity: AppCompatActivity) {
    private val up = updater
    private var sheet: ThemedSheet? = null
    private var waitingPermission = false
    private var openInstaller = false       // open the APK installer by itself once, when a download started here ends

    private lateinit var ring: ProgressRing
    private lateinit var title: TextView
    private lateinit var sub: TextView
    private lateinit var message: TextView
    private lateinit var later: TextView
    private lateinit var action: TextView

    val showing get() = sheet != null

    fun show() {
        val info = up.info ?: return
        if (showing) return
        val ctx: Context = activity

        fun text(t: String, size: Float, tag: String, bold: Boolean = false) = TextView(ctx).apply {
            this.text = t
            textSize = size
            this.tag = tag
            gravity = Gravity.CENTER
            if (bold) typeface = Typeface.DEFAULT_BOLD
        }
        fun full() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)

        val root = LinearLayout(ctx)
        root.orientation = LinearLayout.VERTICAL
        root.gravity = Gravity.CENTER_HORIZONTAL
        root.setPadding(ctx.dpi(20), ctx.dpi(26), ctx.dpi(20), ctx.dpi(20))

        // app icon inside the progress ring
        val icon = ImageView(ctx)
        com.ajkvpn.kh.ui.AppLogo.showStill(icon)
        icon.scaleType = ImageView.ScaleType.CENTER_CROP
        icon.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) { outline.setOval(0, 0, view.width, view.height) }
        }
        icon.clipToOutline = true
        ring = ProgressRing(ctx)
        val head = FrameLayout(ctx)
        head.addView(ring, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        head.addView(icon, FrameLayout.LayoutParams(ctx.dpi(76), ctx.dpi(76), Gravity.CENTER))
        root.addView(head, LinearLayout.LayoutParams(ctx.dpi(100), ctx.dpi(100)))

        title = text("", 20f, "tx", true)
        root.addView(title, full().apply { topMargin = ctx.dpi(14) })
        sub = text("", 13f, "mut")
        root.addView(sub, full().apply { topMargin = ctx.dpi(4) })

        val notes = if (info.description.isNotEmpty()) notesCard(ctx, info.description) else storeLink(ctx)
        root.addView(notes, full().apply { topMargin = ctx.dpi(18) })
        if (info.description.isEmpty() && !up.background) notes.visibility = View.GONE

        message = text("", 13f, "mut")
        message.setLineSpacing(ctx.dp(2), 1f)
        root.addView(message, full().apply { topMargin = ctx.dpi(14) })

        fun button(tag: String) = com.ajkvpn.kh.ui.FitTextView(ctx).apply {
            this.tag = tag
            gravity = Gravity.CENTER
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            minHeight = ctx.dpi(48)
            setPadding(ctx.dpi(8), ctx.dpi(12), ctx.dpi(8), ctx.dpi(12))
            isClickable = true
            isFocusable = true
        }
        later = button("ghost")
        action = button("btn")
        val row = LinearLayout(ctx)
        row.addView(later, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply { marginEnd = ctx.dpi(10) })
        row.addView(action, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.7f))
        root.addView(row, full().apply { topMargin = ctx.dpi(18) })

        if (up.background) root.addView(playLine(ctx), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = ctx.dpi(14) })

        later.setOnClickListener {
            if (up.state == UpdateState.DOWNLOADING && !up.background) up.cancel() else sheet?.dismiss()
        }
        action.setOnClickListener {
            if (up.state == UpdateState.READY) install()
            else { openInstaller = !up.background; up.download(activity) }
        }

        val scroll = ScrollView(ctx)
        scroll.addView(root)
        val s = ThemedSheet(activity, scroll)
        s.closable = !info.force
        val mine: () -> Unit = { render() }
        s.onDismiss = {
            sheet = null
            // after a rotation the new screen's sheet may already be listening
            if (up.listener === mine) up.listener = null
            // closed by the user (not by a screen rotation)
            if (!activity.isChangingConfigurations && !activity.isDestroyed) {
                if (!activity.isFinishing) up.later(activity)
                up.cancel()
            }
        }
        sheet = s
        up.listener = mine
        render()                // before show: the sheet opens at its final height
        s.show()
    }

    /** "What's new": one row with a dot for every line of the description. */
    private fun notesCard(ctx: Context, description: String): View {
        val card = LinearLayout(ctx)
        card.tag = "row"
        card.orientation = LinearLayout.VERTICAL
        card.setPadding(ctx.dpi(16), ctx.dpi(14), ctx.dpi(16), ctx.dpi(14))
        card.addView(TextView(ctx).apply {
            text = L10n.t("What's new")
            textSize = 12.5f
            tag = "mut"
            typeface = Typeface.DEFAULT_BOLD
        })
        for (line in description.lines().map { it.trim().trimStart('•', '-', '*', ' ') }.filter { it.isNotEmpty() }) {
            val r = LinearLayout(ctx)
            r.addView(TextView(ctx).apply { text = "•"; textSize = 14f; tag = "ic_a"; typeface = Typeface.DEFAULT_BOLD },
                LinearLayout.LayoutParams(ctx.dpi(16), ViewGroup.LayoutParams.WRAP_CONTENT))
            r.addView(TextView(ctx).apply { text = line; textSize = 14f; tag = "tx"; setLineSpacing(ctx.dp(2), 1f) },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            card.addView(r, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = ctx.dpi(6) })
        }
        return card
    }

    /** Google Play does not hand the release notes to the app, so this opens them on the store page. */
    private fun storeLink(ctx: Context): View = TextView(ctx).apply {
        tag = "ghost"
        text = L10n.t("See what's new on Google Play")
        textSize = 14f
        gravity = Gravity.CENTER
        minHeight = ctx.dpi(48)
        setPadding(ctx.dpi(14), ctx.dpi(12), ctx.dpi(14), ctx.dpi(12))
        isClickable = true
        isFocusable = true
        setOnClickListener {
            if (!BuildConfig.SELF_UPDATE && !PlayUpdate.openStore(activity))
                Toast.makeText(activity, L10n.t("Could not open Google Play"), Toast.LENGTH_SHORT).show()
        }
    }

    private fun playLine(ctx: Context): View {
        val line = LinearLayout(ctx)
        line.gravity = Gravity.CENTER_VERTICAL
        line.addView(ImageView(ctx).apply { setImageResource(R.drawable.ic_lock); tag = "ic_mut" },
            LinearLayout.LayoutParams(ctx.dpi(13), ctx.dpi(13)).apply { marginEnd = ctx.dpi(6) })
        line.addView(TextView(ctx).apply { text = L10n.t("Safe update from Google Play"); textSize = 12f; tag = "mut" })
        return line
    }

    private fun render() {
        val info = up.info ?: return
        val state = up.state
        val loading = state == UpdateState.DOWNLOADING
        val ready = state == UpdateState.READY
        val waiting = state == UpdateState.WAITING
        val known = up.total > 0 && up.done > 0
        val percent = UpdateInfo.percent(up.done, up.total)

        ring.mode = when {
            ready -> ProgressRing.Mode.DONE
            waiting || (loading && !known) -> ProgressRing.Mode.SPIN
            loading -> ProgressRing.Mode.PROGRESS
            else -> ProgressRing.Mode.EMPTY
        }
        ring.value = percent / 100f

        title.text = when {
            ready -> L10n.t("Ready to install")
            loading -> if (known) "$percent%" else L10n.t("Downloading…")
            else -> L10n.t(info.title)
        }
        sub.text = if (loading && up.done > 0) {
            UpdateInfo.mb(up.done) + (if (up.total > 0) " / " + UpdateInfo.mb(up.total) else "")
        } else buildString {
            append("v").append(installedVersion(activity))
            if (info.version.isNotEmpty()) append("  →  v").append(info.version.removePrefix("v"))
            if (info.size > 0) append("  ·  ").append(UpdateInfo.mb(info.size))
        }

        message.text = when (state) {
            UpdateState.FAILED -> L10n.msg(up.error)
            UpdateState.READY -> when {
                !up.background -> if (up.canInstall(activity)) L10n.t("Download finished. Tap Install.")
                                  else L10n.t("Download finished. Tap Install, then allow AJK VPN to install apps.")
                VpnState.status == Status.CONNECTED || VpnState.status == Status.CONNECTING ->
                    L10n.t("The VPN disconnects during the install. Connect again afterwards.")
                else -> L10n.t("The app closes for a moment and opens again.")
            }
            UpdateState.DOWNLOADING -> L10n.t(when {
                !up.background -> "Keep the app open while it downloads."
                info.force -> "This update is required to continue."
                else -> "You can keep using the app while it downloads."
            })
            else -> if (info.force) L10n.t("This update is required to continue.") else ""
        }
        message.visibility = if (message.text.isEmpty()) View.GONE else View.VISIBLE

        later.text = L10n.t(if (!loading) "Later" else if (up.background) "Hide" else "Cancel")
        // a required update has no way out, except cancelling a running APK download
        later.visibility = if (info.force && !(loading && !up.background)) View.GONE else View.VISIBLE
        action.text = L10n.t(when (state) {
            UpdateState.READY -> if (up.background) "Restart and install" else "Install"
            UpdateState.FAILED -> "Try again"
            UpdateState.WAITING -> "Please wait…"
            else -> "Update now"
        })
        action.isEnabled = !waiting
        action.alpha = if (waiting) 0.6f else 1f
        action.visibility = if (loading) View.GONE else View.VISIBLE

        if (ready && openInstaller && activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            openInstaller = false
            if (up.canInstall(activity)) install()
        }
    }

    private fun install() {
        if (!up.canInstall(activity)) {
            waitingPermission = up.openInstallSetting(activity)
            if (waitingPermission) Toast.makeText(activity, L10n.t("Turn on \"Allow from this source\", then come back"), Toast.LENGTH_LONG).show()
            else Toast.makeText(activity, L10n.t("Allow app installs for AJK VPN in Settings"), Toast.LENGTH_LONG).show()
            return
        }
        if (!up.install(activity)) Toast.makeText(activity, L10n.t("Could not open the installer"), Toast.LENGTH_SHORT).show()
    }

    /** Back from the "install unknown apps" setting: go on with the install. */
    fun onResume() {
        if (!showing) return
        val goOn = waitingPermission && up.canInstall(activity) && up.state == UpdateState.READY
        waitingPermission = false
        render()
        if (goOn) install()
    }

    fun dismiss() = sheet?.dismiss() ?: Unit
}

/** Round progress line in the theme's gradient, drawn around the app icon. */
private class ProgressRing(ctx: Context) : View(ctx), Skinnable {
    enum class Mode { EMPTY, SPIN, PROGRESS, DONE }

    private val track = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG)
    private val box = RectF()
    private var a = Themes.current.a
    private var b = Themes.current.b
    private var shown = 0f                  // what is drawn; glides to [value]
    private var angle = 0f
    private var glide: ValueAnimator? = null
    private var spin: ValueAnimator? = null

    var mode = Mode.EMPTY
        set(v) {
            if (field == v) return
            field = v
            line.shader = null
            if (v == Mode.EMPTY || v == Mode.SPIN) { glide?.cancel(); shown = 0f }
            runSpin()
            invalidate()
        }

    var value = 0f
        set(v) {
            val to = v.coerceIn(0f, 1f)
            if (field == to) return
            field = to
            glide?.cancel()
            if (mode != Mode.PROGRESS || !isAttachedToWindow) { shown = to; invalidate(); return }
            glide = ValueAnimator.ofFloat(shown, to).apply {
                duration = 260
                interpolator = DecelerateInterpolator()
                addUpdateListener { shown = it.animatedValue as Float; invalidate() }
                start()
            }
        }

    init {
        val w = ctx.dp(5)
        for (p in listOf(track, line)) { p.style = Paint.Style.STROKE; p.strokeWidth = w; p.strokeCap = Paint.Cap.ROUND }
        track.color = Themes.current.card2
    }

    override fun skin(p: Palette) {
        a = p.a
        b = p.b
        track.color = p.card2
        line.shader = null
        invalidate()
    }

    private fun runSpin() {
        val on = mode == Mode.SPIN && isAttachedToWindow
        if (!on) { spin?.cancel(); spin = null; return }
        if (spin != null) return
        spin = ValueAnimator.ofFloat(0f, 360f).apply {
            duration = 1000
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener { angle = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); runSpin() }

    override fun onDetachedFromWindow() {
        spin?.cancel()
        spin = null
        glide?.cancel()
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) { line.shader = null }

    override fun onDraw(c: Canvas) {
        val half = track.strokeWidth / 2
        box.set(half, half, width - half, height - half)
        c.drawOval(box, track)
        if (line.shader == null) {
            val from = if (mode == Mode.DONE) Ui.OK else a
            val to = if (mode == Mode.DONE) Ui.OK2 else b
            line.shader = LinearGradient(0f, 0f, width.toFloat(), height.toFloat(), from, to, Shader.TileMode.CLAMP)
        }
        when (mode) {
            Mode.EMPTY -> {}
            Mode.SPIN -> c.drawArc(box, angle - 90f, 80f, false, line)
            Mode.PROGRESS -> if (shown > 0f) c.drawArc(box, -90f, 360f * shown, false, line)
            Mode.DONE -> c.drawOval(box, line)
        }
    }
}
