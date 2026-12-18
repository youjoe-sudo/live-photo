package com.hamoudi.livephoto

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator

class ShutterButton @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private fun dp(value: Float) = value * density

    private val cream = Color.parseColor("#F5F0E6")
    private val coral = Color.parseColor("#FF5B35")

    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.75f)
        color = cream
        alpha = 90
    }

    private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(4f)
        strokeCap = Paint.Cap.ROUND
        color = coral
    }

    private val innerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val arcRect = RectF()
    private var progress = 0f
    private var capturing = false

    init {
        isClickable = true
        isFocusable = true
        setLayerType(LAYER_TYPE_HARDWARE, null)
    }

    fun setProgress(value: Float) {
        val clamped = value.coerceIn(0f, 1f)
        if (progress != clamped) {
            progress = clamped
            invalidate()
        }
    }

    fun setCapturing(value: Boolean) {
        if (capturing != value) {
            capturing = value
            invalidate()
        }
    }

    override fun setEnabled(enabled: Boolean) {
        if (isEnabled != enabled) {
            super.setEnabled(enabled)
            if (!enabled) animate().cancel()
            animate().scaleX(if (enabled) 1f else 0.94f)
                .scaleY(if (enabled) 1f else 0.94f)
                .setDuration(120)
                .start()
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val outerRadius = minOf(cx, cy) - dp(6f)
        val innerRadius = outerRadius * 0.67f
        val enabledAlpha = if (isEnabled) 1f else 0.35f

        ringPaint.alpha = (90 * enabledAlpha).toInt()
        canvas.drawCircle(cx, cy, outerRadius, ringPaint)

        if (progress > 0.001f) {
            progressPaint.alpha = (255 * (if (isEnabled) 1f else 0.5f)).toInt()
            val arcRadius = outerRadius
            arcRect.set(cx - arcRadius, cy - arcRadius, cx + arcRadius, cy + arcRadius)
            canvas.drawArc(arcRect, -90f, 360f * progress, false, progressPaint)
        }

        innerPaint.color = if (capturing) coral else cream
        innerPaint.alpha = (255 * enabledAlpha).toInt()
        if (capturing) {
            val half = innerRadius * 0.52f
            val corner = dp(7f)
            canvas.drawRoundRect(
                cx - half, cy - half, cx + half, cy + half,
                corner, corner, innerPaint
            )
        } else {
            canvas.drawCircle(cx, cy, innerRadius * 0.96f, innerPaint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                animate().scaleX(0.9f).scaleY(0.9f).setDuration(70)
                    .setInterpolator(DecelerateInterpolator()).start()
                return true
            }
            MotionEvent.ACTION_UP -> {
                bounceBack()
                if (isPointInside(event.x, event.y)) performClick()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                bounceBack()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun bounceBack() {
        val target = if (isEnabled) 1f else 0.94f
        val animator = ValueAnimator.ofFloat(scaleX, target)
        animator.duration = 140
        animator.interpolator = DecelerateInterpolator()
        animator.addUpdateListener {
            val v = it.animatedValue as Float
            scaleX = v
            scaleY = v
        }
        animator.start()
    }

    private fun isPointInside(x: Float, y: Float): Boolean {
        val cx = width / 2f
        val cy = height / 2f
        val dx = x - cx
        val dy = y - cy
        val radius = minOf(cx, cy)
        return dx * dx + dy * dy <= radius * radius
    }
}
