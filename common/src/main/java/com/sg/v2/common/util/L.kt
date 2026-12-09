package com.sg.v2.common.util

import android.util.Log

/**
 * 全局日志出口。
 *
 * 所有模块统一使用同一个 tag `picoSdk`，方便一条命令抓全：
 * `adb logcat -s picoSdk` 或 `adb logcat | grep picoSdk`。
 *
 * 模块名不再放在 tag 上（否则 tag 会变成 picoSdk/MainActivity 之类，
 * 精确过滤反而麻烦），改为消息前缀 `[模块名]`，定位信息不丢。
 */
object L {
    private const val TAG = "picoSdk"

    private fun fmt(tag: String, msg: String) = "[$tag] $msg"

    @JvmStatic fun i(tag: String, msg: String) = Log.i(TAG, fmt(tag, msg))
    @JvmStatic fun w(tag: String, msg: String) = Log.w(TAG, fmt(tag, msg))
    @JvmStatic fun e(tag: String, msg: String) = Log.e(TAG, fmt(tag, msg))
    @JvmStatic fun e(tag: String, msg: String, t: Throwable) = Log.e(TAG, fmt(tag, msg), t)
    @JvmStatic fun d(tag: String, msg: String) = Log.d(TAG, fmt(tag, msg))

    /**
     * 截断超长报文再打印。
     *
     * logcat 单条上限约 4KB，资源下发报文动辄几万字符，直接打会被系统截断，
     * 反而看不到关键字段。这里保留前 [max] 个字符并标注总长度。
     */
    @JvmStatic
    @JvmOverloads
    fun brief(raw: String?, max: Int = 600): String {
        val s = raw ?: return "null"
        return if (s.length <= max) s else s.substring(0, max) + "…(共 ${s.length} 字符)"
    }
}
