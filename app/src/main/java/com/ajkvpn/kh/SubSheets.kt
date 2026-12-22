package com.ajkvpn.kh

import com.ajkvpn.kh.ui.FlagText
import android.graphics.Typeface
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.ajkvpn.kh.ui.Themes
import com.ajkvpn.kh.ui.Ui
import com.ajkvpn.kh.ui.dpi

/**
 * Import subscription URL: paste an http(s):// link that returns ajk:// links (plain, base64, or locked ajk://L1.… links).
 * Saved subscriptions are listed below with Delete (they update by themselves every hour; a folder's long-press menu has "Update subscription"). [onChanged] runs on the UI thread with a toast text.
 */
class SubscriptionSheet(private val activity: AppCompatActivity, private val prefillUrl: String = "", private val prefillSelfSigned: Boolean = false, private val onChanged: (String) -> Unit) {

    private fun lp(w: Int = ViewGroup.LayoutParams.MATCH_PARENT, h: Int = ViewGroup.LayoutParams.WRAP_CONTENT) = LinearLayout.LayoutParams(w, h)

    fun show() {
        val ctx = activity
        val root = LinearLayout(ctx)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(ctx.dpi(18), ctx.dpi(20), ctx.dpi(18), ctx.dpi(22))

        fun text(t: String, size: Float, tag: String, bold: Boolean = false, fit: Boolean = false): TextView {
            val v = if (fit) com.ajkvpn.kh.ui.FitTextView(ctx) else TextView(ctx)
            v.text = t; v.textSize = size; v.tag = tag
            if (bold) v.typeface = Typeface.DEFAULT_BOLD
            return v
        }
        fun input(hint: String, type: Int): EditText {
            val e = EditText(ctx)
            e.tag = "input"; e.hint = hint; e.setSingleLine(); e.textSize = 14f; e.inputType = type
            e.setPadding(ctx.dpi(14), ctx.dpi(11), ctx.dpi(14), ctx.dpi(11))
            return e
        }
        fun button(label: String, tag: String): TextView {
            val t = text(label, 14f, tag, true, fit = true)
            t.gravity = Gravity.CENTER
            t.setPadding(ctx.dpi(8), ctx.dpi(12), ctx.dpi(8), ctx.dpi(12))
            t.isClickable = true; t.isFocusable = true
            return t
        }

        root.addView(text(L10n.t("Import subscription"), 17.5f, "tx", true), lp().apply { bottomMargin = ctx.dpi(4) })
        root.addView(text(L10n.t("Paste the subscription URL from your provider. The folder name is taken from the subscription automatically."), 12.5f, "mut"),
            lp().apply { bottomMargin = ctx.dpi(14) })

        val urlIn = input("https://example.com/sub/…", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        if (prefillUrl.isNotEmpty()) urlIn.setText(prefillUrl)
        root.addView(urlIn, lp())

        val selfRow = LinearLayout(ctx)
        selfRow.orientation = LinearLayout.HORIZONTAL
        selfRow.gravity = Gravity.CENTER_VERTICAL
        val selfCol = LinearLayout(ctx)
        selfCol.orientation = LinearLayout.VERTICAL
        selfCol.addView(text(L10n.t("Allow self-signed certificate"), 14.5f, "tx", true))
        selfCol.addView(text(L10n.t("For panels with their own HTTPS certificate. It is pinned on first use."), 11.5f, "mut"))
        val selfSw = com.ajkvpn.kh.ui.SwitchView(ctx)
        selfSw.put(prefillSelfSigned, false)
        selfRow.addView(selfCol, lp(0).apply { weight = 1f })
        selfRow.addView(selfSw, lp(ctx.dpi(50), ctx.dpi(30)).apply { marginStart = ctx.dpi(12) })
        root.addView(selfRow, lp().apply { topMargin = ctx.dpi(12) })

        val btns = LinearLayout(ctx)
        btns.orientation = LinearLayout.HORIZONTAL
        val close = button(L10n.t("Close"), "ghost")
        val paste = button(L10n.t("Paste"), "ghost")
        val go = button(L10n.t("Import"), "btn")
        btns.addView(close, lp(0).apply { weight = 1f })
        btns.addView(paste, lp(0).apply { weight = 1f; marginStart = ctx.dpi(10) })
        btns.addView(go, lp(0).apply { weight = 1.3f; marginStart = ctx.dpi(10) })
        root.addView(btns, lp().apply { topMargin = ctx.dpi(16) })

        val listBox = LinearLayout(ctx)
        listBox.orientation = LinearLayout.VERTICAL
        root.addView(listBox, lp().apply { topMargin = ctx.dpi(8) })

        val sv = ScrollView(ctx)
        sv.addView(root)
        val sheet = ThemedSheet(activity, sv)

        var busy = false
        fun fmt(ms: Long): String = if (ms <= 0) L10n.t("never updated")
            else L10n.f("updated %s", L10n.date(java.text.SimpleDateFormat("d MMM HH:mm", java.util.Locale.US).format(java.util.Date(ms))))

        fun finish(r: SubResult, done: () -> Unit) {
            busy = false
            if (r.error != null) {
                if (r.sslTrust) selfSw.put(true, true)                      // offer the fix: just tap Import again
                Toast.makeText(ctx, L10n.msg(r.error ?: ""), Toast.LENGTH_LONG).show()
                done()
                return
            }
            sheet.dismiss()
            onChanged(r.summary())
        }

        lateinit var rebuildList: () -> Unit
        rebuildList = {
            listBox.removeAllViews()
            if (Store.subs.isNotEmpty()) {
                listBox.addView(text(L10n.t("Saved subscriptions"), 13f, "mut", true), lp().apply { topMargin = ctx.dpi(12); bottomMargin = ctx.dpi(6) })
                for (sub in Store.subs.toList()) {
                    // card: [gradient folder badge]  name / servers · updated / expiry  [trash icon]
                    val row = LinearLayout(ctx)
                    row.orientation = LinearLayout.HORIZONTAL
                    row.gravity = Gravity.CENTER_VERTICAL
                    row.tag = "row"
                    row.setPadding(ctx.dpi(12), ctx.dpi(12), ctx.dpi(10), ctx.dpi(12))

                    val badge = FrameLayout(ctx)
                    badge.tag = "logo"                                   // themed gradient square
                    val folder = ImageView(ctx)
                    folder.setImageResource(R.drawable.ic_folder)
                    folder.setColorFilter(com.ajkvpn.kh.ui.Themes.onAccent(com.ajkvpn.kh.ui.Themes.current))
                    badge.addView(folder, FrameLayout.LayoutParams(ctx.dpi(20), ctx.dpi(20), Gravity.CENTER))
                    row.addView(badge, lp(ctx.dpi(40), ctx.dpi(40)))

                    val col = LinearLayout(ctx)
                    col.orientation = LinearLayout.VERTICAL
                    val n = Store.servers.count { it.subId == sub.id }
                    col.addView(text(Store.group(sub.groupId)?.name ?: sub.name, 15f, "tx", true).also { FlagText.set(it, it.text)
                        it.maxLines = 1; it.ellipsize = android.text.TextUtils.TruncateAt.END
                    })
                    col.addView(text(L10n.servers(n) + " · " + fmt(sub.lastOk), 11.5f, "mut", fit = true).also {
                        it.maxLines = 1; it.ellipsize = android.text.TextUtils.TruncateAt.END
                    }, lp().apply { topMargin = ctx.dpi(2) })
                    if (sub.expire > 0) {
                        val line = text(L10n.f(if (sub.expired) "Expired %s · %s" else "Expires %s · %s", L10n.date(Subscriptions.fmtDate(sub.expire)),
                            L10n.msg(Subscriptions.relative(sub.expire))), 11.5f, "mut", fit = true)
                        line.maxLines = 1; line.ellipsize = android.text.TextUtils.TruncateAt.END
                        if (sub.expired) line.setTextColor(Ui.BAD)
                        col.addView(line, lp().apply { topMargin = ctx.dpi(1) })
                    }
                    row.addView(col, lp(0).apply { weight = 1f; marginStart = ctx.dpi(12) })

                    val del = FrameLayout(ctx)
                    del.tag = "icon"                                     // themed ripple square
                    del.isClickable = true; del.isFocusable = true
                    del.contentDescription = L10n.t("Delete")
                    val trash = ImageView(ctx)
                    trash.setImageResource(R.drawable.ic_trash)
                    trash.setColorFilter(Ui.BAD)
                    del.addView(trash, FrameLayout.LayoutParams(ctx.dpi(20), ctx.dpi(20), Gravity.CENTER))
                    row.addView(del, lp(ctx.dpi(42), ctx.dpi(42)).apply { marginStart = ctx.dpi(8) })

                    del.setOnClickListener {
                        if (busy) return@setOnClickListener
                        val gName = Store.group(sub.groupId)?.name ?: sub.name
                        val cnt = Store.servers.count { it.subId == sub.id }
                        confirmDialog(
                            activity,
                            title = L10n.t("Delete subscription?"),
                            message = L10n.f("“%s” will be removed together with its %s and its folder. This can’t be undone.", gName, L10n.servers(cnt)),
                            confirmLabel = L10n.t("Delete")
                        ) {
                            Subscriptions.remove(sub)
                            rebuildList()
                            onChanged(L10n.t("Subscription deleted"))
                        }
                    }
                    listBox.addView(row, lp().apply { bottomMargin = ctx.dpi(8) })
                }
            }
            Ui.skin(listBox, Themes.current)
        }
        rebuildList()

        close.setOnClickListener { sheet.dismiss() }
        paste.setOnClickListener {
            val t = ctx.clipboardText()?.trim().orEmpty()
            if (Subscriptions.validUrl(t)) { urlIn.setText(t); go.performClick() }      // paste = import right away
            else Toast.makeText(ctx, L10n.t("Clipboard has no https:// URL"), Toast.LENGTH_SHORT).show()
        }
        go.setOnClickListener {
            if (busy) return@setOnClickListener
            val u = urlIn.text.toString().trim()
            if (!Subscriptions.validUrl(u)) {
                Toast.makeText(ctx, L10n.t("Enter a valid https:// subscription URL"), Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            busy = true
            go.text = L10n.t("Downloading…")
            val nm = ""
            val selfOn = selfSw.checked
            Store.io.execute {
                val pv = Subscriptions.preview(u, nm, selfOn)
                activity.runOnUiThread {
                    busy = false
                    go.text = L10n.t("Import")
                    if (pv.error != null) {
                        if (pv.sslTrust) selfSw.put(true, true)                 // offer the fix: just tap Import again
                        Toast.makeText(ctx, L10n.msg(pv.error ?: ""), Toast.LENGTH_LONG).show()
                    } else {
                        // auto add: no confirm sheet
                        busy = true
                        go.text = L10n.t("Adding…")
                        Store.io.execute {
                            val r = Subscriptions.commit(pv)
                            activity.runOnUiThread {
                                go.text = L10n.t("Import")
                                finish(r) { }
                            }
                        }
                    }
                }
            }
        }
        sheet.show()
    }
}
