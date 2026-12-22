package com.anlix.shell.ui.media

import android.content.Context
import android.graphics.Matrix
import android.graphics.PointF
import android.graphics.drawable.Drawable
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import androidx.appcompat.widget.AppCompatImageView
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * ImageView with pinch zoom, double-tap zoom and panning, Google Files
 * style. While zoomed out (fit), a horizontal fling is reported through
 * [onSwipe] so the viewer can move to the previous/next image; while
 * zoomed in, the same drag pans the image instead.
 */
class ZoomImageView(context: Context) : AppCompatImageView(context) {

    /** -1 = swiped right (previous), +1 = swiped left (next). */
    var onSwipe: ((Int) -> Unit)? = null

    /** Single tap (viewer toggles its chrome). */
    var onSingleTap: (() -> Unit)? = null

    private val matrix = Matrix()
    private val baseMatrix = Matrix()
    private var scale = 1f
    private var minScale = 1f
    private var maxScale = 6f
    private val drawableSize = PointF()

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val target = (scale * detector.scaleFactor)
                    .coerceIn(minScale * 0.9f, maxScale)
                val factor = target / scale
                scale = target
                matrix.postScale(factor, factor, detector.focusX, detector.focusY)
                clampTranslation()
                imageMatrix = matrix
                return true
            }

            override fun onScaleEnd(detector: ScaleGestureDetector) {
                if (scale < minScale) resetZoom()
            }
        }
    )

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                onSingleTap?.invoke()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (scale > minScale * 1.05f) {
                    resetZoom()
                } else {
                    val target = minScale * 2.5f
                    val factor = target / scale
                    scale = target
                    matrix.postScale(factor, factor, e.x, e.y)
                    clampTranslation()
                    imageMatrix = matrix
                }
                return true
            }

            override fun onScroll(
                e1: MotionEvent?,
                e2: MotionEvent,
                distanceX: Float,
                distanceY: Float
            ): Boolean {
                if (scale > minScale * 1.01f && !scaleDetector.isInProgress) {
                    matrix.postTranslate(-distanceX, -distanceY)
                    clampTranslation()
                    imageMatrix = matrix
                    return true
                }
                return false
            }

            override fun onFling(
                e1: MotionEvent?,
                e2: MotionEvent,
                velocityX: Float,
                velocityY: Float
            ): Boolean {
                if (scale > minScale * 1.01f || e1 == null) return false
                val dx = e2.x - e1.x
                val dy = e2.y - e1.y
                if (abs(dx) > SWIPE_MIN_PX && abs(dx) > abs(dy) * 1.5f &&
                    abs(velocityX) > SWIPE_MIN_VELOCITY
                ) {
                    onSwipe?.invoke(if (dx < 0) 1 else -1)
                    return true
                }
                return false
            }
        }
    )

    init {
        scaleType = ScaleType.MATRIX
    }

    override fun setImageDrawable(drawable: Drawable?) {
        super.setImageDrawable(drawable)
        drawableSize.set(
            (drawable?.intrinsicWidth ?: 0).toFloat(),
            (drawable?.intrinsicHeight ?: 0).toFloat()
        )
        resetZoom()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        resetZoom()
    }

    fun resetZoom() {
        val vw = width.toFloat()
        val vh = height.toFloat()
        if (vw <= 0 || vh <= 0 || drawableSize.x <= 0 || drawableSize.y <= 0) {
            matrix.reset()
            imageMatrix = matrix
            return
        }
        val fit = min(vw / drawableSize.x, vh / drawableSize.y)
        minScale = fit
        maxScale = max(fit * 6f, fit + 1f)
        scale = fit
        baseMatrix.reset()
        baseMatrix.postScale(fit, fit)
        baseMatrix.postTranslate(
            (vw - drawableSize.x * fit) / 2f,
            (vh - drawableSize.y * fit) / 2f
        )
        matrix.set(baseMatrix)
        imageMatrix = matrix
    }

    private fun clampTranslation() {
        val values = FloatArray(9)
        matrix.getValues(values)
        val scaledW = drawableSize.x * values[Matrix.MSCALE_X]
        val scaledH = drawableSize.y * values[Matrix.MSCALE_Y]
        var tx = values[Matrix.MTRANS_X]
        var ty = values[Matrix.MTRANS_Y]
        tx = if (scaledW <= width) (width - scaledW) / 2f
        else tx.coerceIn(width - scaledW, 0f)
        ty = if (scaledH <= height) (height - scaledH) / 2f
        else ty.coerceIn(height - scaledH, 0f)
        values[Matrix.MTRANS_X] = tx
        values[Matrix.MTRANS_Y] = ty
        matrix.setValues(values)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        var handled = scaleDetector.onTouchEvent(event)
        handled = gestureDetector.onTouchEvent(event) || handled
        if (event.actionMasked == MotionEvent.ACTION_UP && scale < minScale) {
            resetZoom()
        }
        return handled || super.onTouchEvent(event)
    }

    private companion object {
        const val SWIPE_MIN_PX = 90f
        const val SWIPE_MIN_VELOCITY = 350f
    }
}
