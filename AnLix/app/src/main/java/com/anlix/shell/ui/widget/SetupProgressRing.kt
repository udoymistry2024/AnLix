package com.anlix.shell.ui.widget

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import android.view.animation.DecelerateInterpolator
import androidx.core.content.ContextCompat
import com.anlix.shell.R

/**
 * Flat setup progress ring in the Settings visual language:
 * plain divider-colour track, solid AnLix-green arc, no glow/gradient.
 */
class SetupProgressRing @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 8f * density
        strokeCap = Paint.Cap.ROUND
        color = ContextCompat.getColor(context, R.color.divider_color)
    }

    private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 8f * density
        strokeCap = Paint.Cap.ROUND
        color = ContextCompat.getColor(context, R.color.accent_green)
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
        val inset = 8f * density
        ringBounds.set(inset, inset, w - inset, h - inset)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawArc(ringBounds, 0f, 360f, false, trackPaint)
        if (displayedProgress <= 0f) return
        val sweep = 360f * displayedProgress / 100f
        canvas.drawArc(ringBounds, -90f, sweep, false, progressPaint)
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        animator = null
        super.onDetachedFromWindow()
    }
}
