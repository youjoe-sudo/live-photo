package com.hamoudi.livephoto

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.max

class FilmstripView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private fun dp(value: Float) = value * density

    private var frames: List<Bitmap?> = emptyList()
    private var progress = 0f
    private var onScrubListener: ((Float) -> Unit)? = null

    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val placeholderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#22FFFFFF")
        style = Paint.Style.FILL
    }
    private val dimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#99000000")
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF5B35")
        style = Paint.Style.STROKE
        strokeWidth = dp(2.5f)
    }
    private val playheadPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F5F0E6")
        style = Paint.Style.STROKE
        strokeWidth = dp(2.5f)
        strokeCap = Paint.Cap.ROUND
    }
    private val playheadShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#99000000")
        style = Paint.Style.STROKE
        strokeWidth = dp(4.5f)
        strokeCap = Paint.Cap.ROUND
    }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#66000000")
        style = Paint.Style.FILL
    }

    private val cellRect = RectF()
    private val clipPath = Path()
    private val srcRect = Rect()
    private val dstRect = RectF()
    private val shadowRect = RectF()
    private val radius = dp(10f)
    private val gap = dp(4f)

    fun setFrames(value: List<Bitmap?>) {
        frames = value
        invalidate()
    }

    fun setProgress(value: Float) {
        val clamped = value.coerceIn(0f, 1f)
        if (progress != clamped) {
            progress = clamped
            invalidate()
        }
    }

    fun setOnScrubListener(listener: ((Float) -> Unit)?) {
        onScrubListener = listener
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val count = frames.size
        if (count == 0 || width == 0) return

        val contentWidth = width.toFloat()
        val cellWidth = (contentWidth - gap * (count - 1)) / count
        val cellHeight = height.toFloat()
        val selected = (progress * count).toInt().coerceIn(0, count - 1)

        for (i in 0 until count) {
            val left = i * (cellWidth + gap)
            cellRect.set(left, 0f, left + cellWidth, cellHeight)

            if (i == selected) {
                shadowRect.set(cellRect)
                shadowRect.inset(-dp(2f), -dp(2f))
                canvas.drawRoundRect(shadowRect, radius + dp(2f), radius + dp(2f), shadowPaint)
            }

            clipPath.reset()
            clipPath.addRoundRect(cellRect, radius, radius, Path.Direction.CW)
            canvas.save()
            canvas.clipPath(clipPath)
            canvas.drawRect(cellRect, placeholderPaint)

            val bitmap = frames[i]
            if (bitmap != null && !bitmap.isRecycled) {
                drawCenterCrop(canvas, bitmap, cellRect)
            }
            if (i != selected) {
                canvas.drawRect(cellRect, dimPaint)
            }
            canvas.restore()

            if (i == selected) {
                cellRect.inset(dp(1.25f), dp(1.25f))
                canvas.drawRoundRect(cellRect, radius - dp(1f), radius - dp(1f), borderPaint)
            }
        }

        val x = (progress * (width - 1)).coerceIn(dp(2f), width - dp(2f))
        val top = dp(5f)
        val bottom = height - dp(5f)
        canvas.drawLine(x, top, x, bottom, playheadShadowPaint)
        canvas.drawLine(x, top, x, bottom, playheadPaint)
    }

    private fun drawCenterCrop(canvas: Canvas, bitmap: Bitmap, rect: RectF) {
        val bw = bitmap.width.toFloat()
        val bh = bitmap.height.toFloat()
        if (bw <= 0f || bh <= 0f) return
        val scale = max(rect.width() / bw, rect.height() / bh)
        val srcW = (rect.width() / scale).coerceAtMost(bw)
        val srcH = (rect.height() / scale).coerceAtMost(bh)
        val srcLeft = ((bw - srcW) / 2f).toInt().coerceAtLeast(0)
        val srcTop = ((bh - srcH) / 2f).toInt().coerceAtLeast(0)
        srcRect.set(srcLeft, srcTop, srcLeft + srcW.toInt(), srcTop + srcH.toInt())
        dstRect.set(rect)
        canvas.drawBitmap(bitmap, srcRect, dstRect, bitmapPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (frames.isEmpty()) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                isPressed = true
                updateFromX(event.x)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                updateFromX(event.x)
                return true
            }
            MotionEvent.ACTION_UP -> {
                updateFromX(event.x)
                isPressed = false
                performClick()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                isPressed = false
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun updateFromX(x: Float) {
        val value = if (width <= 1) 0f else (x / (width - 1)).coerceIn(0f, 1f)
        progress = value
        invalidate()
        onScrubListener?.invoke(value)
    }
}
