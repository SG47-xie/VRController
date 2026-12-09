package com.sg.v2.main

import android.graphics.Rect
import android.view.View
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView

/**
 * 课件网格的间距装饰。
 *
 * 卡片之间必须有留白，否则 4 列紧贴会连成一整块，圆角和描边全部失效。
 * 左右用「按列均摊」的算法而不是简单的 gap/2，保证三件事同时成立：
 * 1. 任意相邻两列的间距都等于 gap
 * 2. 每一列的实际宽度完全一致
 * 3. 第一列左边、最后一列右边不留额外空隙（贴住 RecyclerView 的 padding）
 *
 * 分组标题占满整行，不参与列间距计算，只在其上方补 sectionGap，
 * 把上一组卡片和下一组标题分开；第一个标题不加，避免顶部多出一段空白。
 */
class CourseGridDecoration(
    private val gapPx: Int,
    private val sectionGapPx: Int,
    private val spanCount: Int,
    private val isHeader: (Int) -> Boolean
) : RecyclerView.ItemDecoration() {

    override fun getItemOffsets(
        outRect: Rect,
        view: View,
        parent: RecyclerView,
        state: RecyclerView.State
    ) {
        val position = parent.getChildAdapterPosition(view)
        if (position == RecyclerView.NO_POSITION) return

        if (isHeader(position)) {
            outRect.top = if (position == 0) 0 else sectionGapPx
            return
        }

        val lp = view.layoutParams as? GridLayoutManager.LayoutParams ?: return
        val column = lp.spanIndex
        outRect.left = column * gapPx / spanCount
        outRect.right = gapPx - (column + 1) * gapPx / spanCount
        outRect.top = gapPx / 2
        outRect.bottom = gapPx / 2
    }
}
