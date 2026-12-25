package com.ajkvpn.kh

import com.ajkvpn.kh.ui.Spinner
import com.ajkvpn.kh.ui.PingQueue
import com.ajkvpn.kh.ui.FlagText
import android.content.res.ColorStateList
import android.graphics.drawable.Drawable
import android.graphics.drawable.LayerDrawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import androidx.core.content.ContextCompat
import androidx.core.widget.ImageViewCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.ajkvpn.kh.core.Profile
import com.ajkvpn.kh.databinding.ItemServerBinding
import com.ajkvpn.kh.databinding.ItemSubHeaderBinding
import com.ajkvpn.kh.ui.NightLook
import com.ajkvpn.kh.ui.Palette
import com.ajkvpn.kh.ui.Themes
import com.ajkvpn.kh.ui.Ui
import com.ajkvpn.kh.ui.dp
import com.ajkvpn.kh.ui.dpi

/** Immutable snapshot of a server for the list (DiffUtil needs value equality). */
data class ServerRow(
    val id: String,
    val name: String,
    val type: String,
    val security: String,
    val ping: Int,
    val selected: Boolean,
    val active: Boolean,
    val locked: Boolean = false,
    val exp: Long = 0,
    val uid: String = "",
    val group: String = "",         // folder name, only filled in the "All" view
    val noDelete: Boolean = false,  // server of an encrypted subscription: no delete button / swipe
    val fromSub: Boolean = false,   // comes from a subscription: shown inside the "Subscription" container
    val inBox: Boolean = false,     // listed under its container header in the All view (indented, no badge)
    // ---- container header row (All view): one per subscription, e.g. "METFONE"
    val header: Boolean = false,
    val subId: String = "",
    val count: Int = 0,
    val expText: String = "",
    val expired: Boolean = false,
    val collapsed: Boolean = false,
    val updating: Boolean = false,
    val notice: Boolean = false     // text-only entry ("Subscription expired · date"): no latency test, cannot connect
)

class ServerAdapter(
    private val onClick: (String) -> Unit,
    private val onEdit: (String) -> Unit,
    private val onShare: (String) -> Unit,
    private val onDelete: (String) -> Unit,
    private val onPing: (String) -> Unit,
    private val onMenu: (String, View) -> Unit,
    private val onToggle: (String) -> Unit = {},            // container header tapped: expand / hide its servers
    private val onSubUpdate: (String) -> Unit = {},         // container header refresh button
    private val onSubMenu: (String, View) -> Unit = { _, _ -> }
) : ListAdapter<ServerRow, RecyclerView.ViewHolder>(DIFF) {

    companion object {
        /** Rows that only changed their latency are re-bound with this payload (ping text + colour, nothing else). */
        const val PAYLOAD_PING = "ping"

        val DIFF = object : DiffUtil.ItemCallback<ServerRow>() {
            override fun areItemsTheSame(a: ServerRow, b: ServerRow) = a.id == b.id
            override fun areContentsTheSame(a: ServerRow, b: ServerRow) = a == b
            override fun getChangePayload(a: ServerRow, b: ServerRow): Any? =
                if (a.copy(ping = b.ping) == b) PAYLOAD_PING else null
        }

        // uid() is a SHA-256 of the secret: computed once per secret, not once per row on every list refresh
        private val uidCache = HashMap<String, String>()
        private fun uidOf(p: Profile): String = uidCache.getOrPut(p.secret) { p.uid() }

        private val dateFmt = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US)

        /** "Expires 12 Dec 2026 · in 41 days" / "Expired 12 Dec 2026 · 3 days ago" */
        private fun expLine(sub: Subscription): Pair<String, Boolean> {
            if (sub.expire <= 0) return Pair("", sub.expired)
            val expired = sub.expired || System.currentTimeMillis() / 1000L >= sub.expire
            return Pair(L10n.f(if (expired) "Expired %s · %s" else "Expires %s · %s", L10n.date(Subscriptions.fmtDate(sub.expire)), L10n.msg(Subscriptions.relative(sub.expire))), expired)
        }

        /**
         * The list. In the All view every subscription is ONE container (its name, e.g. METFONE) with its servers under it;
         * the container sits where the subscription's first server is (new imports are on top). Other servers follow in order.
         */
        fun rows(): List<ServerRow> {
          val inAll = Store.currentGroup == null
          val groupNames = if (inAll) Store.groups.associate { it.id to it.name } else emptyMap()
          val vis = Store.visible()
          fun row(s: ServerEntry, inBox: Boolean): ServerRow = rowOf(s, inAll, groupNames, inBox)
          if (!inAll || Store.subs.isEmpty()) return vis.map { row(it, false) }
          val out = ArrayList<ServerRow>(vis.size + Store.subs.size)
          val done = HashSet<String>()
          for (s in vis) {
              val sub = s.subId?.let { id -> Store.subs.firstOrNull { it.id == id } }
              if (sub == null) { out.add(row(s, false)); continue }
              if (!done.add(sub.id)) continue
              val members = vis.filter { it.subId == sub.id }
              val (ex, expired) = expLine(sub)
              out.add(ServerRow(id = "sub:" + sub.id, name = sub.name, type = "", security = "", ping = ServerEntry.PING_NONE,
                  selected = false, active = false, header = true, subId = sub.id, count = members.size, expText = ex,
                  expired = expired, collapsed = sub.collapsed, updating = Subscriptions.updating.contains(sub.id)))
              if (!sub.collapsed) for (m in members) out.add(row(m, true))
          }
          return out
        }

        private fun rowOf(s: ServerEntry, inAll: Boolean, groupNames: Map<String, String>, inBox: Boolean): ServerRow {
            val p = s.profile
            return ServerRow(
                id = s.id,
                name = p.name,
                type = when (p.type) {
                    Profile.TYPE_XHTTP -> "xhttp"
                    Profile.TYPE_GRPC -> "grpc"
                    Profile.TYPE_HTTPUPGRADE -> "httpupgrade"
                    Profile.TYPE_SOCKS5 -> "socks5"
                    Profile.TYPE_V2RAY -> "V2RAY"
                    Profile.TYPE_EZ -> "EZ " + com.ajkvpn.kh.core.EzTunnel.label(p.net)
                    Profile.TYPE_DNS -> when {
                        Profile.DNS_TYPE_DNSKEY.equals(p.dnsType) -> "dnskey"
                        Profile.DNS_TYPE_NULL.equals(p.dnsType) -> "dnsnull"
                        else -> "dns"
                    }
                    Profile.TYPE_DNS2 -> when {
                        Profile.DNS_TYPE_DNSKEY.equals(p.dnsType) -> "dns2key"
                        Profile.DNS_TYPE_NULL.equals(p.dnsType) -> "dns2null"
                        else -> "dns2"
                    }
                    Profile.TYPE_VAYDNS -> "vdns"
                    else -> "ws"
                },
                security = if (p.isEz) "" else if (p.isTls) "tls" else "none",
                ping = if (PingQueue.waiting(s.id)) ServerEntry.PING_TESTING else s.pingMs,
                selected = s.id == Store.selectedId,
                active = VpnState.serverId == s.id && VpnState.status == Status.CONNECTED,
                locked = p.lock,
                exp = p.exp,
                uid = uidOf(p),
                group = if (inAll && !inBox) groupNames[s.groupId] ?: "" else "",
                notice = p.notice,
                fromSub = s.subId != null,
                inBox = inBox,
                noDelete = Store.noDelete(s)
            )
        }
    }

    private fun fmtDate(sec: Long): String = dateFmt.format(java.util.Date(sec * 1000))

    class VH(val b: ItemServerBinding) : RecyclerView.ViewHolder(b.root) {
        var loadingId: String? = null      // server whose loading sign is showing, to pop its result in
    }

    /** Ids that already played their entrance animation (web: @keyframes in, 30 ms stagger). */
    private val seen = HashSet<String>()

    /** The row whose selection bar already played its grow-in. */
    private var shownSel: String? = null

    class HeaderVH(val b: ItemSubHeaderBinding) : RecyclerView.ViewHolder(b.root)

    private val TYPE_SERVER = 0
    private val TYPE_HEADER = 1

    override fun getItemViewType(position: Int) = if (getItem(position).header) TYPE_HEADER else TYPE_SERVER

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder =
        if (viewType == TYPE_HEADER) HeaderVH(ItemSubHeaderBinding.inflate(LayoutInflater.from(parent.context), parent, false).also { L10n.views(it.root) })
        else VH(ItemServerBinding.inflate(LayoutInflater.from(parent.context), parent, false).also { L10n.views(it.root) })

    override fun onBindViewHolder(h: RecyclerView.ViewHolder, position: Int, payloads: MutableList<Any>) {
        if (h is VH && payloads.isNotEmpty() && payloads.all { it == PAYLOAD_PING }) {
            bindPing(h, getItem(position), Themes.current)      // only the latency changed: cheap update
            return
        }
        super.onBindViewHolder(h, position, payloads)
    }

    override fun onBindViewHolder(h: RecyclerView.ViewHolder, position: Int) {
        if (h is HeaderVH) { bindHeader(h, getItem(position)); return }
        bindServer(h as VH, getItem(position), position)
    }

    // ------------------------------------------------------------------ container header (All view): "METFONE"
    private fun bindHeader(h: HeaderVH, r: ServerRow) {
        val v = h.b
        val ctx = v.card.context
        val p = Themes.current
        FlagText.set(v.tvTitle, r.name)
        v.tvMeta.text = "SUB · " + L10n.servers(r.count)
        v.tvExp.text = r.expText
        v.tvExp.visibility = if (r.expText.isEmpty()) View.GONE else View.VISIBLE
        paintHeader(h, r, p)
        // expand / hide: the arrow points down when open, right when hidden
        val want = if (r.collapsed) -90f else 0f
        if (v.ivChev.tag != r.id) { v.ivChev.animate().cancel(); v.ivChev.rotation = want; v.ivChev.tag = r.id }
        else v.ivChev.animate().rotation(want).setDuration(220).setInterpolator(DecelerateInterpolator()).start()
        // update button spins while this subscription downloads
        v.btnUpdate.animate().cancel()
        if (r.updating) {
            v.btnUpdate.isEnabled = false
            v.btnUpdate.animate().rotationBy(360f * 20).setDuration(20000L).setInterpolator(android.view.animation.LinearInterpolator()).start()
        } else {
            v.btnUpdate.isEnabled = true
            v.btnUpdate.rotation = 0f
        }
        v.card.setOnClickListener { onToggle(r.subId) }
        v.card.setOnLongClickListener { onSubMenu(r.subId, v.card); true }
        v.btnUpdate.setOnClickListener { onSubUpdate(r.subId) }
    }

    /** Colours only (theme change); also run for header views that were cached off-screen. */
    private fun paintHeader(h: HeaderVH, r: ServerRow, p: Palette) {
        val v = h.b
        val ctx = v.card.context
        v.tvTitle.setTextColor(p.tx)
        v.tvMeta.setTextColor(p.mut)
        v.tvExp.setTextColor(if (r.expired) Ui.BAD else p.a)
        val rad = ctx.dp(16)
        v.card.background = LayerDrawable(arrayOf<Drawable>(NightLook.card(p, rad, ctx.dp(1)), Ui.grad(Ui.alpha(p.a, .22f), Ui.alpha(p.b, .10f), rad)))
        v.card.foreground = Ui.ripple(Ui.alpha(p.tx, .08f), rad)
        NightLook.fonts(v.card)
        v.iconBox.background = Ui.grad(p.a, p.b, ctx.dp(12))
        ImageViewCompat.setImageTintList(v.iconBox.getChildAt(0) as android.widget.ImageView, ColorStateList.valueOf(Themes.onAccent(p)))
        ImageViewCompat.setImageTintList(v.btnUpdate, ColorStateList.valueOf(p.a))
        ImageViewCompat.setImageTintList(v.ivChev, ColorStateList.valueOf(p.mut))
    }

    private fun bindServer(h: VH, r: ServerRow, position: Int) {
        val v = h.b
        val card = v.card
        val ctx = card.context

        FlagText.set(v.tvName, if (r.notice) L10n.msg(r.name) else r.name)      // only the app's own "expired" text is translated
        v.tvContainer.visibility = if (r.fromSub && !r.notice && !r.inBox) View.VISIBLE else View.GONE      // "Subscription" badge (not needed under its container header)
        // servers under their container header are indented
        (card.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
            val want = ctx.dpi(if (r.inBox) 24 else 16)
            if (lp.marginStart != want) { lp.marginStart = want; card.layoutParams = lp }
        }
        if (r.notice) {
            v.tvDetail.text = L10n.t("Renew it, then update the subscription")
            v.tvDetail.visibility = View.VISIBLE
        } else {                                                    // the expiry date is shown once, under the subscription folder
            v.tvDetail.visibility = View.GONE
        }
        if (r.group.isNotEmpty()) {                                 // folder name (All view only); UID / device UUID stay in Settings
            FlagText.set(v.tvVia, shortName(r.group))
            v.tvVia.visibility = View.VISIBLE
        } else {
            v.tvVia.visibility = View.GONE
        }
        val vis = if (r.locked) View.GONE else View.VISIBLE        // locked: hide transport / security / edit / share
        v.tagType.visibility = vis
        v.btnEdit.visibility = vis
        v.btnShare.visibility = vis
        v.btnDel.visibility = if (r.noDelete) View.GONE else View.VISIBLE   // encrypted subscription: servers cannot be deleted
        v.tagType.text = r.type
        v.tagOn.visibility = if (r.active) View.VISIBLE else View.GONE
        v.bar.animate().cancel()
        if (r.selected) {
            v.bar.visibility = View.VISIBLE
            if (shownSel != r.id) {                                 // newly picked: the marker grows in
                shownSel = r.id
                v.bar.scaleY = 0f
                v.bar.animate().scaleY(1f).setDuration(380).setInterpolator(OvershootInterpolator(2.5f)).start()
            } else {
                v.bar.scaleY = 1f
            }
        } else {
            v.bar.visibility = View.GONE
            v.bar.scaleY = 1f
        }
        paint(h, r, Themes.current)

        card.setOnClickListener { onClick(r.id) }
        card.setOnLongClickListener { onMenu(r.id, card); true }
        v.tvPing.setOnClickListener { onPing(r.id) }
        v.btnEdit.setOnClickListener { onEdit(r.id) }
        v.btnShare.setOnClickListener { onShare(r.id) }
        v.btnDel.setOnClickListener { onDelete(r.id) }

        // only the first screenful plays the entrance; rows scrolled into view later just appear (smooth fast scroll)
        if (seen.add(r.id) && position < 12) {
            card.animate().cancel()
            card.alpha = 0f
            card.translationY = ctx.dp(8)
            card.animate().alpha(1f).translationY(0f)
                .setStartDelay(position * 30L)
                .setDuration(250)
                .setInterpolator(DecelerateInterpolator())
                .start()
        }
    }

    // rows that leave the screen or go back to the pool must not keep a half-played animation
    private fun reset(h: RecyclerView.ViewHolder) {
        val root = h.itemView                       // the waterfall animates the row root: never leave it invisible
        root.animate().cancel()
        root.alpha = 1f
        root.translationX = 0f
        root.translationY = 0f
        root.scaleX = 1f
        root.scaleY = 1f
        if (h is VH) {
            val c = h.b.card
            c.animate().cancel()
            c.alpha = 1f
            c.translationY = 0f
            c.scaleX = 1f
            c.scaleY = 1f
        }
    }

    override fun onViewRecycled(h: RecyclerView.ViewHolder) {
        reset(h)
        if (h is HeaderVH) h.b.btnUpdate.animate().cancel()
        super.onViewRecycled(h)
    }

    // Views kept in RecyclerView's off-screen cache are re-attached WITHOUT a new bind: they would keep the colours of the old theme.
    override fun onViewAttachedToWindow(h: RecyclerView.ViewHolder) {
        super.onViewAttachedToWindow(h)
        val pos = h.bindingAdapterPosition
        if (pos == RecyclerView.NO_POSITION || pos >= itemCount) return
        val p = Themes.current
        if (h is VH) paint(h, getItem(pos), p) else if (h is HeaderVH) paintHeader(h, getItem(pos), p)
    }

    override fun onViewDetachedFromWindow(h: RecyclerView.ViewHolder) {
        reset(h)
        super.onViewDetachedFromWindow(h)
    }

    /** Folder name on the card: at most 5 letters, then "..." (one line, never wraps). */
    private fun shortName(n: String): String {
        val t = n.trim().replace('\n', ' ')
        return if (t.codePointCount(0, t.length) <= 5) t else t.substring(0, t.offsetByCodePoints(0, 5)) + "..."
    }

    /** Latency text + colour of one row. */
    private fun bindPing(h: VH, r: ServerRow, p: Palette) {
        val t = h.b.tvPing
        val arrived = h.loadingId == r.id && r.ping != ServerEntry.PING_TESTING
        val loading = !r.notice && r.ping == ServerEntry.PING_TESTING
        h.loadingId = if (loading) r.id else null
        val spin = if (loading) Spinner(t.context.dpi(12), p.a) else null
        t.setCompoundDrawablesWithIntrinsicBounds(spin, null, null, null)
        t.animate().cancel()
        t.alpha = 1f; t.scaleX = 1f; t.scaleY = 1f
        if (arrived) {                                              // the new value pops in
            t.alpha = 0f; t.scaleX = 0.6f; t.scaleY = 0.6f
            t.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(260).setInterpolator(OvershootInterpolator(2.5f)).start()
        }
        if (r.notice) { t.text = ""; return }                       // nothing to measure on a text entry
        t.text = when {
            r.ping == ServerEntry.PING_TESTING -> ""
            r.ping == ServerEntry.PING_FAILED -> L10n.t("Timeout")
            r.ping >= 0 -> "${r.ping} ms"
            else -> L10n.t("Test")
        }
        t.setTextColor(
            when {
                r.ping >= 0 -> when {
                    r.ping < 400 -> Ui.OK
                    r.ping < 1000 -> Ui.WARN
                    else -> Ui.BAD
                }
                r.ping == ServerEntry.PING_FAILED -> Ui.BAD
                else -> p.mut
            }
        )
    }

    /** Colour-only pass; also run for visible rows on every frame of a theme change. */
    fun paint(h: VH, r: ServerRow, p: Palette) {
        val v = h.b
        val card = v.card
        val ctx = card.context
        val rad = ctx.dp(14)

        card.background = if (r.selected) {
            LayerDrawable(
                arrayOf<Drawable>(
                    NightLook.card(p, rad, ctx.dp(1)),
                    Ui.grad(Ui.alpha(p.a, .18f), Ui.alpha(p.b, .11f), rad)
                )
            )
        } else if (r.fromSub && !r.notice) {                          // subscription servers: a faint accent tint, like a container
            LayerDrawable(
                arrayOf<Drawable>(
                    NightLook.card(p, rad, ctx.dp(1)),
                    Ui.grad(Ui.alpha(p.a, .07f), Ui.alpha(p.b, .03f), rad)
                )
            )
        } else {
            NightLook.card(p, rad, ctx.dp(1))
        }
        if (r.fromSub && !r.notice) {
            val ic = ContextCompat.getDrawable(ctx, R.drawable.ic_inbox)?.mutate()
            if (ic != null) {
                ic.setBounds(0, 0, ctx.dpi(11), ctx.dpi(11))
                ic.setTint(p.a)
                v.tvContainer.setCompoundDrawablesRelative(ic, null, null, null)
                v.tvContainer.compoundDrawablePadding = ctx.dpi(4)
            }
            v.tvContainer.background = Ui.grad(Ui.alpha(p.a, .20f), Ui.alpha(p.b, .12f), ctx.dp(99))
            v.tvContainer.setTextColor(p.a)
        }
        card.foreground = Ui.ripple(Ui.alpha(p.tx, .08f), rad)
        NightLook.fonts(card)
        v.bar.background = Ui.bar(p.a, p.b, ctx.dp(4))

        v.tvName.setTextColor(p.tx)
        v.tvDetail.setTextColor(p.mut)
        v.tvName.setTextColor(if (r.notice) Ui.BAD else p.tx)
        v.tvVia.setTextColor(p.mut)
        if (r.group.isNotEmpty()) {
            val d = ContextCompat.getDrawable(ctx, R.drawable.ic_folder)?.mutate()
            if (d != null) {
                d.setBounds(0, 0, ctx.dpi(11), ctx.dpi(11))
                d.setTint(p.a)
                v.tvVia.setCompoundDrawablesRelative(d, null, null, null)
                v.tvVia.compoundDrawablePadding = ctx.dpi(5)
            }
        } else {
            v.tvVia.setCompoundDrawablesRelative(null, null, null, null)
        }

        val tag = Ui.rrect(p.card2, ctx.dp(8))
        v.tagType.background = tag
        v.tagType.setTextColor(p.mut)
        v.tagOn.background = Ui.rrect(p.card2, ctx.dp(8))
        v.tagOn.setTextColor(Ui.OK)

        bindPing(h, r, p)

        val states = arrayOf(intArrayOf(android.R.attr.state_pressed), intArrayOf())
        val tint = ColorStateList(states, intArrayOf(p.a, p.mut))
        ImageViewCompat.setImageTintList(v.btnEdit, tint)
        ImageViewCompat.setImageTintList(v.btnShare, tint)
        ImageViewCompat.setImageTintList(v.btnDel, ColorStateList(states, intArrayOf(Ui.BAD, p.mut)))
    }

    fun repaintVisible(rv: RecyclerView) {
        val p = Themes.current
        for (i in 0 until rv.childCount) {
            val vh = rv.getChildViewHolder(rv.getChildAt(i))
            val pos = vh.bindingAdapterPosition
            if (pos == RecyclerView.NO_POSITION) continue
            if (vh is VH) paint(vh, getItem(pos), p) else if (vh is HeaderVH) paintHeader(vh, getItem(pos), p)
        }
        rv.invalidate()                                  // the panel behind each subscription follows the theme
    }
}


/**
 * Background panel behind a subscription in the All list: the container header and all its servers sit together on one
 * soft, rounded, accent-tinted panel (drawn under the cards). A folded container (header only) gets no panel.
 * The panel follows its cards while they animate: it moves and fades with them (see [attach]).
 */
class SubBoxDecoration(private val adapter: ServerAdapter) : RecyclerView.ItemDecoration() {
    private val fill = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    private val line = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { style = android.graphics.Paint.Style.STROKE }
    private val rect = android.graphics.RectF()
    private var lastFrame = 0

    /**
     * Card animations (folder switch cascade, add / remove, pick) move the cards without repainting the list, so the
     * panel would stay where it was last drawn until the next scroll or touch. Before every frame, compare where the
     * cards are now with the last frame and repaint the list if anything moved or faded.
     */
    fun attach(rv: RecyclerView) {
        rv.addItemDecoration(this)
        rv.viewTreeObserver.addOnPreDrawListener {
            var frame = rv.childCount
            for (i in 0 until rv.childCount) {
                val v = rv.getChildAt(i)
                frame = 31 * frame + v.top
                frame = 31 * frame + v.bottom
                frame = 31 * frame + v.translationY.toBits()
                frame = 31 * frame + v.alpha.toBits()
            }
            if (frame != lastFrame) {
                lastFrame = frame
                rv.invalidate()
            }
            true
        }
    }

    private fun start(list: List<ServerRow>, pos: Int): Int {
        var s = pos
        while (s >= 0 && !list[s].header) s--
        return s
    }

    private fun end(list: List<ServerRow>, s: Int): Int {
        var e = s
        while (e + 1 < list.size && list[e + 1].inBox) e++
        return e
    }

    override fun getItemOffsets(out: android.graphics.Rect, view: View, parent: RecyclerView, state: RecyclerView.State) {
        val list = adapter.currentList
        val pos = parent.getChildAdapterPosition(view)
        if (pos < 0 || pos >= list.size) return
        val d = parent.resources.displayMetrics.density
        val r = list[pos]
        if (r.header && pos + 1 < list.size && list[pos + 1].inBox) out.top = (6 * d).toInt()
        if (r.inBox && (pos + 1 >= list.size || !list[pos + 1].inBox)) out.bottom = (12 * d).toInt()
    }

    override fun onDraw(c: android.graphics.Canvas, parent: RecyclerView, state: RecyclerView.State) {
        val list = adapter.currentList
        if (list.isEmpty()) return
        val d = parent.resources.displayMetrics.density
        val p = Themes.current
        // header position -> alpha of its most visible card, so the panel fades out / in together with the cards
        val boxes = LinkedHashMap<Int, Float>()
        for (i in 0 until parent.childCount) {
            val child = parent.getChildAt(i)
            val pos = parent.getChildAdapterPosition(child)
            if (pos < 0 || pos >= list.size) continue
            val r = list[pos]
            val s = if (r.header) pos else if (r.inBox) start(list, pos) else continue
            if (s >= 0) boxes[s] = maxOf(boxes[s] ?: 0f, child.alpha)
        }
        for ((s, alpha) in boxes) {
            val e = end(list, s)
            if (e == s) continue                                          // folded: header only
            val hv = parent.findViewHolderForAdapterPosition(s)?.itemView
            val lv = parent.findViewHolderForAdapterPosition(e)?.itemView
            val top = if (hv != null) hv.top + hv.translationY - 8 * d else -24 * d
            val bottom = if (lv != null) lv.bottom + lv.translationY + 10 * d else parent.height + 24 * d
            rect.set(8 * d, top, parent.width - 8 * d, bottom)
            fill.shader = android.graphics.LinearGradient(rect.left, rect.top, rect.right, rect.bottom,
                Ui.alpha(p.a, .16f), Ui.alpha(p.b, .07f), android.graphics.Shader.TileMode.CLAMP)
            fill.alpha = (255 * alpha).toInt()
            c.drawRoundRect(rect, 20 * d, 20 * d, fill)
            line.color = Ui.alpha(p.a, .28f * alpha)
            line.strokeWidth = d
            c.drawRoundRect(rect, 20 * d, 20 * d, line)
        }
    }
}
