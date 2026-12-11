package com.mitarsom.vpn.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Matrix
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

/**
 * 1.3.8 UI - the prize wheel. A hand-drawn [View]: N flat pie slices (max 8), alternating
 * matte fills derived from the live theme, radial labels that auto-shrink and flip so they are
 * never upside down, a dashed-free crisp rim, and a solid pointer fixed at 12 o'clock.
 *
 * Animation is driven purely by [postOnAnimation]; nothing is left running once the view is
 * detached, and there is no [android.animation.ValueAnimator] to leak. The stop angle is solved
 * so that the requested segment ends *exactly* under the pointer - the reveal must always match
 * the slice the user watched land there.
 */
class WheelView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyle: Int = 0
) : View(context, attrs, defStyle) {

    /** One pie slice: the emoji sits near the rim, the label runs along the radius. */
    data class Slice(val label: String, val emoji: String)

    private val rect = RectF()
    private val textMatrix = Matrix()

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.2f)
    }
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2f)
    }
    private val hubRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
    }
    private val pointerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val pointerOutlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = android.graphics.Typeface.DEFAULT_BOLD
        setShadowLayer(2f, 0f, 0f, 0x55000000)
    }
    private val emojiPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
    }

    private var slices: List<Slice> = emptyList()

    private var fillA: Int = 0xFF182C4E.toInt()
    private var fillB: Int = 0xFF13233F.toInt()
    private var dividerColor: Int = 0xFF3D5A8A.toInt()
    private var rimColor: Int = 0xFF3D5A8A.toInt()
    private var labelTextColor: Int = 0xFFF4F8FF.toInt()
    private var pointerColor: Int = 0xFF4DD6FF.toInt()
    private var hubRingColor: Int = 0xFF4DD6FF.toInt()

    /** Current clockwise rotation of the disc in degrees. */
    var rotationDeg: Float = 0f
        set(v) {
            field = v % 360f
            invalidate()
        }

    // --- animation state (postOnAnimation driven, detach-safe) ---
    private var animating = false
    private var animStart = 0L
    private var animDuration = 1L
    private var fromDeg = 0f
    private var toDeg = 0f
    private var easing: Interpolator = DecelerateInterpolator(1.8f)
    private var endCb: (() -> Unit)? = null

    private val frameCb: Runnable = object : Runnable {
        override fun run() {
            if (!animating) return
            val elapsed = (System.nanoTime() - animStart) / 1_000_000f
            val t: Float = if (elapsed >= animDuration) 1f else (elapsed / animDuration.toFloat()).coerceIn(0f, 1f)
            if (t >= 1f) {
                animating = false
                rotationDeg = toDeg
                val cb = endCb
                endCb = null
                cb?.invoke()
            } else {
                rotationDeg = fromDeg + (toDeg - fromDeg) * easing.getInterpolation(t)
                postOnAnimation(this)
            }
        }
    }

    /** Push the live palette into the disc; called by [WheelSheet] right before rendering. */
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
        this.dividerColor = divider
        this.rimColor = rim
        this.labelTextColor = labelText
        this.pointerColor = pointer
        this.hubRingColor = hubRing
        invalidate()
    }

    fun setSlices(list: List<Slice>) {
        slices = if (list.size > MAX_SEGMENTS) list.take(MAX_SEGMENTS) else list
        rotationDeg = 0f
        invalidate()
    }

    /**
     * Spin so that slice [position] comes to rest under the top pointer.
     *
     * Geometry: slice i spans [i*seg, (i+1)*seg) clockwise from 12 o'clock in the disc's own
     * frame. After a clockwise rotation R the slice under the pointer satisfies
     * (center_i + R) = 0 (mod 360). We solve for the final absolute angle, add whole turns,
     * and land at a deterministic point inside the slice instead of dead-centre so repeated
     * wins on one slice still look organic.
     *
     * [position] is an index into the drawn slice list; the caller maps the server's slot number
     * onto it, because the API skips disabled houses and keeps their real slot ids.
     */
    fun spinUntil(
        position: Int,
        seconds: Float = 3.4f,
        easing: DecelerateInterpolator = DecelerateInterpolator(1.8f),
        onEnd: () -> Unit
    ) {
        val n = min(slices.size, MAX_SEGMENTS)
        if (n == 0 || animating) {
            // Nothing to draw or already busy: resolve immediately so the flow never stalls.
            if (!animating) onEnd()
            return
        }
        val target = position.coerceIn(0, n - 1)
        val seg = 360f / n
        val centre = target * seg + seg / 2f
        // deterministic jitter kept inside +/-29% of the slice so the pointer always lands on it
        val u = (target * 37 + (rotationDeg * 10f).toInt()) % 57
        val jitter = (u - 28) * seg * 0.0105f
        val finalLocal = (360f - (centre + jitter)) % 360f
        val base = if (rotationDeg < 0f) rotationDeg + 360f else rotationDeg
        var delta = finalLocal - base
        if (delta < 0f) delta += 360f
        // Whole turns only. A half turn (4.5) silently moves the stop angle by 180°, which puts the
        // slice *opposite* the winner under the pointer - on an eight-house wheel that turned every
        // prize into a visible "پوچ".
        val turns = 4f
        fromDeg = rotationDeg
        toDeg = rotationDeg + delta + 360f * turns
        this.easing = easing
        animDuration = (seconds * 1000f).toLong().coerceAtLeast(300L)
        animStart = System.nanoTime()
        endCb = onEnd
        animating = true
        postOnAnimation(frameCb)
    }

    val isSpinning: Boolean get() = animating

    override fun onDetachedFromWindow() {
        // Drop every pending frame and the callback: a detached wheel must hold nothing alive.
        animating = false
        endCb = null
        removeCallbacks(frameCb)
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val n = min(slices.size, MAX_SEGMENTS)
        val w = width.toFloat()
        val h = height.toFloat()
        // Room above the disc for the pointer: with only 3dp of padding its base used to be drawn
        // outside the view and got clipped, which read as a broken needle.
        val padTop = dp(18f)
        val r = (min(w - dp(12f), h - padTop - dp(6f))) / 2f
        if (r <= 0f) return
        val cx = w / 2f
        val cy = padTop + r
        rect.set(cx - r, cy - r, cx + r, cy + r)

        if (n == 0) {
            // Empty state: just the rim so the sheet still reads as a wheel placeholder.
            rimPaint.color = rimColor
            canvas.drawCircle(cx, cy, r, rimPaint)
            return
        }

        val seg = 360f / n
        val start0 = -90f + rotationDeg

        // slices
        for (i in 0 until n) {
            fillPaint.color = if (i % 2 == 0) fillA else fillB
            canvas.drawArc(rect, start0 + i * seg, seg, true, fillPaint)
        }

        // radial dividers
        dividerPaint.color = dividerColor
        for (i in 0 until n) {
            val a = Math.toRadians((start0 + i * seg).toDouble())
            canvas.drawLine(
                cx, cy,
                cx + (r * cos(a)).toFloat(), cy + (r * sin(a)).toFloat(),
                dividerPaint
            )
        }

        // rim + inner hub ring
        rimPaint.color = rimColor
        canvas.drawCircle(cx, cy, r, rimPaint)
        hubRingPaint.color = hubRingColor
        canvas.drawCircle(cx, cy, r * 0.30f, hubRingPaint)

        // labels
        val baseLabelSp = 13.5f * resources.displayMetrics.scaledDensity
        val baseEmojiSp = 16f * resources.displayMetrics.scaledDensity
        for (i in 0 until n) {
            val slice = slices[i]
            val midDeg = start0 + i * seg + seg / 2f
            val rad = Math.toRadians(midDeg.toDouble())

            // emoji upright near the rim
            val ex = cx + (r * 0.80 * cos(rad)).toFloat()
            val ey = cy + (r * 0.80 * sin(rad)).toFloat()
            emojiPaint.color = labelTextColor
            emojiPaint.textSize = baseEmojiSp
            if (slice.emoji.isNotEmpty()) {
                canvas.drawText(slice.emoji, ex, ey + baseEmojiSp * 0.35f, emojiPaint)
            }

            // label along the radius, flipped on the far half so it never reads upside-down
            val anchorX = cx + (r * 0.52f * cos(rad)).toFloat()
            val anchorY = cy + (r * 0.52f * sin(rad)).toFloat()
            val global = ((midDeg % 360f) + 360f) % 360f
            textMatrix.reset()
            textMatrix.postTranslate(anchorX, anchorY)
            textMatrix.postRotate(midDeg)
            if (global > 90f && global < 270f) {
                textMatrix.postRotate(180f)
            }
            labelPaint.color = labelTextColor
            labelPaint.textSize = baseLabelSp
            // auto-shrink to the usable radial band: from just outside the hub to just below the emoji
            val avail = r * 0.44f
            val measured = labelPaint.measureText(slice.label)
            if (measured > avail && measured > 0f) {
                labelPaint.textSize = (baseLabelSp * avail / measured).coerceAtLeast(8f * resources.displayMetrics.scaledDensity)
            }
            canvas.save()
            canvas.concat(textMatrix)
            canvas.drawText(slice.label, 0f, labelPaint.textSize * 0.35f, labelPaint)
            canvas.restore()
        }

        // solid pointer at the top, drawn after everything so it is never covered
        val p = dp(10f)
        val path = Path()
        path.moveTo(cx, cy - r + p * 0.4f)
        path.lineTo(cx - p, cy - r - p)
        path.lineTo(cx + p, cy - r - p)
        path.close()
        pointerPaint.color = pointerColor
        canvas.drawPath(path, pointerPaint)
        pointerOutlinePaint.color = dividerColor
        canvas.drawPath(path, pointerOutlinePaint)
        canvas.drawCircle(cx, cy - r - p, dp(3.5f), pointerPaint)
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density

    companion object {
        /** The API contract caps the wheel at eight segments. */
        const val MAX_SEGMENTS = 8
    }
}
