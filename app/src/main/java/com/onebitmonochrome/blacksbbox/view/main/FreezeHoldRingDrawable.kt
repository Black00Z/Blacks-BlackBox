package com.onebitmonochrome.blacksbbox.view.main

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.Drawable

internal class FreezeHoldRingDrawable(
        density: Float,
        progressColor: Int
) : Drawable() {
    private val strokeWidth = 3f * density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        this.strokeWidth = this@FreezeHoldRingDrawable.strokeWidth
    }
    private val arcBounds = RectF()

    var progress: Float = 0f
        set(value) {
            field = value.coerceIn(0f, 1f)
            invalidateSelf()
        }

    private val color = progressColor

    override fun draw(canvas: Canvas) {
        val bounds = bounds
        if (bounds.isEmpty) return

        val inset = strokeWidth / 2f
        arcBounds.set(
                bounds.left + inset,
                bounds.top + inset,
                bounds.right - inset,
                bounds.bottom - inset
        )

        paint.color = Color.argb(76, Color.red(color), Color.green(color), Color.blue(color))
        canvas.drawArc(arcBounds, 0f, 360f, false, paint)

        if (progress > 0f) {
            paint.color = color
            canvas.drawArc(arcBounds, -90f, 360f * progress, false, paint)
        }
    }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {
        paint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
}
