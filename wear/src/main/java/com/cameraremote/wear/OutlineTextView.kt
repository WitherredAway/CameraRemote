package com.cameraremote.wear

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import androidx.appcompat.widget.AppCompatTextView

/** Text with a black outline so it stays readable on any button colour. */
class OutlineTextView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : AppCompatTextView(context, attrs) {

    private val strokeWidthPx = resources.displayMetrics.density * STROKE_DP

    override fun onDraw(canvas: Canvas) {
        val textLayout = layout
        if (textLayout != null) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = strokeWidthPx
            paint.strokeJoin = Paint.Join.ROUND
            paint.color = Color.BLACK
            canvas.save()
            canvas.translate(totalPaddingLeft.toFloat(), extendedPaddingTop.toFloat())
            textLayout.draw(canvas)
            canvas.restore()
            paint.style = Paint.Style.FILL
        }
        super.onDraw(canvas)
    }

    private companion object {
        const val STROKE_DP = 2.5f
    }
}
