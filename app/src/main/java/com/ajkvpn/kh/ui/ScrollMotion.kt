package com.ajkvpn.kh.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.provider.Settings
import android.view.View
import android.view.animation.PathInterpolator
import androidx.recyclerview.widget.RecyclerView
import com.ajkvpn.kh.R

/**
 * Server list scroll motion (both directions):
 *
 *  - Fade in: a card that comes into view while you scroll glides in from the side you are scrolling towards
 *    (scroll down: rises from below; scroll up: drops from above), fading and scaling up (~0.34 s, soft ease-out).
 *  - Fade out: cards that leave at the top or bottom edge fade and shrink a little, following the finger exactly
 *    (driven by the scroll position, not a timer, so it never lags or jitters on a fast fling).
 *
 * Both effects write the same three properties (alpha, scale, translationY), so they are combined in one place
 * ([apply]) instead of fighting each other. Cards owned by the waterfall / ripple in [Anim] are left alone.
 * With "Animator duration scale" off in Developer options the fade-in is skipped (edge fade stays, it has no timer).
 */
class ScrollMotion(private val rv: RecyclerView) : RecyclerView.OnScrollListener() {

    private val ctx = rv.context
    private val enterDy = ctx.dp(26)
    private val ease = PathInterpolator(0.22f, 1f, 0.36f, 1f)       // easeOutQuint: fast start, long soft landing
    private val edgeEase = PathInterpolator(0.33f, 0f, 0.2f, 1f)
    private var dir = 0                                                 // +1 scrolling down, -1 scrolling up
    private var userScroll = false

    private class St(var enter: Float = 1f, var edge: Float = 1f, var from: Int = 0, var anim: ValueAnimator? = null)

    private fun st(v: View): St =
        (v.getTag(R.id.tag_scroll_motion) as? St) ?: St().also { v.setTag(R.id.tag_scroll_motion, it) }

    private val attachL = object : RecyclerView.OnChildAttachStateChangeListener {
        override fun onChildViewAttachedToWindow(view: View) {
            val s = st(view)
            s.anim?.cancel(); s.anim = null
            s.enter = 1f
            s.edge = 1f
            if (!userScroll || dir == 0 || !animatorsOn() || Anim.isBusy(view)) return
            enter(view, s)
        }

        override fun onChildViewDetachedFromWindow(view: View) {
            val s = view.getTag(R.id.tag_scroll_motion) as? St ?: return
            s.anim?.let { s.anim = null; it.cancel() }
            s.enter = 1f
            s.edge = 1f
            if (view.layerType != View.LAYER_TYPE_NONE) view.setLayerType(View.LAYER_TYPE_NONE, null)
        }
    }

    fun attach(): ScrollMotion {
        rv.addOnScrollListener(this)
        rv.addOnChildAttachStateChangeListener(attachL)
        return this
    }

    override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
        when (newState) {
            RecyclerView.SCROLL_STATE_DRAGGING, RecyclerView.SCROLL_STATE_SETTLING -> userScroll = true
            RecyclerView.SCROLL_STATE_IDLE -> { userScroll = false; edges() }
        }
    }

    override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
        if (dy == 0) return                                             // a re-layout / scrollToPosition, not a scroll
        dir = if (dy > 0) 1 else -1
        edges()
    }

    /** Fade-in of one card that just entered the screen. */
    private fun enter(v: View, s: St) {
        s.from = dir
        s.enter = 0f
        apply(v, s)
        v.setLayerType(View.LAYER_TYPE_HARDWARE, null)                  // fade the card as one bitmap: cheap and smooth
        val a = ValueAnimator.ofFloat(0f, 1f)
        a.duration = 340L
        a.interpolator = ease
        a.addUpdateListener {
            if (s.anim !== it) return@addUpdateListener
            s.enter = it.animatedValue as Float
            apply(v, s)
        }
        a.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                if (s.anim !== animation) return
                s.anim = null
                s.enter = 1f
                apply(v, s)
                if (v.layerType != View.LAYER_TYPE_NONE) v.setLayerType(View.LAYER_TYPE_NONE, null)
            }
        })
        s.anim = a
        a.start()
    }

    /** Edge fade-out: how far each card is still inside the list decides its alpha / scale. */
    private fun edges() {
        val h = rv.height
        if (h <= 0) return
        for (i in 0 until rv.childCount) {
            val v = rv.getChildAt(i)
            if (Anim.isBusy(v)) continue
            val s = st(v)
            val ch = v.height.coerceAtLeast(1).toFloat()
            // layout positions (not translated ones), so the effect never feeds back into itself
            val inTop = (v.bottom / ch).coerceIn(0f, 1f)               // 1 = fully below the top edge
            val inBottom = ((h - v.top) / ch).coerceIn(0f, 1f)         // 1 = fully above the bottom edge
            s.edge = edgeEase.getInterpolation(minOf(inTop, inBottom))
            apply(v, s)
        }
    }

    private fun apply(v: View, s: St) {
        val e = s.edge
        val n = s.enter
        v.alpha = (0.12f + 0.88f * e) * n
        val sc = (0.92f + 0.08f * e) * (0.94f + 0.06f * n)
        v.scaleX = sc
        v.scaleY = sc
        v.translationY = (1f - n) * s.from * enterDy
    }

    private fun animatorsOn(): Boolean = try {
        Settings.Global.getFloat(ctx.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f
    } catch (e: Exception) { true }
}
