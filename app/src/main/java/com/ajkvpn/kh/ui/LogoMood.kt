package com.ajkvpn.kh.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.AnimatorSet
import android.animation.Keyframe
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.drawable.AnimationDrawable
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.ImageView

/**
 * Header logo mood.
 *
 *  - [angry]  (VPN failed to connect): the eye-glow loop stops on the eyes-open frame, the picture turns red
 *    (smooth 300 ms tint), the logo shakes like an anime "grr", a red ring glows and an anime anger mark pops in
 *    at the top-right corner and keeps throbbing until the state changes.
 *  - [normal] (idle / connecting / connected): everything fades back and the simple eye-glow loop runs again.
 */
class LogoMood(
    private val box: View,
    private val img: ImageView,
    private val ring: View,
    private val mark: View
) {
    private val ctx = box.context
    private var isAngry = false
    private var tint = 0f                                   // 0 = normal colours, 1 = full red
    private var tintAnim: ValueAnimator? = null
    private var loop: AnimatorSet? = null
    private var shake: Animator? = null

    private val anim get() = img.drawable as? AnimationDrawable

    fun angry(animate: Boolean = true) {
        if (isAngry) return
        isAngry = true
        anim?.let { it.stop(); it.selectDrawable(8) }       // eyes open, staring
        fadeTint(1f, animate)

        ring.visibility = View.VISIBLE
        mark.visibility = View.VISIBLE
        if (!animate) { ring.alpha = 1f; mark.alpha = 1f; mark.scaleX = 1f; mark.scaleY = 1f; return }

        // shake: quick left-right "grr", fading out
        val d = ctx.dp(4)
        val kf = floatArrayOf(0f, -d, d, -d * 0.8f, d * 0.8f, -d * 0.5f, d * 0.5f, -d * 0.2f, 0f)
        val keys = kf.mapIndexed { i, v -> Keyframe.ofFloat(i / (kf.size - 1f), v) }.toTypedArray()
        shake?.cancel()
        shake = ObjectAnimator.ofPropertyValuesHolder(box, PropertyValuesHolder.ofKeyframe(View.TRANSLATION_X, *keys)).apply {
            duration = 520
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) { box.translationX = 0f }
            })
            start()
        }

        // anger mark pops in with a bounce, then the throb loop starts
        mark.animate().cancel()
        mark.alpha = 0f
        mark.scaleX = 0.2f
        mark.scaleY = 0.2f
        mark.rotation = -25f
        mark.animate().alpha(1f).scaleX(1f).scaleY(1f).rotation(0f)
            .setStartDelay(120).setDuration(380).setInterpolator(OvershootInterpolator(3f))
            .withEndAction { if (isAngry) startLoop() }
            .start()
        ring.animate().cancel()
        ring.animate().alpha(1f).setStartDelay(0).setDuration(260).start()
    }

    fun normal(animate: Boolean = true) {
        if (!isAngry) return
        isAngry = false
        stopLoop()
        shake?.cancel(); shake = null
        box.translationX = 0f
        fadeTint(0f, animate)
        mark.animate().cancel()
        ring.animate().cancel()
        if (animate) {
            mark.animate().alpha(0f).scaleX(0.4f).scaleY(0.4f).setStartDelay(0).setDuration(220)
                .setInterpolator(DecelerateInterpolator())
                .withEndAction { if (!isAngry) mark.visibility = View.GONE }.start()
            ring.animate().alpha(0f).setStartDelay(0).setDuration(260)
                .withEndAction { if (!isAngry) ring.visibility = View.GONE }.start()
        } else {
            mark.alpha = 0f; mark.visibility = View.GONE
            ring.alpha = 0f; ring.visibility = View.GONE
        }
        anim?.let { if (!it.isRunning) it.start() }
    }

    /** Screen went to the background: stop the endless throb (it restarts on [resume]). */
    fun pause() = stopLoop()

    fun resume() { if (isAngry) { anim?.let { it.stop(); it.selectDrawable(8) }; startLoop() } }

    val angryNow get() = isAngry

    private fun startLoop() {
        stopLoop()
        val sx = ObjectAnimator.ofFloat(mark, View.SCALE_X, 1f, 1.22f)
        val sy = ObjectAnimator.ofFloat(mark, View.SCALE_Y, 1f, 1.22f)
        val ra = ObjectAnimator.ofFloat(ring, View.ALPHA, 1f, 0.45f)
        for (a in listOf(sx, sy, ra)) {
            a.repeatCount = ValueAnimator.INFINITE
            a.repeatMode = ValueAnimator.REVERSE
        }
        loop = AnimatorSet().apply {
            playTogether(sx, sy, ra)
            duration = 420
            interpolator = AccelerateDecelerateInterpolator()
            start()
        }
    }

    private fun stopLoop() {
        loop?.cancel()
        loop = null
        mark.scaleX = 1f
        mark.scaleY = 1f
    }

    private fun fadeTint(to: Float, animate: Boolean) {
        tintAnim?.cancel()
        if (!animate) { setTint(to); return }
        tintAnim = ValueAnimator.ofFloat(tint, to).apply {
            duration = 300
            addUpdateListener { setTint(it.animatedValue as Float) }
            start()
        }
    }

    /** Blends the logo from its own colours (t = 0) into a deep angry red (t = 1), keeping all the detail. */
    private fun setTint(t: Float) {
        tint = t
        if (t <= 0f) { img.colorFilter = null; return }
        val red = floatArrayOf(
            0.50f, 0.55f, 0.45f, 0f, 40f,
            0.05f, 0.10f, 0.08f, 0f, 0f,
            0.06f, 0.10f, 0.10f, 0f, 0f,
            0f, 0f, 0f, 1f, 0f
        )
        val id = ColorMatrix().array
        val m = FloatArray(20) { i -> id[i] + (red[i] - id[i]) * t }
        img.colorFilter = ColorMatrixColorFilter(m)
    }
}
