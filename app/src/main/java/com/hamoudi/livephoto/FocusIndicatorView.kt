package com.hamoudi.livephoto

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import android.view.animation.DecelerateInterpolator
import androidx.core.content.ContextCompat

/**
 * Draws an animated focus indicator at the tapped preview point.
 */
class FocusIndicatorView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private val strokeWidth = 2.5f * density
    private val coral = ContextCompat.getColor(context, R.color.coral)
    private val mint = ContextCompat.getColor(context, R.color.mint)
    private val cream = ContextCompat.getColor(context, R.color.cream)

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = strokeWidth
        color = coral
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = cream
    }
    private val rect = RectF()

    private var ringColor = coral
    private var ringAlpha = 255
    private var resolved = false
    private var animGeneration = 0
    private var fadeAnimator: ValueAnimator? = null

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    /** Places the indicator at preview coordinates [x], [y] and animates in. */
    fun showAt(x: Float, y: Float) {
        cancel()
        val w = if (width > 0) width.toFloat() else 76f * density
        val h = if (height > 0) height.toFloat() else 76f * density
        translationX = x - w / 2f
        translationY = y - h / 2f
        ringColor = coral
        ringAlpha = 255
        resolved = false
        showNow()
        alpha = 1f
        scaleX = 1.32f
        scaleY = 1.32f
        animate()
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(210)
            .setInterpolator(DecelerateInterpolator())
            .start()
        val token = animGeneration
        postDelayed({
            if (token == animGeneration && !resolved) resolveInternal(false, timedOut = true)
        }, FOCUS_TIMEOUT_MS)
    }

    /** Shows the focus result. A success turns the ring mint, then fades. */
    fun resolve(success: Boolean) {
        if (visibility != VISIBLE) return
        if (resolved) return
        resolveInternal(success, timedOut = false)
    }

    fun cancel() {
        animGeneration++
        resolveAnimator?.cancel()
        resolveAnimator = null
        fadeAnimator?.cancel()
        fadeAnimator = null
        animate().cancel()
        removeCallbacks(timeoutRunnable)
        alpha = 0f
        visibility = GONE
    }

    private var resolveAnimator: ValueAnimator? = null

    private val timeoutRunnable = Runnable {
        if (!resolved) resolveInternal(false, timedOut = true)
    }

    private fun resolveInternal(success: Boolean, timedOut: Boolean) {
        resolved = true
        val token = animGeneration
        if (visibility != VISIBLE) return
        ringColor = if (success) mint else coral
        invalidate()
        if (success) {
            val anim = ValueAnimator.ofFloat(1f, 1.07f, 1f).apply {
                duration = 220
                addUpdateListener {
                    val v = it.animatedValue as Float
                    scaleX = v
                    scaleY = v
                }
                start()
            }
            resolveAnimator = anim
            postDelayed({
                if (token == animGeneration) fadeOut(if (timedOut) 120L else 450L)
            }, if (timedOut) 0L else 620L)
        } else {
            fadeOut(if (timedOut) 120L else 160L)
        }
    }

    private fun fadeOut(delayMs: Long) {
        val token = animGeneration
        if (delayMs > 0L) {
            postDelayed({
                if (token == animGeneration) startFade()
            }, delayMs)
        } else {
            startFade()
        }
    }

    private fun startFade() {
        fadeAnimator?.cancel()
        val startAlpha = alpha
        fadeAnimator = ValueAnimator.ofFloat(startAlpha, 0f).apply {
            duration = 260
            addUpdateListener {
                alpha = it.animatedValue as Float
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (!resolved) return
                    visibility = GONE
                    alpha = 0f
                }
            })
            start()
        }
    }

    private fun showNow() {
        if (visibility != VISIBLE) visibility = VISIBLE
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val cx = w / 2f
        val cy = h / 2f
        val inset = 8f * density
        val radius = (minOf(w, h) / 2f - inset).coerceAtLeast(1f)
        rect.set(cx - radius, cy - radius, cx + radius, cy + radius)

        paint.color = ringColor
        paint.alpha = ringAlpha
        // Four rounded arcs with gaps on the diagonals.
        val startAngles = floatArrayOf(-27f, 63f, 153f, 243f)
        for (angle in startAngles) {
            canvas.drawArc(rect, angle, 54f, false, paint)
        }
        // Small center dot.
        dotPaint.color = ringColor
        dotPaint.alpha = (ringAlpha * 0.9f).toInt()
        canvas.drawCircle(cx, cy, 2.2f * density, dotPaint)
    }

    private companion object {
        const val FOCUS_TIMEOUT_MS = 5_500L
    }
}
