package com.ajkvpn.kh.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.os.SystemClock
import android.provider.Settings
import android.util.AttributeSet
import android.view.View
import com.ajkvpn.kh.Status
import com.ajkvpn.kh.VpnState

/**
 * The living picture behind the main screen while a holiday theme is selected ([HolidayArt]); an ordinary theme shows
 * nothing and costs nothing. It stops by itself when the app is not on screen, and stands still when the phone's
 * animations are off or "Moving effects" (Theme) is off.
 */
class HolidayView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs), Skinnable {
    private var art: HolidayArt? = null
    private var topPx = 0f
    private var groundPx = 0f
    private var visibleNow = false
    private var systemAnim = true
    private val start = SystemClock.uptimeMillis()
    private var still = 0L                          // time shown while standing still
    private var fadeIn: ValueAnimator? = null

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        isClickable = false
    }

    private val moving: Boolean get() = Themes.effects && systemAnim

    /** Status bar height and the top edge of the footer, where the scene stands. */
    fun place(top: Int, ground: Int) {
        if (topPx == top.toFloat() && groundPx == ground.toFloat()) return
        topPx = top.toFloat()
        groundPx = ground.toFloat()
        invalidate()
    }

    /** Centre and radius of the power button (AnajakVPN theme: the light around it). */
    fun orb(x: Float, y: Float, r: Float) {
        orb = floatArrayOf(x, y, r)
        art?.place(x, y, r)
        invalidate()
    }

    private var orb = floatArrayOf(0f, 0f, 0f)

    override fun skin(p: Palette) {
        val kind = HolidayArt.kindOf(Themes.selectedId)
        if (kind != art?.kind) {
            fadeIn?.cancel()
            art = kind?.let { HolidayArt(it, resources.displayMetrics.density) }
            art?.size(width, height)
            art?.place(orb[0], orb[1], orb[2])
            visibility = if (kind == null) GONE else VISIBLE
            if (kind != null) {
                alpha = 0f
                fadeIn = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = 450
                    addUpdateListener { alpha = it.animatedValue as Float }
                    start()
                }
            }
        }
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        art?.size(w, h)
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        visibleNow = visibility == VISIBLE
        if (visibleNow) {
            systemAnim = Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f
            invalidate()
        }
    }

    override fun onDraw(c: Canvas) {
        val a = art ?: return
        val now = SystemClock.uptimeMillis() - start
        if (moving) still = now
        a.mood = when (VpnState.status) { Status.CONNECTED -> 2; Status.CONNECTING -> 1; else -> 0 }
        val ground = if (groundPx > 0f) groundPx else height.toFloat()
        a.draw(c, topPx, ground, still / 1000f, !Wallpaper.has, moving)
        if (moving && visibleNow) postInvalidateOnAnimation()
    }
}
