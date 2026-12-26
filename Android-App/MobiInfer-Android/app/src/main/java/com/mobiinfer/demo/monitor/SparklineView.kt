package com.mobiinfer.demo.monitor

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import com.google.android.material.color.MaterialColors
import kotlin.math.max

/**
 * Tokens in each of the last seconds, as one line with the area under it
 * filled: the newest at the right. Its scale is the tallest second shown.
 */
class SparklineView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    private var history: List<Int> = emptyList()

    private val density = resources.displayMetrics.density

    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = MaterialColors.getColor(this@SparklineView, com.google.android.material.R.attr.colorPrimary, Color.MAGENTA)
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = (line.color and 0x00FFFFFF) or 0x24000000
        style = Paint.Style.FILL
    }

    private val baseline = Paint().apply {
        color = line.color and 0x00FFFFFF or 0x33000000
        strokeWidth = density
    }

    fun setHistory(values: List<Int>) {
        if (values == history) return
        history = values
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val values = history
        if (values.size < 2 || width == 0 || height == 0) return
        val bottom = height.toFloat() - paddingBottom
        val top = paddingTop + line.strokeWidth / 2f
        val usable = (bottom - top - line.strokeWidth / 2f).coerceAtLeast(1f)
        canvas.drawLine(paddingStart.toFloat(), bottom, (width - paddingEnd).toFloat(), bottom, baseline)

        val tallest = max(1, values.max())
        val step = (width - paddingStart - paddingEnd).toFloat() / (values.size - 1)
        val path = Path()
        for ((index, value) in values.withIndex()) {
            val x = paddingStart + index * step
            val y = bottom - usable * (value.toFloat() / tallest)
            if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        val area = Path(path)
        area.lineTo((width - paddingEnd).toFloat(), bottom)
        area.lineTo(paddingStart.toFloat(), bottom)
        area.close()
        canvas.drawPath(area, fill)
        canvas.drawPath(path, line)
    }
}
