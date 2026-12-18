package com.hamoudi.livephoto

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import androidx.core.content.ContextCompat
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Vertical exposure compensation control. Dragging up increases exposure and
 * dragging down decreases it. The value maps directly to CameraX exposure
 * compensation indices, so it can never leave the camera's supported range.
 */
class ExposureSliderView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var onExposureChanged: ((Int) -> Unit)? = null
    var onInteraction: (() -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val cream = ContextCompat.getColor(context, R.color.cream)
    private val creamMuted = ContextCompat.getColor(context, R.color.cream_muted)
    private val coral = ContextCompat.getColor(context, R.color.coral)

    private val panelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xB314171A.toInt()
    }
    private val panelStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
        color = 0x33FFFFFF
    }
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4f * density
        strokeCap = Paint.Cap.ROUND
        color = 0x55FFFFFF
    }
    private val activePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4f * density
        strokeCap = Paint.Cap.ROUND
        color = coral
    }
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        strokeCap = Paint.Cap.ROUND
        color = 0x99FFFFFF.toInt()
    }
    private val thumbOuter = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = coral
    }
    private val thumbInner = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = cream
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = cream
        textAlign = Paint.Align.CENTER
        textSize = 10f * resources.displayMetrics.scaledDensity
        typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
    }
    private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = creamMuted
        textAlign = Paint.Align.CENTER
        textSize = 8f * resources.displayMetrics.scaledDensity
        typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL)
    }

    private val panelRect = RectF()
    private val labelRect = RectF()
    private val thumbRect = RectF()

    private var minIndex = 0
    private var maxIndex = 0
    private var stepEv = 0f
    private var currentIndex = 0
    private var dragging = false

    private val span: Int get() = (maxIndex - minIndex).coerceAtLeast(0)
    val isAdjustable: Boolean get() = span > 0

    init {
        isClickable = true
        isFocusable = true
    }

    fun configure(minIndex: Int, maxIndex: Int, stepEv: Float, index: Int) {
        this.minIndex = minIndex
        this.maxIndex = maxIndex.coerceAtLeast(minIndex)
        this.stepEv = stepEv
        this.currentIndex = index.coerceIn(this.minIndex, this.maxIndex)
        updateContentDescription()
        invalidate()
    }

    fun setExposureIndex(index: Int) {
        val clamped = if (isAdjustable) index.coerceIn(minIndex, maxIndex) else minIndex
        if (clamped == currentIndex) return
        currentIndex = clamped
        updateContentDescription()
        invalidate()
    }

    private val trackTop: Float get() = 34f * density
    private val trackBottom: Float get() = height - 18f * density
    private val trackX: Float get() = width / 2f

    private fun thumbY(index: Int): Float {
        if (span == 0) return (trackTop + trackBottom) / 2f
        val fraction = (index - minIndex).toFloat() / span.toFloat()
        return trackBottom - fraction * (trackBottom - trackTop)
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val panelHalf = 20f * density
        val cx = w / 2f
        panelRect.set(cx - panelHalf, 0f, cx + panelHalf, h)
        val radius = 20f * density
        canvas.drawRoundRect(panelRect, radius, radius, panelPaint)
        canvas.drawRoundRect(panelRect, radius, radius, panelStrokePaint)

        canvas.drawText(evLabel(), cx, 19f * density, labelPaint)

        val top = trackTop
        val bottom = trackBottom
        canvas.drawLine(cx, top, cx, bottom, trackPaint)

        val zeroY = thumbY(0.coerceIn(minIndex, maxIndex))
        val valueY = thumbY(currentIndex)
        // Zero marker.
        canvas.drawLine(cx - 7f * density, zeroY, cx + 7f * density, zeroY, tickPaint)
        // Active range from zero to the current value.
        if (abs(valueY - zeroY) > 0.5f) {
            canvas.drawLine(cx, zeroY, cx, valueY, activePaint)
        }
        // Tick marks at the ends.
        canvas.drawLine(cx - 3f * density, top, cx + 3f * density, top, tickPaint)
        canvas.drawLine(cx - 3f * density, bottom, cx + 3f * density, bottom, tickPaint)

        val r = 9f * density
        canvas.drawCircle(cx, valueY, r, thumbOuter)
        canvas.drawCircle(cx, valueY, r - 4f * density, thumbInner)

        // Small up/down hints.
        canvas.drawText("+", cx, bottom + 11f * density, hintPaint.coerceTextSize(9f))
    }

    private fun Paint.coerceTextSize(sp: Float): Paint = apply {
        textSize = sp * resources.displayMetrics.scaledDensity
    }

    private fun evLabel(): String {
        val ev = currentIndex * stepEv
        return if (abs(ev) < 0.05f) {
            "0.0"
        } else {
            String.format(Locale.US, "%+.1f", ev)
        }
    }

    private fun updateContentDescription() {
        contentDescription = context.getString(R.string.cd_exposure_value, evLabel())
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled || !isAdjustable) {
            return super.onTouchEvent(event)
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                dragging = true
                isPressed = true
                applyTouch(event.y)
                onInteraction?.invoke()
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (!dragging) return super.onTouchEvent(event)
                applyTouch(event.y)
                return true
            }

            MotionEvent.ACTION_UP -> {
                if (!dragging) return super.onTouchEvent(event)
                dragging = false
                isPressed = false
                applyTouch(event.y)
                parent?.requestDisallowInterceptTouchEvent(false)
                performClick()
                onInteraction?.invoke()
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                dragging = false
                isPressed = false
                parent?.requestDisallowInterceptTouchEvent(false)
                onInteraction?.invoke()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun applyTouch(y: Float) {
        if (span <= 0) return
        val top = trackTop
        val bottom = trackBottom
        val fraction = 1f - ((y - top) / (bottom - top)).coerceIn(0f, 1f)
        val index = minIndex + (fraction * span).roundToInt()
        if (index != currentIndex) {
            currentIndex = index
            updateContentDescription()
            invalidate()
            onExposureChanged?.invoke(index)
        }
    }
}
