package com.sg.v2.common.device

import android.content.Context
import android.media.AudioFormat
import android.view.Surface
import com.pvr.tobservice.ToBServiceHelper
import com.pvr.tobservice.enums.PBS_DeviceControlEnum
import com.pvr.tobservice.enums.PBS_PackageControlEnum
import com.pvr.tobservice.enums.PBS_ScreenOffDelayTimeEnum
import com.pvr.tobservice.enums.PBS_SleepDelayTimeEnum
import com.pvr.tobservice.enums.PBS_StartVRSettingsEnum
import com.pvr.tobservice.enums.PBS_SystemInfoEnum
import com.pvr.tobservice.interfaces.IBoolCallback
import com.pvr.tobservice.interfaces.IBytesCallback
import com.pvr.tobservice.interfaces.IIntCallback
import com.pvr.tobservice.interfaces.IToBService
import com.sg.v2.common.util.L

/**
 * Pico ToBService 实现。
 * 基于老项目 PicoService.java 迁移，但：
 *  - 所有调用统一 null 安全，不再到处 NPE
 *  - 不持有 Activity 静态引用，只持有 ApplicationContext
 *  - 设备 SN 做本地缓存，避免每次 AIDL 跨进程调用
 *
 * **每个方法都包 try-catch 是刻意的**：这里的调用全是 AIDL 跨进程，
 * 厂商服务被系统回收后会抛 `DeadObjectException` / `RemoteException`。
 * 一个设备控制失败不应该让整个应用崩掉，所以统一降级为记日志 + 返回兜底值。
 */
class PicoDeviceController : DeviceController {

    companion object {
        private const val TAG = "PicoDevice"
        /** pbsControlAPPManger 异步回调的最长等待时间（秒） */
        private const val APP_CONTROL_TIMEOUT_SEC = 90L
    }

    /** 绑定成功后才非 null，所有调用前都要判空。 */
    @Volatile private var service: IToBService? = null
    @Volatile private var cachedSn: String = ""
    /** 首次成功取到 SN 时打一条日志，之后不再重复打 */
    @Volatile private var snLogged = false
    @Volatile private var bound = false

    /**
     * 绑定厂商服务。
     *
     * 已绑定时直接回调 true（幂等），不会重复 bind——
     * 多个模块/页面都可能在启动时调它，重复绑定会让 SDK 内部状态错乱。
     *
     * 回调是**异步**的，触发前 [service] 仍为 null。
     * 因此任何依赖 SN / WiFi / 屏幕采集的逻辑都必须放进回调里，
     * 不能在 bind 之后紧接着调用。
     */
    override fun bind(context: Context, callback: ((Boolean) -> Unit)?) {
        if (bound && service != null) {
            callback?.invoke(true)
            return
        }
        try {
            ToBServiceHelper.getInstance().bindTobService(context.applicationContext) { ok ->
                val success = ok == true
                bound = success
                service = if (success) ToBServiceHelper.getInstance().serviceBinder else null
                L.i(TAG, "ToBService 绑定结果: $success")
                callback?.invoke(success)
            }
        } catch (e: Exception) {
            L.e(TAG, "绑定 ToBService 失败", e)
            callback?.invoke(false)
        }
    }

    /** 解绑并清空所有缓存。SN 缓存必须一起清，否则重绑后可能用到旧设备的 SN。 */
    override fun unbind(context: Context) {
        try {
            ToBServiceHelper.getInstance().unBindTobService(context.applicationContext)
        } catch (e: Exception) {
            L.e(TAG, "解绑 ToBService 失败", e)
        }
        service = null
        bound = false
        cachedSn = ""
        snLogged = false
    }

    override fun isBound(): Boolean = bound && service != null

    /**
     * 查询单项设备信息。
     *
     * `0` 是 SDK 的保留参数（预留扩展位），照抄厂商示例传 0。
     * 服务未绑定时返回 null 而不是空串，让调用方能区分「没查」和「查了是空」。
     */
    private fun systemInfo(key: PBS_SystemInfoEnum): String? = try {
        service?.pbsStateGetDeviceInfo(key, 0)
    } catch (e: Exception) {
        L.w(TAG, "读取设备信息失败: $key -> ${e.message}")
        null
    }

    override fun getDeviceSn(): String {
        if (cachedSn.isBlank()) {
            cachedSn = systemInfo(PBS_SystemInfoEnum.EQUIPMENT_SN) ?: ""
        }
        // ToBService 尚未绑定或查询失败时 EQUIPMENT_SN 会返回空，
        // 若直接缓存空串，后续推流地址会拼成 rtsp://ip:8554/live/ 而无法区分设备。
        // 依次回退：Build 序列号 -> ro.serialno（Pico 设备上 ro.serialno 才是真实 SN）。
        // 注意 Build.SERIAL 在部分机型返回 "unknown"，也必须视为无效。
        if (!isValidSn(cachedSn)) {
            val s = buildSerial()
            if (isValidSn(s)) {
                cachedSn = s
                L.i(TAG, "SN 回退到 Build 序列号: $s")
            }
        }
        if (!isValidSn(cachedSn)) {
            val s = systemProperty("ro.serialno")
            if (isValidSn(s)) {
                cachedSn = s
                L.i(TAG, "SN 回退到 ro.serialno: $s")
            }
        }
        if (!isValidSn(cachedSn)) {
            L.w(TAG, "SN 获取失败（ToBService 未绑定？service=${service != null}）")
            return cachedSn
        }
        // 只在首次拿到时打一条，避免每次查询刷屏。
        // 现场排查「设备码对不对」直接看这行即可。
        if (!snLogged) {
            snLogged = true
            L.i(TAG, "设备码 SN=$cachedSn")
        }
        return cachedSn
    }

    /** 过滤空串与 Android 的占位值（"unknown"/"0123456789ABCDEF"）。 */
    private fun isValidSn(sn: String?): Boolean {
        val v = sn?.trim() ?: return false
        if (v.isEmpty()) return false
        val lower = v.toLowerCase(java.util.Locale.US)
        return lower != "unknown" && lower != "null" && v != "0123456789ABCDEF"
    }

    /** Build.getSerial() 需要 READ_PHONE_STATE，失败时退回 Build.SERIAL。 */
    @Suppress("DEPRECATION")
    private fun buildSerial(): String = try {
        android.os.Build.getSerial().trim()
    } catch (e: Exception) {
        try {
            android.os.Build.SERIAL.trim()
        } catch (e2: Exception) {
            ""
        }
    }

    private fun systemProperty(key: String): String = try {
        val clazz = Class.forName("android.os.SystemProperties")
        val get = clazz.getMethod("get", String::class.java, String::class.java)
        (get.invoke(null, key, "") as? String)?.trim() ?: ""
    } catch (e: Exception) {
        L.w(TAG, "读取系统属性失败: $key -> ${e.message}")
        ""
    }

    override fun getBattery(): String = systemInfo(PBS_SystemInfoEnum.ELECTRIC_QUANTITY) ?: "0"

    override fun getDeviceInfo(key: DeviceInfoKey): String? = when (key) {
        DeviceInfoKey.EQUIPMENT_SN -> getDeviceSn()
        DeviceInfoKey.ELECTRIC_QUANTITY -> getBattery()
        DeviceInfoKey.EQUIPMENT_MODEL -> systemInfo(PBS_SystemInfoEnum.EQUIPMENT_MODEL)
        DeviceInfoKey.DEVICE_IP -> systemInfo(PBS_SystemInfoEnum.DEVICE_IP)
        DeviceInfoKey.WIFI_NAME -> systemInfo(PBS_SystemInfoEnum.WIFI_NAME_CONNECTED)
        DeviceInfoKey.CHARGING_STATUS -> systemInfo(PBS_SystemInfoEnum.CHARGING_STATUS)
        DeviceInfoKey.PUI_VERSION -> systemInfo(PBS_SystemInfoEnum.PUI_VERSION)
    }

    override fun getWifiIp(): String? = systemInfo(PBS_SystemInfoEnum.DEVICE_IP)

    /**
     * 连接指定 WiFi。
     *
     * 走 ToBService 的 pbsConfigWifi，绕开了 Android 10 对第三方应用的 WiFi 限制：
     * 普通应用调 addNetwork 会被系统拦（实测返回 -1），而且读 SSID 还要定位权限。
     * ToBService 是系统侧服务，直接改 WiFi 配置，无权限门槛。
     *
     * 注意：这是同步 AIDL 调用，可能阻塞数秒（要扫描 + 关联 + 拿 IP），
     * 不要在 UI 线程调用。
     */
    override fun configWifi(ssid: String, pwd: String): Int {
        val svc = service
        if (svc == null) {
            L.e(TAG, "连接 WiFi 失败：ToBService 未绑定")
            return -1
        }
        return try {
            val code = svc.pbsConfigWifi(ssid, pwd, 0)
            L.i(TAG, "pbsConfigWifi($ssid) 返回 $code（0=成功 1=失败）")
            code
        } catch (e: Exception) {
            L.e(TAG, "pbsConfigWifi 异常: $ssid", e)
            1
        }
    }

    /**
     * 打开 VR 系统设置的指定页面。
     *
     * SDK 方法本身无返回值、也不给回调，只能确认「指令已下发」；
     * 实际是否跳转成功要看设备侧。所以这里返回 true 只代表调用没抛异常。
     */
    override fun startVrSettings(item: VrSettingsItem, hideOther: Boolean): Boolean {
        val svc = service
        if (svc == null) {
            L.e(TAG, "打开设置页失败：ToBService 未绑定")
            return false
        }
        val target = when (item) {
            VrSettingsItem.WIFI -> PBS_StartVRSettingsEnum.START_VR_SETTINGS_ITEM_WIFI
            VrSettingsItem.BLUETOOTH -> PBS_StartVRSettingsEnum.START_VR_SETTINGS_ITEM_BLUETOOTH
            VrSettingsItem.CONTROLLER -> PBS_StartVRSettingsEnum.START_VR_SETTINGS_ITEM_CONTROLLER
            VrSettingsItem.LAB -> PBS_StartVRSettingsEnum.START_VR_SETTINGS_ITEM_LAB
            VrSettingsItem.BRIGHTNESS -> PBS_StartVRSettingsEnum.START_VR_SETTINGS_ITEM_BRIGHTNESS
            VrSettingsItem.GENERAL -> PBS_StartVRSettingsEnum.START_VR_SETTINGS_ITEM_GENERAL
            VrSettingsItem.NOTIFICATION -> PBS_StartVRSettingsEnum.START_VR_SETTINGS_ITEM_NOTIFICATION
        }
        return try {
            svc.pbsStartVrSettingsItem(target, hideOther, 0)
            L.i(TAG, "pbsStartVrSettingsItem($item, hideOther=$hideOther) 已下发")
            true
        } catch (e: Exception) {
            L.e(TAG, "pbsStartVrSettingsItem 异常: $item", e)
            false
        }
    }

    override fun screenOn() = safeCall("亮屏") { service?.pbsScreenOn() }
    override fun screenOff() = safeCall("灭屏") { service?.pbsScreenOff() }

    override fun reboot() = deviceAction(PBS_DeviceControlEnum.DEVICE_CONTROL_REBOOT, "重启")
    override fun shutdown() = deviceAction(PBS_DeviceControlEnum.DEVICE_CONTROL_SHUTDOWN, "关机")

    /**
     * 电源类操作（重启/关机）。
     *
     * 结果通过 [IIntCallback] 异步返回，但设备真执行下去之后进程就被杀了，
     * 这个回调在重启场景基本收不到——不要依赖它判断成功与否。
     */
    private fun deviceAction(action: PBS_DeviceControlEnum, name: String) {
        try {
            service?.pbsControlSetDeviceAction(action, object : IIntCallback.Stub() {
                override fun callback(result: Int) {
                    L.i(TAG, "$name 结果: $result")
                }
            })
        } catch (e: Exception) {
            L.e(TAG, "$name 失败", e)
        }
    }

    /**
     * 永不休眠。
     *
     * 需要设置两个独立项：**灭屏延迟**和**休眠延迟**。
     * 只设灭屏不设休眠的话，屏幕亮着但系统仍会进入休眠，推流照样断。
     */
    override fun setNeverSleep(enabled: Boolean) {
        try {
            if (enabled) {
                service?.pbsPropertySetScreenOffDelay(PBS_ScreenOffDelayTimeEnum.NEVER, object : IIntCallback.Stub() {
                    override fun callback(result: Int) {
                        L.i(TAG, "设置永不灭屏结果: $result")
                    }
                })
                service?.pbsPropertySetSleepDelay(PBS_SleepDelayTimeEnum.NEVER)
            }
            L.i(TAG, "设置永不休眠: $enabled")
        } catch (e: Exception) {
            L.e(TAG, "设置永不休眠失败", e)
        }
    }

    /** 加入厂商后台保活白名单，避免进程被系统按内存压力清掉。 */
    override fun keepAlive(packageName: String, enabled: Boolean) {
        try {
            service?.pbsAppKeepAlive(packageName, enabled, 0)
        } catch (e: Exception) {
            L.e(TAG, "保活设置失败: $packageName", e)
        }
    }

    /** 清理后台应用，[whiteList] 里的包名会被保留（通常放自己的三个进程）。 */
    override fun killBackgroundApps(whiteList: Array<String>) {
        try {
            service?.pbsKillBackgroundAppsWithWhiteList(whiteList, 0)
        } catch (e: Exception) {
            L.e(TAG, "清理后台应用失败", e)
        }
    }

    override fun killApp(packageName: String) {
        try {
            service?.pbsKillAppsByPidOrPackageName(null, arrayOf(packageName), 0)
        } catch (e: Exception) {
            L.e(TAG, "关闭应用失败: $packageName", e)
        }
    }

    override fun installApp(path: String): Int = appControl(PBS_PackageControlEnum.PACKAGE_SILENCE_INSTALL, path)
    override fun uninstallApp(packageName: String): Int = appControl(PBS_PackageControlEnum.PACKAGE_SILENCE_UNINSTALL, packageName)

    /**
     * 调用 pbsControlAPPManger 并等待异步回调。
     *
     * 注意：该接口的回调是异步的，发起后立刻返回；旧写法直接读 result[0] 会拿到初始值 -1，
     * 日志表现为「安装结果 xxx: -1（安装无响应）」，但几秒后 PACKAGE_ADDED 广播其实打了进来，
     * 即安装成功被误判成无响应。
     *
     * 这里用 CountDownLatch 等待回调，超时才返回 -1。
     */
    private fun appControl(action: PBS_PackageControlEnum, target: String): Int {
        val latch = java.util.concurrent.CountDownLatch(1)
        val result = java.util.concurrent.atomic.AtomicInteger(-1)
        try {
            service?.pbsControlAPPManger(action, target, 0, object : IIntCallback.Stub() {
                override fun callback(code: Int) {
                    result.set(code)
                    latch.countDown()
                }
            })
        } catch (e: Exception) {
            L.e(TAG, "应用操作失败: $action $target", e)
            return -1
        }
        // 安装大包 APK 可能耗时较久，给足 90 秒；超时说明 ToBService 没回调
        val ok = try {
            latch.await(APP_CONTROL_TIMEOUT_SEC, java.util.concurrent.TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!ok) L.w(TAG, "应用操作回调超时: $action $target")
        return result.get()
    }

    /**
     * 启动应用。
     *
     * `pbsStartActivity` 的参数顺序照抄厂商示例：包名、action、data、type、
     * extras(null)、flags、userId。课件启动只用到包名和 NEW_TASK，
     * 其余传空——传 null 的 extras 是有意的，SDK 内部对 null 做了兼容。
     */
    override fun launchApp(packageName: String) {
        try {
            service?.pbsStartActivity(packageName, "", "", "", null, intArrayOf(android.content.Intent.FLAG_ACTIVITY_NEW_TASK), 0)
        } catch (e: Exception) {
            L.e(TAG, "启动应用失败: $packageName", e)
        }
    }

    /**
     * 开始屏幕采集，采集结果写入调用方提供的 [surface]。
     *
     * 失败时**抛异常而不是静默返回**：上层据此才能把推流状态置为 ERROR。
     * 如果这里悄悄吞掉，界面会显示「推流中」但画面全黑，现场极难排查。
     */
    override fun startScreenCapture(surface: Surface, width: Int, height: Int, fps: Int) {
        val svc = service
        if (svc == null) {
            // 静默跳过会让上层以为采集已启动，实际编码器永远收不到帧。
            L.e(TAG, "屏幕采集启动失败：ToBService 未绑定")
            throw IllegalStateException("ToBService 未绑定，无法启动屏幕采集")
        }
        try {
            svc.pbsStartRecordScreenBySurface(surface, width, height, fps)
            L.i(TAG, "屏幕采集启动 ${width}x${height}@${fps}fps")
        } catch (e: Exception) {
            L.e(TAG, "启动屏幕采集失败", e)
            throw e
        }
    }

    override fun stopScreenCapture() {
        try {
            service?.pbsStopRecordScreenBySurface(0)
        } catch (e: Exception) {
            L.e(TAG, "停止屏幕采集失败", e)
        }
    }

    /**
     * 开始音频采集，PCM 数据通过 [cb] 回调出去。
     *
     * SDK 的回调参数是可空 ByteArray，且 [length] 可能为 0（静音帧），
     * 两种都要过滤掉，否则编码器会收到长度为 0 的包而报错。
     */
    override fun startAudioCapture(format: AudioFormat, cb: DeviceController.AudioCallback) {
        try {
            service?.pbsStartRecordAudio(format, object : IBytesCallback.Stub() {
                override fun callBack(bytes: ByteArray?, length: Int) {
                    if (bytes != null && length > 0) cb.onData(bytes, length)
                }
            }, 0)
            L.i(TAG, "音频采集启动")
        } catch (e: Exception) {
            L.e(TAG, "启动音频采集失败", e)
        }
    }

    override fun stopAudioCapture() {
        try {
            service?.pbsStopRecordAudio(0)
        } catch (e: Exception) {
            L.e(TAG, "停止音频采集失败", e)
        }
    }

    /** 包一层 try-catch 的调用，用于「失败也不影响主流程」的电源类操作。 */
    private inline fun safeCall(name: String, block: () -> Unit) {
        try { block() } catch (e: Exception) { L.e(TAG, "$name 失败", e) }
    }
}
