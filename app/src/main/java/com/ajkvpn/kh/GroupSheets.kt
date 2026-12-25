package com.ajkvpn.kh

import com.ajkvpn.kh.ui.FlagText
import android.animation.ObjectAnimator
import android.content.Context
import android.graphics.Typeface
import android.text.InputFilter
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.ajkvpn.kh.core.Profile
import com.ajkvpn.kh.ui.Anim
import com.ajkvpn.kh.ui.MaxHeightScrollView
import com.ajkvpn.kh.ui.PickRow
import com.ajkvpn.kh.ui.dp
import com.ajkvpn.kh.ui.dpi

private fun gl(w: Int = ViewGroup.LayoutParams.MATCH_PARENT, h: Int = ViewGroup.LayoutParams.WRAP_CONTENT) =
    LinearLayout.LayoutParams(w, h)

private fun countText(n: Int) = L10n.servers(n)

private fun sheetRoot(ctx: Context, title: String, sub: String?): LinearLayout {
    val root = LinearLayout(ctx)
    root.orientation = LinearLayout.VERTICAL
    root.setPadding(ctx.dpi(18), ctx.dpi(20), ctx.dpi(18), ctx.dpi(22))
    val t = TextView(ctx)
    FlagText.set(t, title)
    t.textSize = 17.5f
    t.typeface = Typeface.DEFAULT_BOLD
    t.tag = "tx"
    t.maxLines = 1
    t.ellipsize = TextUtils.TruncateAt.END
    t.setPadding(0, 0, ctx.dpi(40), 0)                       // keep clear of the ✕
    root.addView(t, gl())
    if (sub != null) {
        val s = com.ajkvpn.kh.ui.FitTextView(ctx)
        FlagText.set(s, sub)
        s.textSize = 13f
        s.tag = "mut"
        s.maxLines = 1
        s.ellipsize = TextUtils.TruncateAt.END
        s.setPadding(0, 0, ctx.dpi(40), 0)
        root.addView(s, gl().apply { topMargin = ctx.dpi(2) })
    }
    return root
}

private fun sheetButton(ctx: Context, parent: LinearLayout, label: String, tag: String, first: Boolean): TextView {
    val t = com.ajkvpn.kh.ui.FitTextView(ctx)
    t.text = label
    t.gravity = Gravity.CENTER
    t.textSize = 14f
    t.typeface = Typeface.DEFAULT_BOLD
    t.tag = tag
    t.setPadding(0, ctx.dpi(12), 0, ctx.dpi(12))
    t.isClickable = true
    t.isFocusable = true
    val l = gl(0, ViewGroup.LayoutParams.WRAP_CONTENT)
    l.weight = 1f
    if (!first) l.marginStart = ctx.dpi(10)
    parent.addView(t, l)
    return t
}

private fun listScroll(ctx: Context, list: LinearLayout): MaxHeightScrollView {
    val sv = MaxHeightScrollView(ctx)
    sv.maxH = (ctx.resources.displayMetrics.heightPixels * 0.5f).toInt()
    sv.overScrollMode = View.OVER_SCROLL_NEVER
    sv.addView(list, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    return sv
}

/** Create a group, or rename [existing]. */
class GroupNameSheet(
    private val activity: AppCompatActivity,
    private val existing: ServerGroup?,
    private val onSaved: (ServerGroup) -> Unit
) {
    fun show() {
        val ctx = activity
        val root = sheetRoot(
            ctx,
            L10n.t(if (existing == null) "New group" else "Rename group"),
            L10n.t("Folders keep your servers tidy")
        )

        val et = EditText(ctx)
        et.tag = "input"
        et.hint = L10n.t("Group name")
        et.setSingleLine()
        et.textSize = 15f
        et.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
        et.imeOptions = EditorInfo.IME_ACTION_DONE
        et.filters = arrayOf<InputFilter>(InputFilter.LengthFilter(24))
        et.setPadding(ctx.dpi(14), ctx.dpi(12), ctx.dpi(14), ctx.dpi(12))
        existing?.let {
            et.setText(it.name)
            et.setSelection(et.text.length)
        }
        root.addView(et, gl().apply { topMargin = ctx.dpi(16) })

        val btns = LinearLayout(ctx)
        btns.orientation = LinearLayout.HORIZONTAL
        val cancel = sheetButton(ctx, btns, L10n.t("Cancel"), "ghost", true)
        val save = sheetButton(ctx, btns, L10n.t(if (existing == null) "Create" else "Save"), "btn", false)
        root.addView(btns, gl().apply { topMargin = ctx.dpi(18) })

        val sheet = ThemedSheet(activity, root)
        fun submit() {
            val name = et.text.toString().trim()
            if (name.isEmpty()) {
                ObjectAnimator.ofFloat(et, View.TRANSLATION_X, 0f, -12f, 12f, -8f, 8f, -4f, 0f).setDuration(320).start()
                Toast.makeText(ctx, L10n.t("Enter a group name"), Toast.LENGTH_SHORT).show()
                return
            }
            if (Store.groupExists(name, existing?.id)) {
                Toast.makeText(ctx, L10n.t("That group already exists"), Toast.LENGTH_SHORT).show()
                return
            }
            val g = if (existing != null) {
                Store.renameGroup(existing.id, name)
                existing
            } else {
                Store.addGroup(name)
            }
            sheet.dismiss()
            onSaved(g)
        }
        cancel.setOnClickListener { sheet.dismiss() }
        save.setOnClickListener { submit() }
        et.setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_DONE) {
                submit()
                true
            } else false
        }
        sheet.show()
        et.postDelayed({
            et.requestFocus()
            (ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(et, InputMethodManager.SHOW_IMPLICIT)
        }, 250)
    }
}

/** Long-press a server → Move to group: one tap on a folder moves it. */
class MoveGroupSheet(
    private val activity: AppCompatActivity,
    private val entry: ServerEntry,
    private val onMoved: (String?) -> Unit          // new group id, null = no group
) {
    fun show() {
        val ctx = activity
        val root = sheetRoot(ctx, L10n.t("Move to group"), entry.profile.name)
        val list = LinearLayout(ctx)
        list.orientation = LinearLayout.VERTICAL
        val rows = ArrayList<View>()
        lateinit var sheet: ThemedSheet

        fun move(to: String?) {
            sheet.dismiss()
            if (to != entry.groupId) {
                Store.moveToGroup(listOf(entry.id), to)
                onMoved(to)
            }
        }

        fun add(row: PickRow, checked: Boolean, click: () -> Unit) {
            row.setChecked(checked, false)
            row.setOnClickListener { click() }
            list.addView(row, gl().apply { topMargin = if (rows.isEmpty()) 0 else ctx.dpi(8) })
            rows.add(row)
        }

        add(PickRow(ctx, R.drawable.ic_inbox, L10n.t("No group"), countText(Store.servers.count { it.groupId == null }), true),
            entry.groupId == null) { move(null) }
        for (g in Store.groups) {
            if (Store.isSubGroup(g.id)) continue                      // subscription folders cannot be a target
            add(PickRow(ctx, R.drawable.ic_folder, g.name, countText(Store.count(g.id)), true),
                entry.groupId == g.id) { move(g.id) }
        }
        add(PickRow(ctx, R.drawable.ic_folder_add, L10n.t("New group…"), null, false), false) {
            sheet.dismiss()
            GroupNameSheet(activity, null) { g ->
                Store.moveToGroup(listOf(entry.id), g.id)
                onMoved(g.id)
            }.show()
        }

        root.addView(listScroll(ctx, list), gl().apply { topMargin = ctx.dpi(16); weight = 1f })
        val closeRow = LinearLayout(ctx)
        closeRow.orientation = LinearLayout.HORIZONTAL
        root.addView(closeRow, gl().apply { topMargin = ctx.dpi(16) })
        val close = sheetButton(ctx, closeRow, L10n.t("Close"), "ghost", true)
        sheet = ThemedSheet(activity, root)
        close.setOnClickListener { sheet.dismiss() }
        sheet.show()
        Anim.waterfall(rows, 120L, 45L, ctx.dp(14), 0f, 420L, 0.96f)
    }
}

/** Multi-select: tick servers, press Move, and they all land in [group]. */
class PickServersSheet(
    private val activity: AppCompatActivity,
    private val group: ServerGroup,
    private val onMoved: (Int) -> Unit
) {
    fun show() {
        val ctx = activity
        val cand = Store.servers.filter { it.groupId != group.id && it.subId == null }   // subscription servers stay in their folder
        val root = sheetRoot(ctx, L10n.f("Add to %s", group.name), null)
        lateinit var sheet: ThemedSheet

        if (cand.isEmpty()) {
            val msg = TextView(ctx)
            msg.text = L10n.t("No server can be moved here.")
            msg.textSize = 14f
            msg.tag = "mut"
            root.addView(msg, gl().apply { topMargin = ctx.dpi(14) })
            val btns = LinearLayout(ctx)
            root.addView(btns, gl().apply { topMargin = ctx.dpi(18) })
            val close = sheetButton(ctx, btns, L10n.t("Close"), "ghost", true)
            sheet = ThemedSheet(activity, root)
            close.setOnClickListener { sheet.dismiss() }
            sheet.show()
            return
        }

        val selected = LinkedHashSet<String>()
        val picks = ArrayList<Pair<String, PickRow>>()

        // "Select servers"  ·  Select all
        val head = LinearLayout(ctx)
        head.orientation = LinearLayout.HORIZONTAL
        head.gravity = Gravity.CENTER_VERTICAL
        val hint = TextView(ctx)
        hint.text = L10n.t("Tick the servers to move here")
        hint.textSize = 13f
        hint.tag = "mut"
        head.addView(hint, gl(0, ViewGroup.LayoutParams.WRAP_CONTENT).apply { weight = 1f })
        val all = TextView(ctx)
        all.text = L10n.t("Select all")
        all.textSize = 13f
        all.typeface = Typeface.DEFAULT_BOLD
        all.tag = "ic_a"
        all.setPadding(ctx.dpi(8), ctx.dpi(6), 0, ctx.dpi(6))
        all.isClickable = true
        all.isFocusable = true
        head.addView(all, gl(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(head, gl().apply { topMargin = ctx.dpi(10) })

        val list = LinearLayout(ctx)
        list.orientation = LinearLayout.VERTICAL
        val rows = ArrayList<View>()

        val btns = LinearLayout(ctx)
        btns.orientation = LinearLayout.HORIZONTAL
        val cancel = sheetButton(ctx, btns, L10n.t("Cancel"), "ghost", true)
        val move = sheetButton(ctx, btns, L10n.t("Move"), "btn", false)

        fun refresh() {
            move.text = if (selected.isEmpty()) L10n.t("Move") else L10n.f("Move %d", selected.size)
            move.alpha = if (selected.isEmpty()) 0.45f else 1f
            all.text = L10n.t(if (selected.size == cand.size) "Clear" else "Select all")
        }

        for (s in cand) {
            val p = s.profile
            val where = Store.group(s.groupId)?.name ?: L10n.t("No group")
            // locked server: no transport / security, just the lock
            val kindText = when (p.type) {
                Profile.TYPE_XHTTP -> "xhttp"
                Profile.TYPE_GRPC -> "grpc"
                Profile.TYPE_HTTPUPGRADE -> "httpupgrade"
                Profile.TYPE_SOCKS5 -> "socks5"
                Profile.TYPE_V2RAY -> "V2RAY"
                Profile.TYPE_EZ -> "EZ " + com.ajkvpn.kh.core.EzTunnel.label(p.net)
                Profile.TYPE_DNS -> if (Profile.DNS_TYPE_DNSKEY.equals(p.dnsType)) "dnskey" else "dns"
                Profile.TYPE_DNS2 -> if (Profile.DNS_TYPE_DNSKEY.equals(p.dnsType)) "dns2key" else "dns2"
                Profile.TYPE_VAYDNS -> "vdns"
                else -> "ws"
            }
            val kind = if (p.lock) L10n.t("Locked") else if (p.isEz) kindText else kindText + " · " + (if (p.isTls) "tls" else "none")
            val row = PickRow(ctx, if (p.lock) R.drawable.ic_lock else R.drawable.ic_bolt, p.name, "$kind · $where", true)
            row.setChecked(false, false)
            row.setOnClickListener {
                val on = !row.checked
                row.setChecked(on)
                if (on) selected.add(s.id) else selected.remove(s.id)
                refresh()
            }
            list.addView(row, gl().apply { topMargin = if (rows.isEmpty()) 0 else ctx.dpi(8) })
            rows.add(row)
            picks.add(s.id to row)
        }

        all.setOnClickListener {
            val everything = selected.size != cand.size
            selected.clear()
            for ((id, row) in picks) {
                row.setChecked(everything)
                if (everything) selected.add(id)
            }
            refresh()
        }

        root.addView(listScroll(ctx, list), gl().apply { topMargin = ctx.dpi(12); weight = 1f })
        root.addView(btns, gl().apply { topMargin = ctx.dpi(16) })
        refresh()

        sheet = ThemedSheet(activity, root)
        cancel.setOnClickListener { sheet.dismiss() }
        move.setOnClickListener {
            if (selected.isEmpty()) {
                Toast.makeText(ctx, L10n.t("Tick at least one server"), Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val n = selected.size
            Store.moveToGroup(selected.toList(), group.id)
            sheet.dismiss()
            onMoved(n)
        }
        sheet.show()
        Anim.waterfall(rows, 120L, 45L, ctx.dp(14), 0f, 420L, 0.96f)
    }
}
