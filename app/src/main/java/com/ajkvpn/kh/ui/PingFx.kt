package com.ajkvpn.kh.ui

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.os.SystemClock
import com.ajkvpn.kh.Store

/** Small spinning arc: the loading sign of a ping check (on the button and in place of each "ms"). */
class Spinner(private val size: Int, color: Int) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = size * 0.14f
        this.color = color
    }
    private val oval = RectF()
    private val next = Runnable { invalidateSelf() }

    override fun draw(canvas: Canvas) {
        val r = (size - paint.strokeWidth) / 2f
        oval.set(bounds.exactCenterX() - r, bounds.exactCenterY() - r, bounds.exactCenterX() + r, bounds.exactCenterY() + r)
        val now = SystemClock.uptimeMillis()
        val turn = (now % 800) * 360f / 800f                       // one turn in 0.8 s
        val alpha = paint.alpha
        paint.alpha = alpha / 5                                    // faint full ring behind the arc
        canvas.drawOval(oval, paint)
        paint.alpha = alpha
        canvas.drawArc(oval, turn, 100f, false, paint)
        scheduleSelf(next, now + 16)                               // next frame, only while it is being drawn
    }

    override fun getIntrinsicWidth() = size
    override fun getIntrinsicHeight() = size
    override fun setAlpha(alpha: Int) { paint.alpha = alpha }
    override fun setColorFilter(filter: ColorFilter?) { paint.colorFilter = filter }
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}

/**
 * Ping checks started by the user: which rows still show the loading sign.
 * "Test all" reveals its results in list order (server 1, then server 2 ...), even when a later one answers first.
 * Main thread only.
 */
object PingQueue {
    private val ordered = LinkedHashSet<String>()      // test all
    private val single = HashSet<String>()             // one server tapped: shown as soon as it answers

    fun startAll(ids: List<String>) { ordered.clear(); ordered.addAll(ids); single.removeAll(ids.toSet()) }
    fun startOne(id: String) { if (id !in ordered) single.add(id) }

    fun clear() { ordered.clear(); single.clear() }     // new screen: nothing is ticking any more
    fun waiting(id: String) = id in ordered || id in single
    fun runningAll() = ordered.isNotEmpty()
    fun idle() = ordered.isEmpty() && single.isEmpty()

    /** Reveals what is ready: every finished single check, and at most ONE more server of "test all". */
    fun step(): Boolean {
        var changed = single.removeAll { Store.find(it)?.testing != true }
        val head = ordered.firstOrNull()
        if (head != null && Store.find(head)?.testing != true) { ordered.remove(head); changed = true }
        return changed
    }
}
