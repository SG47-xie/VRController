package com.sg.v2.common.config

import android.content.Context
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import com.sg.v2.common.util.L
import java.io.File

/**
 * 启动课件前写给课件 APK 的「会话交接数据」。
 *
 * ## 为什么需要这个文件
 * 播控应用和课件 APK 是两个独立进程、独立 uid，没有共享内存也没有 AIDL 通道。
 * 课件启动后需要知道：连哪个服务器、用什么令牌、当前是谁在做、做的是哪一课。
 * 旧版 Unity 播控的做法就是**启动前把这些写进一个 JSON 文件**，课件自己去读。
 *
 * ## 字段名一个字都不能改
 * 课件是按 `DeviceSN` / `ApiHttpUrl` / `ResourcesID` 这些**原始 key** 解析的，
 * 用 `@SerializedName` 锁死，避免 Kotlin 属性名变化影响输出。
 * 大小写同样敏感：旧版是 `Accesskey`（小写 k）、`SG_LocalDate.Json`（大写 J），
 * 照抄即可，别"顺手规范化"。
 *
 * ## 与旧版的对应关系
 * 旧版 `PlatformWrapper.LocalDateInfo`（Unity C# struct）+ `FileUtil.writeJsonToFile`。
 * 字段顺序、类型（全部字符串）完全保持一致，方便直接 diff 排查。
 */
data class LocalDateInfo(
    /** 设备序列号，课件用它标识"哪台机器" */
    @SerializedName("DeviceSN") val deviceSn: String = "",
    /** 服务器地址，含协议与端口，末尾带 `/` */
    @SerializedName("ApiHttpUrl") val apiHttpUrl: String = "",
    /** 接口签名用的 accessKey（旧版就是小写 k 的写法） */
    @SerializedName("Accesskey") val accessKey: String = "",
    @SerializedName("AccessSecret") val accessSecret: String = "",
    /** 登录令牌，课件拿它调需要鉴权的接口 */
    @SerializedName("AccessToken") val accessToken: String = "",
    /** 记录上报接口的相对路径，固定为 `VR/VR_Records_Add` */
    @SerializedName("VR_Records_Add") val vrRecordsAdd: String = "",
    /** "0"=用户模式，"1"=游客模式（与旧版 GetUserState 一致） */
    @SerializedName("StatusID") val statusId: String = "",
    /** 登录用户 ID，游客模式下为空串 */
    @SerializedName("MemberID") val memberId: String = "",
    @SerializedName("RealName") val realName: String = "",
    /**
     * 旧版语义：网页登录存手机号，验证码登录存**考号 Cannumber**。
     * 本项目只有验证码登录，所以这里固定是考号，不是手机号。
     */
    @SerializedName("Phone") val phone: String = "",
    /** 即将启动的课件资源 ID，课件据此判断"我要做的是哪一课" */
    @SerializedName("ResourcesID") val resourcesId: String = ""
)

/**
 * `SG_LocalDate.Json` 的落盘入口。
 *
 * 路径与旧版完全一致：`/sdcard/SGDownloader/SG_LocalDate.Json`
 * （= [AppConfig.getRootDir] 下的同名文件）。课件按绝对路径读，不能换目录。
 *
 * 写入用非原子的直接覆盖（`writeText`），没有临时文件 + rename：
 * 旧版就是直接覆盖，且这个文件只有几百字节，写到一半被打断的概率极低。
 * 如果以后发现课件偶发读到残缺 JSON，再改成先写临时文件再 rename。
 */
object LocalDateStore {

    private const val TAG = "LocalDateStore"

    /** 文件名。旧版就是大写 `.Json`，不要改成 `.json`。 */
    const val FILE_NAME = "SG_LocalDate.Json"

    /** 记录上报接口的相对路径，旧版 `HttpUtil.m_VR_Records_Add` 同值。 */
    const val VR_RECORDS_ADD = "VR/VR_Records_Add"

    private val gson = Gson()

    /** 交接文件的绝对路径，便于日志与排查时直接定位。 */
    fun file(context: Context): File = File(AppConfig.getRootDir(), FILE_NAME)

    /**
     * 写入交接数据，覆盖旧内容。
     *
     * 失败只记日志并返回 false，不抛异常：写不进去（存储满、权限被撤）
     * 时课件的启动不应该被拦下来，宁可课件自己降级。
     */
    fun write(context: Context, info: LocalDateInfo): Boolean = try {
        val target = file(context)
        target.writeText(gson.toJson(info))
        // 只打关键字段，不打印 accessSecret / accessToken 明文
        L.i(
            TAG,
            "已写入 $FILE_NAME: ResourcesID=${info.resourcesId} StatusID=${info.statusId} " +
                "MemberID=${info.memberId} SN=${info.deviceSn}"
        )
        true
    } catch (e: Exception) {
        L.e(TAG, "写入 $FILE_NAME 失败", e)
        false
    }

    /** 读回当前文件内容，仅用于排查「课件拿到的到底是什么」。 */
    fun read(context: Context): LocalDateInfo? = try {
        val target = file(context)
        if (!target.exists()) null else gson.fromJson(target.readText(), LocalDateInfo::class.java)
    } catch (e: Exception) {
        L.e(TAG, "读取 $FILE_NAME 失败", e)
        null
    }
}
