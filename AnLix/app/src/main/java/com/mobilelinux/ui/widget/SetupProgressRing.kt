package com.mobilelinux.ui.widget

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.SweepGradient
import android.util.AttributeSet
import android.view.View
import android.view.animation.DecelerateInterpolator
import androidx.core.content.ContextCompat
import com.mobilelinux.R

class SetupProgressRing @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 10f * density
        strokeCap = Paint.Cap.ROUND
        color = ContextCompat.getColor(context, R.color.setup_stroke_soft)
    }

    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 22f * density
        strokeCap = Paint.Cap.ROUND
        color = ContextCompat.getColor(context, R.color.accent_green)
        alpha = 24
    }

    private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 10f * density
        strokeCap = Paint.Cap.ROUND
    }

    private val ringBounds = RectF()
    private var animator: ValueAnimator? = null
    private var displayedProgress = 0f

    fun setProgress(percent: Int, animated: Boolean = true) {
        val target = percent.coerceIn(0, 100).toFloat()
        animator?.cancel()
        if (!animated) {
            displayedProgress = target
            invalidate()
            return
        }
        animator = ValueAnimator.ofFloat(displayedProgress, target).apply {
            duration = 420L
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                displayedProgress = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val inset = 18f * density
        ringBounds.set(inset, inset, w - inset, h - inset)

        val cx = w / 2f
        val cy = h / 2f
        val shader = SweepGradient(
            cx,
            cy,
            intArrayOf(
                ContextCompat.getColor(context, R.color.accent_green),
                ContextCompat.getColor(context, R.color.colorPrimaryVariant),
                ContextCompat.getColor(context, R.color.accent_green)
            ),
            floatArrayOf(0f, 0.55f, 1f)
        ).apply {
            setLocalMatrix(Matrix().apply { setRotate(-90f, cx, cy) })
        }
        progressPaint.shader = shader
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawArc(ringBounds, 0f, 360f, false, trackPaint)
        if (displayedProgress <= 0f) return
        val sweep = 360f * displayedProgress / 100f
        canvas.drawArc(ringBounds, -90f, sweep, false, glowPaint)
        canvas.drawArc(ringBounds, -90f, sweep, false, progressPaint)
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        animator = null
        super.onDetachedFromWindow()
    }
}
