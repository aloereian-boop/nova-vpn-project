package com.mitarsom.vpn.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.Interpolator
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

class WheelView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyle: Int = 0
) : View(context, attrs, defStyle) {

    data class Slice(val label: String, val emoji: String)

    private val discRect = RectF()
    private val pointerPath = Path()
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
    }
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2f)
    }
    private val innerRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(5f)
    }
    private val pointerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val pointerStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.5f)
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFF4F8FF.toInt()
        textAlign = Paint.Align.CENTER
        typeface = android.graphics.Typeface.DEFAULT_BOLD
    }
    private val emojiPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
    }

    private var slices: List<Slice> = emptyList()
    private var fillA = 0xFF182C4E.toInt()
    private var fillB = 0xFF13233F.toInt()
    private var dividerColor = 0xFF3D5A8A.toInt()
    private var rimColor = 0xFF3D5A8A.toInt()
    private var labelTextColor = 0xFFF4F8FF.toInt()
    private var pointerColor = 0xFF4DD6FF.toInt()
    private var hubRingColor = 0xFF4DD6FF.toInt()

    var rotationDeg = 0f
        set(value) {
            field = value % 360f
            invalidate()
        }

    private var animating = false
    private var animStart = 0L
    private var animDuration = 1L
    private var fromDeg = 0f
    private var toDeg = 0f
    private var easing: Interpolator = DecelerateInterpolator(1.8f)
    private var endCb: (() -> Unit)? = null

    private val frameCb = object : Runnable {
        override fun run() {
            if (!animating) return
            val elapsed = (System.nanoTime() - animStart) / 1_000_000f
            val progress = if (elapsed >= animDuration) 1f else (elapsed / animDuration).coerceIn(0f, 1f)
            if (progress >= 1f) {
                animating = false
                rotationDeg = toDeg
                val callback = endCb
                endCb = null
                callback?.invoke()
            } else {
                rotationDeg = fromDeg + (toDeg - fromDeg) * easing.getInterpolation(progress)
                postOnAnimation(this)
            }
        }
    }

    fun setPalette(
        fillA: Int,
        fillB: Int,
        divider: Int,
        rim: Int,
        labelText: Int,
        pointer: Int,
        hubRing: Int
    ) {
        this.fillA = fillA
        this.fillB = fillB
        dividerColor = divider
        rimColor = rim
        labelTextColor = labelText
        pointerColor = pointer
        hubRingColor = hubRing
        invalidate()
    }

    fun setSlices(list: List<Slice>) {
        slices = list.take(MAX_SEGMENTS)
        rotationDeg = 0f
        invalidate()
    }

    fun spinUntil(
        position: Int,
        seconds: Float = 3.8f,
        easing: DecelerateInterpolator = DecelerateInterpolator(1.8f),
        onEnd: () -> Unit
    ) {
        val count = min(slices.size, MAX_SEGMENTS)
        if (count == 0 || animating) {
            if (!animating) onEnd()
            return
        }
        val target = position.coerceIn(0, count - 1)
        val segment = 360f / count
        val centre = target * segment + segment / 2f
        val seed = (target * 37 + (rotationDeg * 10f).toInt()) % 57
        val jitter = (seed - 28) * segment * 0.0105f
        val finalLocal = (360f - (centre + jitter)) % 360f
        var delta = finalLocal - rotationDeg
        if (delta < 0f) delta += 360f
        fromDeg = rotationDeg
        toDeg = rotationDeg + delta + 360f * 5f
        this.easing = easing
        animDuration = (seconds * 1000f).toLong().coerceAtLeast(300L)
        animStart = System.nanoTime()
        endCb = onEnd
        animating = true
        postOnAnimation(frameCb)
    }

    override fun onDetachedFromWindow() {
        animating = false
        endCb = null
        removeCallbacks(frameCb)
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val radius = (min(width.toFloat(), height.toFloat()) - dp(30f)) / 2f
        if (radius <= 0f) return
        val cx = width / 2f
        val cy = height / 2f
        discRect.set(cx - radius, cy - radius, cx + radius, cy + radius)

        rimPaint.color = hubRingColor
        rimPaint.strokeWidth = dp(7f)
        canvas.drawCircle(cx, cy, radius, rimPaint)
        rimPaint.color = rimColor
        rimPaint.strokeWidth = dp(2f)
        canvas.drawCircle(cx, cy, radius, rimPaint)

        val count = min(slices.size, MAX_SEGMENTS)
        if (count > 0) {
            val segment = 360f / count
            val start = -90f + rotationDeg
            for (index in 0 until count) {
                fillPaint.color = if (index % 2 == 0) fillA else fillB
                canvas.drawArc(discRect, start + index * segment, segment, true, fillPaint)
            }

            dividerPaint.color = dividerColor
            for (index in 0 until count) {
                val angle = Math.toRadians((start + index * segment).toDouble())
                canvas.drawLine(
                    cx,
                    cy,
                    cx + (radius * cos(angle)).toFloat(),
                    cy + (radius * sin(angle)).toFloat(),
                    dividerPaint
                )
            }
            drawLabels(canvas, cx, cy, radius, start, count)
        }

        rimPaint.color = rimColor
        rimPaint.strokeWidth = dp(2f)
        canvas.drawCircle(cx, cy, radius, rimPaint)
        innerRingPaint.color = hubRingColor
        canvas.drawCircle(cx, cy, radius * 0.35f, innerRingPaint)
        rimPaint.color = rimColor
        rimPaint.strokeWidth = dp(1.5f)
        canvas.drawCircle(cx, cy, radius * 0.35f, rimPaint)
        drawPointer(canvas, cx, discRect.top)
    }

    private fun drawLabels(canvas: Canvas, cx: Float, cy: Float, radius: Float, start: Float, count: Int) {
        val segment = 360f / count
        val baseLabelSize = (if (count > 6) 11.5f else 13f) * resources.displayMetrics.scaledDensity
        val baseEmojiSize = (if (count > 6) 16f else 19f) * resources.displayMetrics.scaledDensity
        val maxLabelWidth = min(radius * 0.76f, (Math.PI * radius / count * 0.86f).toFloat())
        for (index in 0 until count) {
            val slice = slices[index]
            val angle = Math.toRadians((start + index * segment + segment / 2f).toDouble())
            val cosine = cos(angle).toFloat()
            val sine = sin(angle).toFloat()
            val labelX = cx + radius * 0.50f * cosine
            val labelY = cy + radius * 0.50f * sine
            val emojiX = cx + radius * 0.77f * cosine
            val emojiY = cy + radius * 0.77f * sine

            labelPaint.color = labelTextColor
            labelPaint.textSize = fittedTextSize(labelPaint, slice.label, maxLabelWidth, baseLabelSize)
            canvas.drawText(slice.label, labelX, labelY + labelPaint.textSize * 0.35f, labelPaint)

            if (slice.emoji.isNotBlank()) {
                emojiPaint.textSize = baseEmojiSize
                canvas.drawText(slice.emoji, emojiX, emojiY + baseEmojiSize * 0.35f, emojiPaint)
            }
        }
    }

    private fun fittedTextSize(paint: Paint, text: String, maxWidth: Float, preferred: Float): Float {
        paint.textSize = preferred
        val measured = paint.measureText(text)
        if (measured <= maxWidth || measured <= 0f) return preferred
        return (preferred * maxWidth / measured).coerceAtLeast(8f * resources.displayMetrics.scaledDensity)
    }

    private fun drawPointer(canvas: Canvas, cx: Float, top: Float) {
        val halfBase = dp(11f)
        val baseY = top - dp(9f)
        pointerPath.reset()
        pointerPath.moveTo(cx, top + dp(5f))
        pointerPath.lineTo(cx - halfBase, baseY)
        pointerPath.lineTo(cx + halfBase, baseY)
        pointerPath.close()
        pointerPaint.color = pointerColor
        pointerStrokePaint.color = dividerColor
        canvas.drawPath(pointerPath, pointerPaint)
        canvas.drawPath(pointerPath, pointerStrokePaint)
        canvas.drawCircle(cx, baseY, dp(4f), pointerPaint)
        canvas.drawCircle(cx, baseY, dp(4f), pointerStrokePaint)
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density

    companion object {
        const val MAX_SEGMENTS = 8
    }
}
