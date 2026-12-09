package com.sg.v2.main

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView

/**
 * 一级分类（旧版 FirstLevelHeading Toggle 竖排）。
 * 单选高亮：左侧竖条 + 背景 selector 对应旧版 selectImg。
 *
 * 选中态由适配器自己持有（[selected]），而不是交给外部记录：
 * 分类栏的高亮必须与当前展示的课件列表一致，放在一处最不容易错。
 * 外部通过 [selected] 读取，通过 [select] 主动切换。
 */
class HeadingAdapter(
    private val onClick: (String) -> Unit
) : RecyclerView.Adapter<HeadingAdapter.VH>() {

    private val headings = mutableListOf<String>()
    private var selected = ""

    /**
     * 刷新分类列表。
     *
     * 如果当前选中的分类在新列表里已经不存在（资源下发后分类可能变化），
     * 自动回落到第一个——否则会出现「没有任何分类高亮、右侧却显示着课件」的错位状态。
     */
    fun submit(list: List<String>) {
        headings.clear()
        headings.addAll(list)
        if (headings.isNotEmpty() && headings.none { it == selected }) {
            selected = headings[0]
        }
        notifyDataSetChanged()
    }

    /** 外部主动切换选中项（不触发 [onClick]，避免回调里再刷一次列表）。 */
    fun select(name: String) {
        if (selected == name) return
        selected = name
        notifyDataSetChanged()
    }

    fun selected(): String = selected

    class VH(view: View) : RecyclerView.ViewHolder(view) {
        val item: View = view.findViewById(R.id.headingItem)
        val name: TextView = view.findViewById(R.id.headingName)
        val indicator: View = view.findViewById(R.id.headingIndicator)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_heading, parent, false)
        return VH(view)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val heading = headings[position]
        val isSelected = heading == selected
        holder.name.text = heading
        holder.item.isSelected = isSelected
        // 用 INVISIBLE 而不是 GONE：竖条消失但位置保留，
        // 否则选中时文字会左右跳动。
        holder.indicator.visibility = if (isSelected) View.VISIBLE else View.INVISIBLE
        holder.item.setOnClickListener {
            // 点已选中的项不重复回调，避免无谓的列表重建
            if (selected != heading) {
                selected = heading
                notifyDataSetChanged()
                onClick(heading)
            }
        }
    }

    override fun getItemCount(): Int = headings.size
}
