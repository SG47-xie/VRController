package com.sg.v2.common.config

import android.content.Context
import android.os.Environment
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import com.sg.v2.common.util.L
import java.io.File

/**
 * 服务端连接与设备配置。
 *
 * 全部字段都有默认值，配置文件缺失或某个字段没写时，应用仍能按默认值跑起来——
 * 现场最怕的是「少一个字段就起不来」。
 */
data class ServerConfig(
    @SerializedName("httpUrl") val httpUrl: String = "http://192.168.1.174:7232/",
    @SerializedName("webSocketUrl") val webSocketUrl: String = "ws://192.168.1.174:7232/ws_device?AccessToken=",
    // videoUrl 是推流基地址，推流时直接在末尾拼设备 SN，最终形如
    // rtsp://ip:8554/<SN>，与旧项目 HttpUtil.videoUrl = "rtsp://ip:8554/" 一致。
    //
    // 注意：这里**不能**带 "live/" 前缀。服务端 WebRTC 代理（ProxyWhep）是按
    // {MediaMTXUrl}/{DeviceSN}/whep 拼的，即期望 MediaMTX 上的 path 就是裸 SN。
    // 一旦推成 live/<SN>，服务端就报 "no stream is available on path '<SN>'"，
    // 网页端拿不到 answer SDP，画面全黑。
    //
    // Pedro 的正则 ^rtsps?://([^/:]+)(?::(\d+))*/([^/]+)/?([^*]*)$ 末段允许为空，
    // 所以单段路径 rtsp://ip:8554/<SN> 是合法的，不会抛 "Endpoint malformed"。
    @SerializedName("videoUrl") val videoUrl: String = "rtsp://192.168.1.174:8554/",
    @SerializedName("titleName") val titleName: String = "VR教学播控系统",
    @SerializedName("accessKey") val accessKey: String = "",
    @SerializedName("accessSecret") val accessSecret: String = "",
    // 固定教学专网：现场换网时改 server_config.json 即可，不用重新打包。
    // 左侧状态行会显示当前连的 WiFi，不是这个名称时出现「连接」按钮，
    // 点击后走 ToBService 的 pbsConfigWifi 自动连回。
    @SerializedName("wifiSsid") val wifiSsid: String = "VR-BOKONG_5G",
    @SerializedName("wifiPwd") val wifiPwd: String = "VR-BOKONG"
)

/**
 * 配置读写入口。
 *
 * 配置文件放在 `/sdcard/SGDownloader/server_config.json`，与课件资源同目录，
 * 现场用文件管理器就能改，不需要 root，也不需要重新打包。
 *
 * **热生效机制**：每次 [getConfig] 都会 stat 一次文件的 mtime，与缓存比对。
 * 变了就重读，所以改完配置文件几秒内就会反映到界面（界面按轮询周期刷新）。
 * 这里没有用 FileObserver，因为外置存储上的监听在部分机型不可靠，
 * 而 stat 一次的开销远小于一次轮询本身。
 *
 * 注意：三个进程各自持有一份缓存，改配置后各进程会在下次读取时独立刷新，
 * 不存在「主进程刷新了、推流进程还是旧值」的问题。
 */
object AppConfig {
    private const val TAG = "AppConfig"
    private const val DIR_NAME = "SGDownloader"
    private const val CONFIG_FILE = "server_config.json"
    private val gson = Gson()

    @Volatile
    private var cached: ServerConfig? = null

    /** 缓存对应的文件修改时间，用来支持「改配置文件后不重启就生效」。 */
    @Volatile
    private var cachedMtime: Long = -1L

    /**
     * 配置与资源的根目录，不存在时自动创建。
     *
     * 用外置存储的公共目录而不是应用私有目录：现场要能直接拷贝课件、
     * 直接改配置文件，私有目录在文件管理器里看不到。
     */
    fun getRootDir(): File =
        File(Environment.getExternalStorageDirectory(), DIR_NAME).apply { if (!exists()) mkdirs() }

    fun getConfig(context: Context): ServerConfig {
        val file = File(getRootDir(), CONFIG_FILE)
        val mtime = if (file.exists()) file.lastModified() else 0L
        // 文件没变就吃缓存；变了就重读，现场改完配置不用重启应用
        cached?.let { if (mtime == cachedMtime) return it }

        val loaded = try {
            if (file.exists()) gson.fromJson(file.readText(), ServerConfig::class.java) else null
        } catch (e: Exception) {
            L.e(TAG, "读取配置失败，使用默认值", e)
            null
        }
        val config = migrate(loaded ?: ServerConfig(), context)
        // 老设备上的配置文件没有 WiFi 字段，这里补写进去，
        // 现场直接改 server_config.json 就能换专网，不用重新装包。
        ensureWifiKeys(file, config)
        cached = config
        // 补写会改 mtime，重新取一次，避免下一次调用白白再读一遍
        cachedMtime = if (file.exists()) file.lastModified() else 0L
        return config
    }

    /**
     * 确保配置文件里有 wifiSsid / wifiPwd 两个键。
     *
     * 只做「缺啥补啥」，不动用户已经改过的其它字段，也不覆盖已有的 WiFi 配置；
     * 文件不存在时按默认值整份写出。
     */
    private fun ensureWifiKeys(file: File, config: ServerConfig) {
        try {
            if (!file.exists()) {
                file.writeText(gson.toJson(config))
                L.i(TAG, "配置文件不存在，已按默认值创建")
                return
            }
            val root = com.google.gson.JsonParser().parse(file.readText())
            if (!root.isJsonObject) return
            val obj = root.asJsonObject
            var changed = false
            if (!obj.has("wifiSsid")) {
                obj.addProperty("wifiSsid", config.wifiSsid)
                changed = true
            }
            if (!obj.has("wifiPwd")) {
                obj.addProperty("wifiPwd", config.wifiPwd)
                changed = true
            }
            if (changed) {
                file.writeText(gson.toJson(obj))
                L.i(TAG, "配置文件补写 WiFi 字段: ${config.wifiSsid}")
            }
        } catch (e: Exception) {
            L.w(TAG, "补写 WiFi 配置失败: ${e.message}")
        }
    }

    /**
     * 配置迁移：把旧版本写进磁盘的错误 videoUrl 纠正过来。
     *
     * 旧默认值是 "rtsp://ip:8554/live/"，推流 path 会变成 live/<SN>，
     * 与服务端 WebRTC 代理期望的裸 SN 对不上，网页端黑屏。
     * 已装机的设备磁盘上存着这个旧值，光改默认值不生效，必须就地纠正。
     */
    private fun migrate(config: ServerConfig, context: Context): ServerConfig {
        val url = config.videoUrl
        if (!url.endsWith("/live/") && !url.endsWith("/live")) return config
        val fixed = url.removeSuffix("live/").removeSuffix("live")
        L.w(TAG, "videoUrl 迁移：$url -> $fixed")
        val migrated = config.copy(videoUrl = fixed)
        saveConfig(context, migrated)
        return migrated
    }

    /**
     * 整份写回配置，并同步刷新缓存。
     *
     * 先更新内存缓存再写盘：即使写盘失败（存储满、被占用），
     * 本次运行期间的行为仍与调用方期望一致，不会出现
     * 「刚保存的值读出来还是旧的」这种自相矛盾的状态。
     * 写盘后立刻回读 mtime，避免下一次 [getConfig] 把刚写的内容又重读一遍。
     */
    fun saveConfig(context: Context, config: ServerConfig) {
        cached = config
        try {
            val file = File(getRootDir(), CONFIG_FILE)
            file.writeText(gson.toJson(config))
            cachedMtime = file.lastModified()
        } catch (e: Exception) {
            L.e(TAG, "保存配置失败", e)
        }
    }

    /** 清空缓存，强制下次读取时重新解析文件。测试与迁移场景使用。 */
    fun clearCache() {
        cached = null
        cachedMtime = -1L
    }
}
