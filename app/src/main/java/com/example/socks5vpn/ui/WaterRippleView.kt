package com.example.socks5vpn.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import android.view.animation.DecelerateInterpolator
import kotlin.math.min

/**
 * Lightweight concentric water-ripple view triggered only on ON/OFF taps.
 * Draws zero frames when idle so there is no ongoing CPU or battery cost.
 */
class WaterRippleView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private data class Ripple(
        val animator: ValueAnimator,
        var progress: Float = 0f,
        val expanding: Boolean = true,
        val baseColor: Int = COLOR_CYAN
    )

    private val ripples = mutableListOf<Ripple>()
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val interpolator = DecelerateInterpolator(1.6f)

    fun triggerOn() {
        clearRipples()
        val count = 3
        val staggerMs = 200L
        for (i in 0 until count) {
            launchRipple(
                expanding = true,
                color = COLOR_CYAN,
                durationMs = 1350L + i * 120L,
                delayMs = i * staggerMs
            )
        }
    }

    fun triggerOff() {
        clearRipples()
        val count = 2
        val staggerMs = 160L
        for (i in 0 until count) {
            launchRipple(
                expanding = false,
                color = COLOR_MUTED,
                durationMs = 950L,
                delayMs = i * staggerMs
            )
        }
    }

    private fun launchRipple(expanding: Boolean, color: Int, durationMs: Long, delayMs: Long) {
        lateinit var ripple: Ripple
        val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            startDelay = delayMs
            interpolator = this@WaterRippleView.interpolator
            addUpdateListener { anim ->
                ripple.progress = anim.animatedValue as Float
                invalidate()
            }
        }
        ripple = Ripple(animator = animator, expanding = expanding, baseColor = color)
        animator.addListener(object : android.animation.AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: android.animation.Animator) {
                ripples.remove(ripple)
                if (ripples.isEmpty()) {
                    visibility = INVISIBLE
                }
                invalidate()
            }
        })
        ripples += ripple
        visibility = VISIBLE
        animator.start()
    }

    fun clearRipples() {
        val copy = ripples.toList()
        ripples.clear()
        copy.forEach { it.animator.cancel() }
        visibility = INVISIBLE
        invalidate()
    }

    override fun onDetachedFromWindow() {
        clearRipples()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (ripples.isEmpty()) return

        val cx = width / 2f
        val cy = height / 2f
        val maxR = min(cx, cy) - strokePaint.strokeWidth
        val innerR = maxR * 0.62f

        for (ripple in ripples) {
            val p = ripple.progress
            if (p <= 0f || p >= 1f) continue

            val radius = if (ripple.expanding) {
                innerR + (maxR - innerR) * p
            } else {
                maxR * 0.96f - (maxR * 0.96f - innerR * 0.88f) * p
            }

            // Soft sinusoidal fade-in and gentle tail fade-out
            val envelope = if (p < 0.2f) (p / 0.2f) else ((1f - p) / 0.8f)
            val strokeAlpha = (envelope * (if (ripple.expanding) 145f else 95f)).toInt().coerceIn(0, 255)
            val fillAlpha = (envelope * (if (ripple.expanding) 34f else 20f)).toInt().coerceIn(0, 255)

            fillPaint.color = (ripple.baseColor and 0x00FFFFFF) or (fillAlpha shl 24)
            canvas.drawCircle(cx, cy, radius, fillPaint)

            strokePaint.color = (ripple.baseColor and 0x00FFFFFF) or (strokeAlpha shl 24)
            strokePaint.strokeWidth = (if (ripple.expanding) 4.5f else 3.2f) * (1f - p * 0.55f)
            canvas.drawCircle(cx, cy, radius, strokePaint)
        }
    }

    companion object {
        private const val COLOR_CYAN = 0x0000E5FF
        private const val COLOR_MUTED = 0x009BB4C9
    }
}
