package com.sg.v2.common.util

import com.sg.v2.common.config.AppConfig
import java.io.File
import java.net.URI

/**
 * 课件资源在本地的路径规则。
 *
 * 与旧项目保持一致：图片放在 /sdcard/SGDownloader/资源名.扩展名。
 * 新项目额外把临时文件和备份文件也放在同一目录，
 * 这样 renameTo 是同一个文件系统内的原子操作，才可以做到
 * “只有下载成功才替换本地已有图片”。
 */
object ResourcePaths {

    private const val TEMP_MARK = ".download-"
    private const val BACKUP_MARK = ".backup-"

    fun rootDir(): File = AppConfig.getRootDir()

    /** 从 URL 路径中提取扩展名，去掉 query 与 anchor；无法识别时降级为 png。 */
    fun extensionOf(url: String?): String {
        val candidate = url?.trim().takeUnless { it.isNullOrEmpty() } ?: return "png"
        val path = try {
            URI(candidate).path
        } catch (e: Exception) {
            candidate.substringBefore('?').substringBefore('#')
        } ?: return "png"

        val segment = path.substringAfterLast('/')
        val dot = segment.lastIndexOf('.')
        if (dot <= 0 || dot == segment.length - 1) return "png"
        return segment.substring(dot + 1).toLowerCase().take(10).ifBlank { "png" }
    }

    /** 资源名可能来自服务端，过滤掉文件名非法字符，避免落到别的目录。 */
    fun safeName(name: String?): String {
        val raw = name?.trim().takeUnless { it.isNullOrEmpty() } ?: "resource"
        return raw.replace(Regex("[\\\\/:*?\"<>|\r\n\t]"), "_").take(80)
    }

    /** 课程图标最终路径，MainActivity 与 ResourceManager 共用，确保命名一致。 */
    fun iconFile(resourcesName: String?, imgUrl: String?): File =
        File(rootDir(), "${safeName(resourcesName)}.${extensionOf(imgUrl)}")

    /** APK 安装前的本地路径。 */
    fun apkFile(resourcesName: String?): File =
        File(rootDir(), "${safeName(resourcesName)}.apk")

    /** 临时文件必须与目标文件同目录，renameTo 才能原子替换。 */
    fun tempFileFor(target: File): File = File(
        target.parentFile,
        ".${target.name}${TEMP_MARK}${System.currentTimeMillis()}-${System.nanoTime()}"
    )

    fun backupFileFor(target: File): File = File(
        target.parentFile,
        ".${target.name}${BACKUP_MARK}${System.currentTimeMillis()}"
    )

    /** 清理上次进程被杀时残留的临时/备份文件，避免无限堆积。 */
    fun cleanupStaleTempFiles(maxAgeMs: Long = 24L * 60 * 60 * 1000) {
        val now = System.currentTimeMillis()
        val stale = rootDir().listFiles { file ->
            file.isFile &&
                (file.name.contains(TEMP_MARK) || file.name.contains(BACKUP_MARK)) &&
                now - file.lastModified() > maxAgeMs
        } ?: return
        stale.forEach { it.delete() }
    }
}
