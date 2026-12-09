package com.sg.v2.common.net

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.sg.v2.common.config.AppConfig
import com.sg.v2.common.device.DeviceController
import com.sg.v2.common.device.DeviceControllerFactory
import com.sg.v2.common.model.ResInfo
import com.sg.v2.common.util.L
import com.sg.v2.common.util.ResourcePaths
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * 课件资源下载与安装。
 *
 * 参考旧项目 com.sg.filedownload.FileDownloadUtil / AppInstaller，
 * 但不再使用第三方 FileDownloader：
 *  1. 旧实现 onFileDownloadStatusPrepared() 会先删本地文件，下载失败可能导致图标丢失；
 *  2. 旧实现失败后会 delete + start 形成无限重试。
 *
 * 新实现规则：
 *  - 图片：先下载到同目录临时文件；只有完整下载成功才替换本地图片；
 *          失败删除临时文件，本地已有图片原样保留。
 *  - APK：下载到临时文件，成功后通过 ToBService 静默安装；
 *          安装成功延迟 30 秒删除 APK 并调用 VR_Resource_Grant 通知服务端。
 */
class ResourceManager private constructor(
    private val context: Context,
    private val api: ApiClient,
    private val device: DeviceController
) {

    /** 单次下载/安装的结果。失败时 [message] 是给现场看的中文原因，可直接上屏。 */
    data class DownloadResult(
        val success: Boolean,
        val path: String? = null,
        val message: String = ""
    )

    /**
     * 下载与安装的回调，全部在主线程触发，可以直接更新界面。
     *
     * 三个回调分开而不是合成一个「状态」回调，是因为它们的节奏不同：
     * 进度可能触发几十次，图片结果一次，安装结果要等 30 秒后才来。
     */
    interface Listener {
        fun onDownloadProgress(resourcesId: Int, percent: Int) {}
        fun onImageResult(resourcesId: Int, path: String?, success: Boolean) {}
        fun onInstallResult(resourcesId: Int, success: Boolean, message: String) {}
    }

    companion object {
        private const val TAG = "ResourceManager"
        private const val APK_DELETE_DELAY_MS = 30_000L

        @Volatile
        private var instance: ResourceManager? = null

        fun get(context: Context): ResourceManager = instance ?: synchronized(this) {
            instance ?: ResourceManager(
                context.applicationContext,
                ApiClient(context.applicationContext),
                DeviceControllerFactory.get()
            ).also { instance = it }
        }
    }

    private val gson = Gson()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * 正在处理中的资源 ID 集合。
     *
     * 用来防止同一资源被重复下载：WS 重连或服务端重复下发时，
     * `processPending` 可能被并发调用，没有这层去重会同时下同一个 APK，
     * 两个线程写同一个临时文件，最后装出个坏包。
     *
     * 用 [ConcurrentHashMap.newKeySet] 而不是普通 Set，是因为读写都发生在
     * 多个协程线程上。注意「安装成功」这条路径要等 30 秒后才释放 ID，
     * 期间不会重复下载，避免安装窗口内又拉起一次下载。
     */
    private val busyIds = ConcurrentHashMap.newKeySet<Int>()

    /**
     * 下载专用客户端，超时比 [ApiClient] 宽松得多。
     *
     * 课件 APK 动辄几十上百 MB，弱网下 30 秒读超时必然失败；
     * 这里给到 90 秒，并且写超时同样放宽（虽然目前只有 GET）。
     */
    private val downloadClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(90, TimeUnit.SECONDS)
        .build()

    var listener: Listener? = null

    init {
        ResourcePaths.cleanupStaleTempFiles()
    }

    /** 按顺序处理 PullStatus=0 的资源；同一资源不会被重复下载。 */
    suspend fun processPending(list: List<ResInfo>) = withContext(Dispatchers.IO) {
        for (res in list) {
            val id = res.resourcesId ?: 0
            if (id != 0 && !busyIds.add(id)) {
                L.i(TAG, "资源 $id 正在下载，跳过重复任务")
                continue
            }
            var grantScheduled = false
            try {
                // 图片失败不阻断 APK 安装，主应用继续使用本地已有图片
                val image = downloadImage(res)
                withContext(Dispatchers.Main) {
                    listener?.onImageResult(id, image.path, image.success)
                }

                val apk = downloadApkAndInstall(res)
                grantScheduled = apk.success
                if (!apk.success) {
                    withContext(Dispatchers.Main) {
                        listener?.onInstallResult(id, false, apk.message)
                    }
                }
                // APK 安装成功时由 scheduleGrant() 延迟回调 onInstallResult，
                // 并在服务端确认后释放 busyId，避免 30 秒窗口内重复下载
            } finally {
                if (id != 0 && !grantScheduled) busyIds.remove(id)
            }
        }
    }

    /**
     * 图片安全下载：
     * 临时文件下载完成 -> 旧图改名备份 -> 新图改名到目标 -> 删除备份。
     * 任一步失败都会把旧图改名回来，保证本地已有图片不会被删掉。
     */
    suspend fun downloadImage(res: ResInfo): DownloadResult = withContext(Dispatchers.IO) {
        val url = listOf(res.imgPathOssUrl, res.imgPath)
            .firstOrNull { !it.isNullOrBlank() }
        val name = res.resourcesName
        if (url == null || name.isNullOrBlank()) {
            DownloadResult(false, null, "图片 URL 或资源名为空")
        } else {
            val target = ResourcePaths.iconFile(name, url)
            val temp = ResourcePaths.tempFileFor(target)
            val backup = ResourcePaths.backupFileFor(target)
            var movedOld = false
            try {
                downloadToFile(url, temp)
                if (temp.length() <= 0L) throw IOException("图片文件为空")

                if (target.exists() && !target.renameTo(backup)) {
                    throw IOException("旧图片被占用，保留本地已有图片")
                }
                movedOld = backup.exists()

                if (!temp.renameTo(target)) {
                    throw IOException("新图片替换失败")
                }
                if (backup.exists() && !backup.delete()) {
                    L.w(TAG, "旧图片备份删除失败: ${backup.name}")
                }
                L.i(TAG, "图片已更新: ${target.name}")
                DownloadResult(true, target.absolutePath, "图片下载成功")
            } catch (e: Exception) {
                // 回滚：新图没有成功落位时，恢复旧图
                if (movedOld && !target.exists() && backup.exists()) {
                    backup.renameTo(target)
                }
                temp.delete()
                L.e(TAG, "图片下载失败，继续使用本地已有图片: ${target.name}", e)
                DownloadResult(false, target.absolutePath, e.message ?: "图片下载失败")
            }
        }
    }

    /**
     * 补齐本地缺失的课件图标。
     *
     * 为什么需要单独一个方法：`processPending` 只处理 PullStatus=0（待安装）的资源，
     * 而设备上早就装好的课件（PullStatus=1）从来没走过下载流程，本地自然没有封面图，
     * 界面只能显示占位图。这里在每次 WS 连接成功、拉到资源列表后统一补一遍。
     *
     * 只下载「本地文件不存在或为空」的图标，已存在的跳过，不重复占用带宽。
     *
     * @return 实际下载成功的数量，调用方据此决定要不要刷新列表
     */
    suspend fun syncIcons(list: List<ResInfo>): Int = withContext(Dispatchers.IO) {
        if (list.isEmpty()) return@withContext 0
        var downloaded = 0
        for (res in list) {
            val url = listOf(res.imgPathOssUrl, res.imgPath)
                .firstOrNull { !it.isNullOrBlank() } ?: continue
            val name = res.resourcesName
            if (name.isNullOrBlank()) continue

            val target = ResourcePaths.iconFile(name, url)
            if (target.exists() && target.length() > 0L) continue

            L.i(TAG, "补齐课件图标: ${res.resourcesName}")
            if (downloadImage(res).success) downloaded++
        }
        if (downloaded > 0) L.i(TAG, "课件图标同步完成，新增 $downloaded 个")
        downloaded
    }

    /** APK 下载 + ToBService 静默安装。 */
    suspend fun downloadApkAndInstall(res: ResInfo): DownloadResult = withContext(Dispatchers.IO) {
        // 优先 APKUrl：实测服务端的 APKUrlOssUrl 会多拼一段 http://host:port，
        // 部分环境直接不可用；APKUrl 始终是干净的完整地址。
        val url = listOf(res.apkUrl, res.apkUrlOssUrl)
            .firstOrNull { !it.isNullOrBlank() }
        if (url == null) {
            DownloadResult(false, null, "APK URL 为空")
        } else {
            val target = ResourcePaths.apkFile(res.resourcesName)
            val temp = ResourcePaths.tempFileFor(target)
            try {
                downloadToFile(url, temp) { percent ->
                    mainHandler.post {
                        listener?.onDownloadProgress(res.resourcesId ?: 0, percent)
                    }
                }
                validateApk(temp)

                val installFile = when {
                    !target.exists() && temp.renameTo(target) -> target
                    target.exists() && target.delete() && temp.renameTo(target) -> target
                    else -> temp
                }

                val code = device.installApp(installFile.absolutePath)
                L.i(TAG, "安装结果 ${res.resourcesName}: $code")
                if (code == 0 || code == -1) {
                    // 与旧项目一致：30 秒后删除 APK，再通知服务端资源安装成功
                    scheduleGrant(res, installFile)
                    DownloadResult(true, installFile.absolutePath, "安装成功")
                } else {
                    installFile.delete()
                    temp.delete()
                    // ToBService 返回码：0 成功 / 1 失败 / 2 无权限（缺 AUTH_CHECK）
                    val reason = when (code) {
                        1 -> "安装失败（ToBService 返回 1）"
                        2 -> "静默安装无权限（ToBService 返回 2，请检查 AUTH_CHECK 权限）"
                        -1 -> "安装无响应"
                        else -> "安装失败，返回码 $code"
                    }
                    DownloadResult(false, null, reason)
                }
            } catch (e: Exception) {
                L.e(TAG, "下载/安装 APK 失败: ${res.resourcesName}", e)
                temp.delete()
                DownloadResult(false, null, e.message ?: "下载/安装失败")
            }
        }
    }

    /** 资源安装成功后通知服务端，触发资源列表刷新。 */
    suspend fun notifyInstalled(resourcesId: Int): Boolean {
        if (resourcesId <= 0) return true
        val raw = api.postJson(
            "VR/VR_Resource_Grant",
            mapOf("DeviceSN" to device.getDeviceSn(), "ResourcesID" to resourcesId)
        ) ?: return false
        val ok = isApiSuccess(raw)
        L.i(TAG, "VR_Resource_Grant id=$resourcesId -> $ok")
        return ok
    }

    /** 卸载成功后通知服务端删除资源下发记录。 */
    suspend fun notifyUninstalled(resourcesId: Int): Boolean {
        if (resourcesId <= 0) return true
        val raw = api.postJson(
            "VR/VR_Resource_Del",
            mapOf("DeviceSN" to device.getDeviceSn(), "ResourcesID" to resourcesId)
        ) ?: return false
        val ok = isApiSuccess(raw)
        L.i(TAG, "VR_Resource_Del id=$resourcesId -> $ok")
        return ok
    }

    /** 启动课件时向服务端上报验证，对应旧项目 VR/VR_Verification。 */
    suspend fun verifyOpened(packageName: String) {
        api.postJson(
            "VR/VR_Verification",
            mapOf("DeviceSN" to device.getDeviceSn(), "PackageName" to packageName)
        )
    }

    /**
     * 安装成功后延迟收尾：删 APK + 通知服务端 + 回调结果。
     *
     * **为什么要等 30 秒**：静默安装的回调只代表「安装指令已执行」，
     * 系统真正写完 APK 需要时间。立刻删文件会偶发地把还在被读取的
     * 安装包删掉，导致安装不完整；立刻通知服务端也可能太早，
     * 服务端按「已安装」刷新列表时设备还没准备好。
     * 这个 30 秒是旧项目验证过的值，不要随意改小。
     */
    private fun scheduleGrant(res: ResInfo, apk: File) {
        scope.launch {
            delay(APK_DELETE_DELAY_MS)
            val deleted = if (apk.exists()) apk.delete() else true
            L.i(TAG, "APK 延迟删除: $deleted, 路径: ${apk.absolutePath}")
            val id = res.resourcesId ?: 0
            val ok = notifyInstalled(id)
            if (id != 0) busyIds.remove(id)
            withContext(Dispatchers.Main) {
                listener?.onInstallResult(
                    id,
                    ok,
                    if (ok) "安装完成" else "安装完成，但服务端确认失败"
                )
            }
        }
    }

    /**
     * 流式下载到指定文件。
     *
     * 进度只在**整十百分点**时回调一次：100MB 的文件按 16KB 缓冲读会产生
     * 六千多次回调，每次都跨线程 post 到主线程，界面会明显卡顿。
     *
     * 服务端没返回 Content-Length 时（`total <= 0`）直接不报进度，
     * 而不是瞎算一个百分比——报错的进度比不报更误导现场。
     */
    private fun downloadToFile(url: String, dest: File, onProgress: ((Int) -> Unit)? = null) {
        val fullUrl = resolveUrl(url)
        if (dest.exists() && !dest.delete()) throw IOException("临时文件无法覆盖: ${dest.name}")

        val request = Request.Builder().url(fullUrl).get().build()
        downloadClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            val body = response.body ?: throw IOException("响应体为空")
            body.byteStream().use { input ->
                FileOutputStream(dest).use { output ->
                    val buffer = ByteArray(16 * 1024)
                    val total = body.contentLength()
                    var downloaded = 0L
                    var lastPercent = -1
                    while (true) {
                        val count = input.read(buffer)
                        if (count <= 0) break
                        output.write(buffer, 0, count)
                        downloaded += count
                        if (total > 0 && onProgress != null) {
                            val percent = (downloaded * 100 / total).toInt().coerceIn(0, 100)
                            if (percent != lastPercent && percent % 10 == 0) {
                                lastPercent = percent
                                onProgress(percent)
                            }
                        }
                    }
                    output.flush()
                }
            }
        }
        if (dest.length() <= 0L) throw IOException("下载文件为空")
    }

    /**
     * 安装前粗校验下载结果。
     *
     * 只查「文件头是不是 PK」，不校验签名或完整性——目的是拦住
     * 最常见的失败模式：服务端返回了错误页（HTML）或 0 字节文件，
     * 却带着 HTTP 200 状态码。这类文件交给安装器会得到一个
     * 难以理解的错误码，不如提前判定并给出明确原因。
     */
    private fun validateApk(file: File) {
        if (file.length() < 1024) throw IOException("APK 文件过小")
        FileInputStream(file).use { input ->
            val head = ByteArray(2)
            if (input.read(head) != 2 || head[0] != 'P'.toByte() || head[1] != 'K'.toByte()) {
                throw IOException("下载内容不是合法 APK")
            }
        }
    }

    /**
     * 把服务端给的地址补成可直接请求的完整 URL。
     *
     * 处理三种情况：已是完整 http(s) 地址、以 `/` 开头的相对路径、纯相对路径。
     * 另外兼容服务端的拼接 bug（见下方注释）。
     */
    private fun resolveUrl(raw: String): String {
        val url = raw.trim()
        if (url.startsWith("http://", true) || url.startsWith("https://", true)) {
            // 服务端 APKUrlOssUrl 存在拼接错误：http://host:port 后面又接了一个完整 http:// 地址，
            // 形如 http://192.168.1.174:7232http://192.168.1.174:7232/upload/x.apk。
            // 取最后一个 http(s):// 起始的完整地址。
            val second = url.indexOf("http", startIndex = 1, ignoreCase = true)
            if (second > 0) {
                val candidate = url.substring(second)
                if (candidate.startsWith("http://", true) || candidate.startsWith("https://", true)) {
                    L.w(TAG, "URL 拼接异常，已修正为: $candidate")
                    return candidate
                }
            }
            return url
        }
        val base = AppConfig.getConfig(context).httpUrl.trimEnd('/')
        return if (url.startsWith("/")) base + url else "$base/$url"
    }

    private fun isApiSuccess(raw: String): Boolean = try {
        (gson.fromJson(raw, JsonObject::class.java)?.get("code")?.asInt ?: -1) == 0
    } catch (e: Exception) {
        L.e(TAG, "解析服务端响应失败", e)
        false
    }
}
