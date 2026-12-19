package com.ajkvpn.kh.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.Keyframe
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.view.animation.PathInterpolator
import androidx.recyclerview.widget.RecyclerView
import java.util.WeakHashMap

/** Shared motion: the "waterfall" cascade and the ripple that runs through the list when a card is picked. */
object Anim {
    private val fall = PathInterpolator(0.2f, 0.9f, 0.3f, 1f)
    private val running = WeakHashMap<View, Animator>()
    private val gens = WeakHashMap<View, Int>()
    private val main = Handler(Looper.getMainLooper())
    private var generation = 0
    private val busyUntil = WeakHashMap<View, Long>()

    /** True while a waterfall / ripple owns [v]: the scroll fade ([ScrollMotion]) then leaves the card alone. */
    fun isBusy(v: View): Boolean =
        running.containsKey(v) || (busyUntil[v]?.let { SystemClock.uptimeMillis() < it } ?: false)

    /**
     * Waterfall: each view drops in from [dy] above (and [dx] to the side), fading and scaling up,
     * one after the other. Delays are capped at 14 steps so a long list never makes you wait.
     */
    fun waterfall(
        views: List<View>,
        startDelay: Long = 0L,
        step: Long = 50L,
        dy: Float = 0f,
        dx: Float = 0f,
        duration: Long = 450L,
        fromScale: Float = 0.95f
    ) {
        if (views.isEmpty()) return
        val gen = ++generation
        views.forEachIndexed { i, v ->
            running.remove(v)?.cancel()
            v.animate().cancel()
            gens[v] = gen
            busyUntil[v] = SystemClock.uptimeMillis() + startDelay + minOf(i, 14) * step + duration + 50L
            v.alpha = 0f
            v.translationY = -dy
            v.scaleX = fromScale
            v.scaleY = fromScale
            v.translationX = dx
            v.animate().alpha(1f).translationY(0f).translationX(0f).scaleX(1f).scaleY(1f)
                .setStartDelay(startDelay + minOf(i, 14) * step)
                .setDuration(duration)
                .setInterpolator(fall)
                .setListener(object : AnimatorListenerAdapter() {
                    // a cancelled or recycled row must never stay half-faded: always land on the final state
                    override fun onAnimationCancel(animation: Animator) = settle(v)
                    override fun onAnimationEnd(animation: Animator) {
                        settle(v)
                        v.animate().setListener(null)
                    }
                })
                .start()
        }
        // safety net: once the cascade should be over, every row of this run is forced visible
        val total = startDelay + minOf(views.size - 1, 14) * step + duration + 150L
        main.postDelayed({
            for (v in views) if (gens[v] == gen) settle(v)
        }, total)
    }

    private fun settle(v: View) {
        v.alpha = 1f
        v.translationX = 0f
        v.translationY = 0f
        v.scaleX = 1f
        v.scaleY = 1f
    }

    /**
     * Ripple: the picked card [center] pulses and every other visible card dips and springs back,
     * one after another, the further away the later (like a drop landing in water).
     */
    fun wave(rv: RecyclerView, center: Int, amp: Float) {
        for (i in 0 until rv.childCount) {
            val v = rv.getChildAt(i)
            val pos = rv.getChildAdapterPosition(v)
            if (pos == RecyclerView.NO_POSITION || v.alpha < 1f) continue
            val d = Math.abs(pos - center)
            if (d > 8) continue
            running.remove(v)?.cancel()

            val an: ObjectAnimator
            if (d == 0) {
                val s0 = Keyframe.ofFloat(0f, 1f)
                val s1 = Keyframe.ofFloat(0.25f, 0.965f).apply { interpolator = DecelerateInterpolator() }
                val s2 = Keyframe.ofFloat(1f, 1f).apply { interpolator = OvershootInterpolator(3f) }
                val t0 = Keyframe.ofFloat(0f, 1f)
                val t1 = Keyframe.ofFloat(0.25f, 0.965f).apply { interpolator = DecelerateInterpolator() }
                val t2 = Keyframe.ofFloat(1f, 1f).apply { interpolator = OvershootInterpolator(3f) }
                an = ObjectAnimator.ofPropertyValuesHolder(
                    v,
                    PropertyValuesHolder.ofKeyframe(View.SCALE_X, s0, s1, s2),
                    PropertyValuesHolder.ofKeyframe(View.SCALE_Y, t0, t1, t2)
                )
                an.duration = 460
            } else {
                val a = amp * (1f - d * 0.09f)
                val k0 = Keyframe.ofFloat(0f, 0f)
                val k1 = Keyframe.ofFloat(0.3f, a).apply { interpolator = DecelerateInterpolator() }
                val k2 = Keyframe.ofFloat(1f, 0f).apply { interpolator = OvershootInterpolator(2.6f) }
                an = ObjectAnimator.ofPropertyValuesHolder(v, PropertyValuesHolder.ofKeyframe(View.TRANSLATION_Y, k0, k1, k2))
                an.startDelay = d * 40L
                an.duration = 560
            }
            an.addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) {
                    v.translationY = 0f
                    v.scaleX = 1f
                    v.scaleY = 1f
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (running[v] === animation) running.remove(v)
                }
            })
            running[v] = an
            an.start()
        }
    }

    /**
     * Select flow: a smooth waterfall runs card by card from the previously selected card [from] to the newly
     * picked one [to] (e.g. SG -> VN): every card on the way dips and springs back in turn, the target pulses last,
     * then a short ripple settles the neighbours behind it. The whole run takes ~0.4 s however far the cards are.
     */
    fun flow(rv: RecyclerView, from: Int, to: Int, amp: Float) {
        if (from < 0 || from == to) { wave(rv, to, amp); return }
        val dir = if (to > from) 1 else -1
        val n = Math.abs(to - from)
        val step = (400L / n).coerceIn(22L, 70L)
        for (i in 0 until rv.childCount) {
            val v = rv.getChildAt(i)
            val pos = rv.getChildAdapterPosition(v)
            if (pos == RecyclerView.NO_POSITION || v.alpha < 1f) continue
            val k = (pos - from) * dir                  // 0 at the old card ... n at the new one
            val onPath = k in 0..n
            val tail = if (onPath) 0 else Math.abs(pos - to)
            if (!onPath && tail > 4) continue
            running.remove(v)?.cancel()

            val an: ObjectAnimator
            val delay: Long
            if (onPath && k == n) {
                // the picked card: press in, spring out
                an = ObjectAnimator.ofPropertyValuesHolder(
                    v,
                    PropertyValuesHolder.ofKeyframe(View.SCALE_X, Keyframe.ofFloat(0f, 1f),
                        Keyframe.ofFloat(0.25f, 0.96f).apply { interpolator = DecelerateInterpolator() },
                        Keyframe.ofFloat(1f, 1f).apply { interpolator = OvershootInterpolator(3f) }),
                    PropertyValuesHolder.ofKeyframe(View.SCALE_Y, Keyframe.ofFloat(0f, 1f),
                        Keyframe.ofFloat(0.25f, 0.96f).apply { interpolator = DecelerateInterpolator() },
                        Keyframe.ofFloat(1f, 1f).apply { interpolator = OvershootInterpolator(3f) })
                )
                an.duration = 520
                delay = k * step
            } else if (onPath) {
                // cards on the way: a soft push in the direction of travel, one after the other
                val a = dir * amp * 0.8f
                an = ObjectAnimator.ofPropertyValuesHolder(
                    v,
                    PropertyValuesHolder.ofKeyframe(View.TRANSLATION_Y, Keyframe.ofFloat(0f, 0f),
                        Keyframe.ofFloat(0.3f, a).apply { interpolator = DecelerateInterpolator() },
                        Keyframe.ofFloat(1f, 0f).apply { interpolator = OvershootInterpolator(1.8f) }),
                    PropertyValuesHolder.ofKeyframe(View.SCALE_X, Keyframe.ofFloat(0f, 1f),
                        Keyframe.ofFloat(0.3f, 0.975f).apply { interpolator = DecelerateInterpolator() },
                        Keyframe.ofFloat(1f, 1f).apply { interpolator = DecelerateInterpolator() }),
                    PropertyValuesHolder.ofKeyframe(View.SCALE_Y, Keyframe.ofFloat(0f, 1f),
                        Keyframe.ofFloat(0.3f, 0.975f).apply { interpolator = DecelerateInterpolator() },
                        Keyframe.ofFloat(1f, 1f).apply { interpolator = DecelerateInterpolator() })
                )
                an.duration = 460
                delay = k * step
            } else {
                // cards just past the target: the wave keeps rolling and fades out
                val a = dir * amp * (1f - tail * 0.2f)
                an = ObjectAnimator.ofPropertyValuesHolder(
                    v,
                    PropertyValuesHolder.ofKeyframe(View.TRANSLATION_Y, Keyframe.ofFloat(0f, 0f),
                        Keyframe.ofFloat(0.3f, a).apply { interpolator = DecelerateInterpolator() },
                        Keyframe.ofFloat(1f, 0f).apply { interpolator = OvershootInterpolator(2f) })
                )
                an.duration = 520
                delay = n * step + tail * 45L
            }
            an.startDelay = delay
            an.addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) {
                    v.translationY = 0f
                    v.scaleX = 1f
                    v.scaleY = 1f
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (running[v] === animation) running.remove(v)
                }
            })
            running[v] = an
            an.start()
        }
    }
}
