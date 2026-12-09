package com.sg.v2.main

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.sg.v2.common.model.CourseInfo
import com.squareup.picasso.Picasso
import java.io.File

/**
 * 课件卡片列表（旧版课程格子）。
 *
 * 图标一律从**本地文件**加载，不走网络：资源管理器已经把图片下载到
 * `/sdcard/SGDownloader/`，这里直接读文件既快又不受课堂网络影响。
 * 本地没有图时显示占位图，等 `syncIcons` 补下来后列表会整体刷新。
 *
 * 用 `notifyDataSetChanged` 而不是 DiffUtil：课件数量通常十几个、
 * 变更频率极低（只在资源下发时刷新），做 diff 的收益抵不上复杂度。
 */
class CourseAdapter(
    private val items: MutableList<CourseInfo> = mutableListOf(),
    private val onClick: (CourseInfo) -> Unit
) : RecyclerView.Adapter<CourseAdapter.VH>() {

    class VH(view: View) : RecyclerView.ViewHolder(view) {
        val name: TextView = view.findViewById(R.id.courseName)
        val icon: ImageView = view.findViewById(R.id.courseIcon)
    }

    fun submit(list: List<CourseInfo>) {
        items.clear()
        items.addAll(list)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_course, parent, false)
        return VH(v)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        holder.name.text = item.name
        holder.itemView.setOnClickListener { onClick(item) }

        // 必须同时判断「路径非空」和「文件真的存在」：
        // iconPath 可能来自上次运行遗留的记录，文件早已被清理。
        if (item.iconPath.isNotBlank() && File(item.iconPath).exists()) {
            // 有图时铺满裁切，避免不同尺寸的封面把卡片撑变形
            holder.icon.scaleType = ImageView.ScaleType.CENTER_CROP
            Picasso.get().load(File(item.iconPath))
                .placeholder(R.drawable.ic_course_placeholder)
                .error(R.drawable.ic_course_placeholder)
                .into(holder.icon)
        } else {
            // 无图时居中显示占位图，不裁切，保证图标完整可见
            holder.icon.scaleType = ImageView.ScaleType.CENTER
            holder.icon.setImageResource(R.drawable.ic_course_placeholder)
        }
    }

    override fun getItemCount(): Int = items.size
}
