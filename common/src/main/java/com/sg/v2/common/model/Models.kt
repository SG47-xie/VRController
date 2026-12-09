package com.sg.v2.common.model

import com.google.gson.annotations.SerializedName

/**
 * 通用接口返回包装。
 *
 * 服务端约定 `code == 0` 为成功，其余都是业务错误（msg 里带原因）。
 * 所有字段都给了默认值，是因为部分接口不返回 count 或 data，
 * Gson 遇到缺失字段会保留默认值，不至于解析出 null 后在上层炸掉。
 */
data class ApiResponse<T>(
    @SerializedName("code") val code: Int? = null,
    @SerializedName("msg") val msg: String? = null,
    @SerializedName("data") val data: T? = null,
    @SerializedName("count") val count: Int? = null
) { val isSuccess: Boolean get() = code == 0 }

/**
 * 课件资源条目，资源下发报文里的最小单位。
 *
 * 有两个下载地址字段容易混：
 * - [apkUrl] / [imgPath]：走业务服务器的地址，通常需要鉴权，也可能限内网
 * - [apkUrlOssUrl] / [imgPathOssUrl]：OSS 直链，优先用它，省一层转发
 *
 * [pullStatus] 表示该资源在当前设备上的拉取状态（由服务端维护），
 * [type] 区分课件类型，界面上用来决定显示图标还是可启动项。
 */
data class ResInfo(
    @SerializedName("ResourcesID") val resourcesId: Int? = null,
    @SerializedName("ResourcesName") val resourcesName: String? = null,
    @SerializedName("PackageName") val packageName: String? = null,
    @SerializedName("APKUrl") val apkUrl: String? = null,
    @SerializedName("APKUrlOssUrl") val apkUrlOssUrl: String? = null,
    @SerializedName("ImgPath") val imgPath: String? = null,
    @SerializedName("ImgPathOssUrl") val imgPathOssUrl: String? = null,
    @SerializedName("PullStatus") val pullStatus: Int? = null,
    @SerializedName("ClassifyName") val classifyName: String? = null,
    @SerializedName("Type") val type: Int? = null
)

/** 资源下发报文的 Data 段：设备 SN + 该设备可见的课件列表。 */
data class ResListData(
    @SerializedName("DeviceSN") val deviceSn: String? = null,
    @SerializedName("Data") val data: List<ResInfo>? = null
)

/**
 * 资源下发报文（MsgType=1）。
 *
 * 外层 [md5] 用于校验整包完整性；服务端偶尔会下发内容相同的报文，
 * 上层据此做去重，避免重复触发下载。
 */
data class ResMessage(
    @SerializedName("MsgType") val msgType: Int? = null,
    @SerializedName("MD5") val md5: String? = null,
    @SerializedName("Data") val data: ResListData? = null
)

/**
 * 旧版设备命令报文（MsgType 不定，历史遗留）。
 *
 * 保留是为了兼容老服务端可能仍在下发的格式；
 * 新逻辑统一走 [DeviceControlMessage]，两者字段几乎一致但外层结构不同。
 */
data class DeviceCmdData(
    @SerializedName("DeviceSN") val deviceSn: String? = null,
    @SerializedName("Cmd") val cmd: Int? = null
)

data class DeviceCmdMessage(
    @SerializedName("MsgType") val msgType: Int? = null,
    @SerializedName("MD5") val md5: String? = null,
    @SerializedName("Data") val data: DeviceCmdData? = null
)

/**
 * 资源控制报文（MsgType=2）的 Data 段。
 *
 * 比设备控制多带了 ResourcesID / PackageName，用于指定「对哪个课件操作」，
 * 例如启动、下载、删除某个具体课件。
 */
data class ResCmdData(
    @SerializedName("DeviceSN") val deviceSn: String? = null,
    @SerializedName("ResourcesID") val resourcesId: Int? = null,
    @SerializedName("PackageName") val packageName: String? = null,
    @SerializedName("Cmd") val cmd: Int? = null
)

data class ResCmdMessage(
    @SerializedName("MsgType") val msgType: Int? = null,
    @SerializedName("MD5") val md5: String? = null,
    @SerializedName("Data") val data: ResCmdData? = null
)

/**
 * 验证码登录成功后的返回数据。
 *
 * [canNumber] 是学员编号（不是「能否」的 can），[examinationId] 与 [classesId]
 * 标识该学员所属的考试/班级，服务端据此决定他能看到哪些课件——
 * 这也是为什么用户模式下未登录时列表必须为空：拿不到这几个 ID 就没有权限依据。
 *
 * [resources] 是登录成功后**立即下发**的可见课件，界面要据此重建列表，
 * 不能沿用游客模式下的缓存。
 */
data class LoginData(
    @SerializedName("MemberID") val memberId: Int? = null,
    @SerializedName("Cannumber") val canNumber: String? = null,
    @SerializedName("ExaminationID") val examinationId: Int? = null,
    @SerializedName("ClassesID") val classesId: Int? = null,
    @SerializedName("DeviceSN") val deviceSn: String? = null,
    @SerializedName("RealName") val realName: String? = null,
    @SerializedName("Resources") val resources: List<ResInfo>? = null
)

/** 用户信息报文（MsgType=4）的 Data 段。 */
data class UserStatusData(
    @SerializedName("DeviceSN") val deviceSn: String? = null,
    @SerializedName("Data") val data: StatusInfo? = null
)

/**
 * 用户登录状态。
 *
 * [statusId] 是服务端定义的状态枚举，客户端只做透传判断，
 * 具体含义（已登录/未登录/被顶号）由服务端约定。
 */
data class StatusInfo(
    @SerializedName("StatusID") val statusId: Int? = null
)

data class UserStatusMessage(
    @SerializedName("MsgType") val msgType: Int? = null,
    @SerializedName("Data") val data: UserStatusData? = null
)

/**
 * 设备控制下发（MsgType=3）。
 *
 * 报文：{ MsgType:3, MD5, Data:{ DeviceSN, Cmd } }
 * Cmd 取值对齐旧版 WebSocketService.getDeviceController：
 * 1=亮屏、2=灭屏、3=关机、4=重启、5=刷新推流、6/7=启动推流。
 */
data class DeviceControlData(
    @SerializedName("DeviceSN") val deviceSn: String? = null,
    @SerializedName("Cmd") val cmd: Int? = null
)

data class DeviceControlMessage(
    @SerializedName("MsgType") val msgType: Int? = null,
    @SerializedName("Data") val data: DeviceControlData? = null
)

/**
 * 主应用展示用课程信息。
 * 下载相关字段同时写入 appConfig.json，便于下次启动继续下载/安装。
 * 服务端字段一律 nullable，避免缺字段时 Gson 解析失败。
 */
data class CourseInfo(
    val appId: String = "",
    val name: String = "",
    val cateName: String = "",
    val pidCateName: String = "",
    val iconPath: String = "",
    val resourcesId: Int = 0,
    val resourcesName: String? = null,
    val apkUrl: String? = null,
    val imgUrl: String? = null,
    val pullStatus: Int? = null,
    val type: Int? = null
)

data class CourseList(
    val code: Int = 1,
    val courseList: List<CourseInfo> = emptyList()
)

object MsgType {
    const val RESOURCE_DISTRIBUTE = 1
    const val RESOURCE_CONTROL = 2
    const val DEVICE_CONTROL = 3
    const val USER_INFO = 4
    const val USER_MODE = 5
    const val KICK_OUT = 6

    /** 日志用：数字翻译成可读名字，排查时不用回头查常量表。 */
    fun name(type: Int?): String = when (type) {
        RESOURCE_DISTRIBUTE -> "资源下发"
        RESOURCE_CONTROL -> "资源控制"
        DEVICE_CONTROL -> "设备控制"
        USER_INFO -> "用户信息"
        USER_MODE -> "用户模式"
        KICK_OUT -> "强制退出"
        else -> "未知($type)"
    }
}
