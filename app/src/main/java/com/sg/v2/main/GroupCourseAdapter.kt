package com.sg.v2.main

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.sg.v2.common.model.CourseInfo
import com.squareup.picasso.Picasso
import java.io.File

/** 二级分组：一组标题 + 该组下的课件（对应旧版 SecondaryHeading + ItemBtn） */
data class CourseSection(
    val pid: String,
    val name: String,
    val courses: List<CourseInfo>
)

/**
 * 用单个 RecyclerView 展示「分组标题 + 课程网格」：
 * GridLayoutManager 固定 4 列，标题通过 SpanSizeLookup 占满整行，
 * 避免嵌套 RecyclerView 的高度计算问题。
 */
class GroupCourseAdapter(
    private val onCourseClick: (CourseInfo) -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    companion object {
        private const val SPAN_COUNT = 4
        private const val TYPE_HEADER = 0
        private const val TYPE_COURSE = 1
    }

    private sealed class Item {
        data class Header(val section: CourseSection) : Item()
        data class Course(val course: CourseInfo) : Item()
    }

    private val items = mutableListOf<Item>()

    /**
     * 把「分组 + 课程」摊平成一维列表。
     *
     * 标题和卡片共用一个列表，是为了让 GridLayoutManager 自己处理滚动与复用；
     * 如果用「外层 LinearLayout 套内层 Grid」的写法，内层 RecyclerView
     * 的高度必须 wrap_content，会失去复用能力，课程多时滚动明显掉帧。
     */
    fun submit(sections: List<CourseSection>) {
        items.clear()
        sections.forEach { section ->
            items.add(Item.Header(section))
            section.courses.forEach { items.add(Item.Course(it)) }
        }
        notifyDataSetChanged()
    }

    /** 标题占满 4 列，课程各占 1 列。 */
    fun spanSizeLookup(): GridLayoutManager.SpanSizeLookup =
        object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int): Int =
                if (position in items.indices && items[position] is Item.Header) SPAN_COUNT else 1
        }

    /** 供 ItemDecoration 判断某个 position 是分组标题还是课件卡片 */
    fun isHeader(position: Int): Boolean = items.getOrNull(position) is Item.Header

    class HeaderVH(view: View) : RecyclerView.ViewHolder(view) {
        val title: TextView = view.findViewById(R.id.groupTitle)
    }

    class CourseVH(view: View) : RecyclerView.ViewHolder(view) {
        val name: TextView = view.findViewById(R.id.courseName)
        val icon: ImageView = view.findViewById(R.id.courseIcon)
    }

    override fun getItemViewType(position: Int): Int =
        if (items[position] is Item.Header) TYPE_HEADER else TYPE_COURSE

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == TYPE_HEADER) {
            HeaderVH(inflater.inflate(R.layout.item_course_group_header, parent, false))
        } else {
            val view = inflater.inflate(R.layout.item_course, parent, false)
            // 封面容器只圆上面两角，需要裁掉 centerCrop 溢出到圆角外的直角部分。
            // clipToOutline 没有对应的 XML 属性，只能在代码里开。
            view.findViewById<View>(R.id.coverBox).clipToOutline = true
            CourseVH(view)
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val item = items[position]) {
            is Item.Header -> {
                val vh = holder as HeaderVH
                vh.title.text = item.section.name
            }
            is Item.Course -> {
                val vh = holder as CourseVH
                val course = item.course
                vh.name.text = course.name
                // iconPath 可能指向已被清理的文件，必须查 exists 再加载
                val icon = File(course.iconPath)
                if (icon.exists()) {
                    // 真实封面按 centerCrop 铺满，占位图则按原尺寸居中，避免被拉伸成马赛克
                    vh.icon.scaleType = ImageView.ScaleType.CENTER_CROP
                    Picasso.get().load(icon)
                        .placeholder(R.drawable.ic_course_placeholder)
                        .error(R.drawable.ic_course_placeholder)
                        .into(vh.icon)
                } else {
                    vh.icon.scaleType = ImageView.ScaleType.CENTER
                    vh.icon.setImageResource(R.drawable.ic_course_placeholder)
                }
                vh.itemView.setOnClickListener { onCourseClick(course) }
            }
        }
    }

    override fun getItemCount(): Int = items.size
}
