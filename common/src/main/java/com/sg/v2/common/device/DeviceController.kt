package com.sg.v2.common.device

import android.content.Context

/**
 * 设备能力抽象层。
 * 屏蔽厂商差异（Pico ToBService / 标准 Android / 模拟环境）。
 * 旧项目直接散落调用 ToBService，新架构统一走此接口。
 */
interface DeviceController {
    /**
     * 绑定厂商服务（Pico 上是 ToBService）。
     *
     * **异步**：回调触发前调用任何需要服务的方法都会失败。
     * 这是本模块最容易踩的坑——SN 读取失败、WiFi 连不上，
     * 追下去多半都是「在绑定完成之前就调了」。
     */
    fun bind(context: Context, callback: ((Boolean) -> Unit)? = null)
    fun unbind(context: Context)
    fun isBound(): Boolean

    /**
     * 取设备 SN。
     *
     * 必须走厂商服务：Android 10 起 `Build.getSerial()` 需要 READ_PHONE_STATE，
     * `Build.SERIAL` 对所有应用返回 "unknown"，反射读 `ro.serialno`
     * 会被 SELinux 挡成空串（app 域没有该属性权限，shell 域才有）。
     * 所以服务未绑定时只能返回空串，调用方需自行降级。
     */
    fun getDeviceSn(): String

    /** 电量百分比字符串，不含 `%`。 */
    fun getBattery(): String
    fun getDeviceInfo(key: DeviceInfoKey): String?
    fun getWifiIp(): String?
    /**
     * 连接指定 WiFi（Pico ToBService 的 pbsConfigWifi）。
     * @return 0=成功，1=失败，-1=服务未就绪
     */
    fun configWifi(ssid: String, pwd: String): Int

    /**
     * 直接打开 VR 系统设置的指定页面（Pico ToBService 的 pbsStartVrSettingsItem）。
     *
     * 比 startActivity(Settings.ACTION_SETTINGS) 更可靠：后者进的是 Android 标准设置首页，
     * 在 VR 里还要自己找入口；这个能一步跳到目标页。
     *
     * @param item 目标页面
     * @param hideOther true=隐藏其他 tab 标签，只留目标页；false=保留标签栏可切换
     * @return true=已下发（设备侧异步执行）
     */
    fun startVrSettings(item: VrSettingsItem, hideOther: Boolean = true): Boolean

    fun screenOn()
    fun screenOff()
    fun reboot()
    fun shutdown()

    /**
     * 常亮开关。
     *
     * 课堂上设备无人操作，必须关掉休眠，否则几分钟后屏幕就黑了，
     * 推流画面跟着变黑，现场会误判成推流故障。
     */
    fun setNeverSleep(enabled: Boolean)

    /**
     * 保活（加入厂商后台白名单）。
     *
     * 三个进程（main / wsservice / streamservice）都要保活，
     * 任何一个被系统清掉都会导致对应的功能静默失效。
     */
    fun keepAlive(packageName: String, enabled: Boolean)

    fun killBackgroundApps(whiteList: Array<String>)
    fun killApp(packageName: String)

    /** @return 0=成功，其他为厂商错误码 */
    fun installApp(path: String): Int

    /** @return 0=成功，其他为厂商错误码 */
    fun uninstallApp(packageName: String): Int

    fun launchApp(packageName: String)

    /**
     * 开始屏幕采集。
     *
     * 采集源是应用自己提供的 [surface]，由 streamservice 侧的编码器消费，
     * 不是系统级的 MediaProjection——所以不需要录屏授权弹窗。
     */
    fun startScreenCapture(surface: android.view.Surface, width: Int, height: Int, fps: Int)
    fun stopScreenCapture()
    fun startAudioCapture(format: android.media.AudioFormat, cb: AudioCallback)
    fun stopAudioCapture()

    /** 音频采集回调，由厂商服务在采集线程上回调，注意不要在里面做耗时操作。 */
    interface AudioCallback {
        fun onData(bytes: ByteArray, length: Int)
    }
}

enum class DeviceInfoKey {
    EQUIPMENT_SN, ELECTRIC_QUANTITY, EQUIPMENT_MODEL, DEVICE_IP,
    WIFI_NAME, CHARGING_STATUS, PUI_VERSION
}

/** VR 系统设置的页面，与 SDK 的 PBS_StartVRSettingsEnum 一一对应。 */
enum class VrSettingsItem {
    WIFI, BLUETOOTH, CONTROLLER, LAB, BRIGHTNESS, GENERAL, NOTIFICATION
}

/**
 * 空实现：无 Pico SDK 环境下保证编译与运行不崩溃。
 * 接入真实 SDK 时替换 DeviceControllerFactory 返回的实现即可。
 */
class NoopDeviceController : DeviceController {
    override fun bind(context: Context, callback: ((Boolean) -> Unit)?) { callback?.invoke(false) }
    override fun unbind(context: Context) {}
    override fun isBound() = false
    override fun getDeviceSn() = "UNKNOWN"
    override fun getBattery() = "0"
    override fun getDeviceInfo(key: DeviceInfoKey): String? = null
    override fun getWifiIp(): String? = null
    override fun configWifi(ssid: String, pwd: String): Int = -1
    override fun startVrSettings(item: VrSettingsItem, hideOther: Boolean): Boolean = false
    override fun screenOn() {}
    override fun screenOff() {}
    override fun reboot() {}
    override fun shutdown() {}
    override fun setNeverSleep(enabled: Boolean) {}
    override fun keepAlive(packageName: String, enabled: Boolean) {}
    override fun killBackgroundApps(whiteList: Array<String>) {}
    override fun killApp(packageName: String) {}
    override fun installApp(path: String) = -1
    override fun uninstallApp(packageName: String) = -1
    override fun launchApp(packageName: String) {}
    override fun startScreenCapture(surface: android.view.Surface, width: Int, height: Int, fps: Int) {}
    override fun stopScreenCapture() {}
    override fun startAudioCapture(format: android.media.AudioFormat, cb: DeviceController.AudioCallback) {}
    override fun stopAudioCapture() {}
}

object DeviceControllerFactory {
    @Volatile
    private var instance: DeviceController? = null

    fun get(): DeviceController = instance ?: synchronized(this) {
        instance ?: try {
            PicoDeviceController().also { instance = it }
        } catch (e: Throwable) {
            // 非 Pico 环境下 ToBService 类不存在时降级为空实现
            NoopDeviceController().also { instance = it }
        }
    }

    fun set(controller: DeviceController) { instance = controller }
}
