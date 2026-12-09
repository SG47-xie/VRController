package com.sg.v2.main

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat

/**
 * 电量图标：电池轮廓 + 5 格电量条。
 *
 * 规则（按需求）：
 *  - 20% 为一格，共 5 格；
 *  - 不足一整格的余量画成半格（类似网上电池图标的「满格/半格」样式）；
 *  - 低于 20% 时那一格用红色，提示电量告急。
 *
 * 用自绘而不用多张 drawable：电量是 0~100 连续值，切图要么张数不够、
 * 要么得画 20 张，自绘一套逻辑就能覆盖全部情况。
 */
class BatteryLevelView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private val strokeWidth = 1f * density
    private val corner = 1.5f * density

    private val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokeWidth
        color = ContextCompat.getColor(context, R.color.text_secondary)
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val capPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = ContextCompat.getColor(context, R.color.text_secondary)
    }

    private val okColor = ContextCompat.getColor(context, R.color.status_ok)
    private val lowColor = ContextCompat.getColor(context, R.color.status_error)

    /**
     * 电量 0..100；-1 表示未知（只画空电池轮廓）。
     *
     * setter 里做两件事：钳制范围（防止上层传入异常值把格子画到外面），
     * 以及**仅在数值真的变化时** invalidate——这个 View 挂在 30 秒轮询上，
     * 每次都重绘是无谓的开销。
     */
    var level: Int = -1
        set(value) {
            val clamped = value.coerceIn(-1, 100)
            if (clamped != field) {
                field = clamped
                invalidate()
            }
        }

    private val bodyRect = RectF()
    private val capRect = RectF()
    private val cellRect = RectF()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 2f * strokeWidth || h <= 2f * strokeWidth) return

        // 右侧正极凸起：宽 2dp、高约占电池 40%
        val capWidth = 1.5f * density
        val capHeight = h * 0.42f
        val bodyRight = w - capWidth

        bodyRect.set(strokeWidth / 2f, strokeWidth / 2f, bodyRight - strokeWidth / 2f, h - strokeWidth / 2f)
        canvas.drawRoundRect(bodyRect, corner, corner, outlinePaint)

        capRect.set(bodyRight - strokeWidth / 2f, (h - capHeight) / 2f, w, (h + capHeight) / 2f)
        canvas.drawRoundRect(capRect, 0.5f * density, 0.5f * density, capPaint)

        if (level < 0) return

        // 内部可用区域（避开描边）
        val inset = strokeWidth * 1.6f
        val left = bodyRect.left + inset
        val right = bodyRect.right - inset
        val top = bodyRect.top + inset
        val bottom = bodyRect.bottom - inset
        if (right <= left || bottom <= top) return

        val gap = 1f * density
        val cellWidth = (right - left - gap * 4) / 5f
        if (cellWidth <= 0f) return

        val fullCells = level / 20          // 满格数量 0..5
        val hasPartial = level > 0 && level % 20 != 0
        val isLow = level < 20

        for (i in 0 until 5) {
            val x = left + i * (cellWidth + gap)
            when {
                i < fullCells -> {
                    fillPaint.color = okColor
                    cellRect.set(x, top, x + cellWidth, bottom)
                    canvas.drawRoundRect(cellRect, corner, corner, fillPaint)
                }
                i == fullCells && hasPartial -> {
                    // 余量统一画半格；低于 20% 用红色
                    fillPaint.color = if (isLow) lowColor else okColor
                    cellRect.set(x, top, x + cellWidth * 0.5f, bottom)
                    canvas.drawRoundRect(cellRect, corner, corner, fillPaint)
                }
            }
        }
    }
}
